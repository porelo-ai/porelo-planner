package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * Which calls wait and which go on while a write of one item stands at GitHub. A call that waits is
 * seen at what it waits for, never by time: the work record's lock, a save in flight, or the
 * store's own lock. The limits here only end a broken test.
 */
class WriteBlockingTest {

    private static final long LIMIT_SECONDS = 60;

    private static final String GOES_ON = "goes on";
    private static final String RECORD = "waits for the work record";
    private static final String SAVE = "waits for the save in flight";
    private static final String STORE = "waits for the store";

    @TempDir Path state;

    /** One write stopped at its first write to GitHub, and the thread that makes it. */
    private final class Standing implements AutoCloseable {

        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final CompletableFuture<Void> ended = new CompletableFuture<>();

        private Standing(final WritePathRig rig, final WritePathRig.Call write) throws Exception {
            // A save's calls go out on lanes, not on the thread that asked.
            final AtomicBoolean first = new AtomicBoolean(true);
            rig.tracker.gate(
                    request -> {
                        if (request.write() && first.compareAndSet(true, false)) {
                            reached.countDown();
                            held(released);
                        }
                    });
            started(write, ended).start();
            assertThat(reached.await(LIMIT_SECONDS, TimeUnit.SECONDS))
                    .as("the write reached GitHub")
                    .isTrue();
        }

        @Override
        public void close() throws Exception {
            released.countDown();
            ended.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static void held(final CountDownLatch latch) {
        try {
            if (!latch.await(LIMIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("The write was never released");
            }
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static Thread started(
            final WritePathRig.Call call, final CompletableFuture<Void> ended) {
        return new Thread(
                () -> {
                    try {
                        call.run();
                        ended.complete(null);
                    } catch (final Throwable e) {
                        ended.completeExceptionally(e);
                    }
                });
    }

    /** What a call sent while a write stands does, then, the write released, its end. */
    private static String beside(
            final WritePathRig rig,
            final Standing standing,
            final WritePathRig.Call call,
            final boolean refusable)
            throws Exception {
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        final Thread thread = started(call, ended);
        thread.start();
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        String seen = "";
        while (seen.isEmpty()) {
            if (ended.isDone()) {
                seen = GOES_ON;
            } else if (rig.records.awaited(WritePathRig.PROJECT, thread)) {
                seen = RECORD;
            } else if (rig.records.awaitsSave(WritePathRig.PROJECT)) {
                seen = SAVE;
            } else if (atTheStore(thread)) {
                seen = STORE;
            } else if (System.nanoTime() > end) {
                throw new AssertionError(
                        "Neither answered nor seen waiting: " + List.of(thread.getStackTrace()));
            } else {
                Thread.sleep(1);
            }
        }
        if (!seen.equals(GOES_ON)) {
            standing.close();
        }
        try {
            ended.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (final ExecutionException refused) {
            // A path that goes on beside the write has no reason to be refused: it must have
            // succeeded; only a path that waited may be refused once the write ended.
            if (!refusable || seen.equals(GOES_ON)) {
                throw refused;
            }
        }
        return seen;
    }

    private static boolean atTheStore(final Thread thread) {
        return thread.getState() == Thread.State.TIMED_WAITING
                && List.of(thread.getStackTrace()).stream()
                        .anyMatch(
                                frame ->
                                        frame.getClassName().endsWith(".TrackerStore")
                                                && frame.getMethodName().equals("apart"));
    }

    private static WritePathRig.Call size(final WritePathRig rig, final String id) {
        final String body = "{\"size\":\"L\",\"seen\":" + rig.seen(List.of(id)) + "}";
        return () -> rig.call("PUT", "/issues/{id}/fields", List.of(id), body);
    }

    private WritePathRig rig(final String name) {
        return new WritePathRig(state.resolve(name));
    }

    @Test
    void whileAWriteOfOneItemStandsEveryOtherPathWaitsOrGoesOnAsItsRowSays() throws Exception {
        // Harm: one slow answer of GitHub stops calls that have nothing to do with it, or a call
        // that must wait goes on beside it.
        final Map<String, String> seen = new TreeMap<>();
        int at = 0;
        for (final WritePaths.Entry entry : WritePaths.ALL) {
            final WritePaths.Drive drive = entry.drive();
            if (drive == null || entry.name().startsWith("opening")) {
                // An opening ends every save first; the project given anew is not beside it.
                continue;
            }
            try (WritePathRig rig = rig("path" + at++)) {
                final WritePathRig.Call call = drive.prepare(rig, 1);
                try (Standing standing = new Standing(rig, size(rig, WritePathRig.free(30)))) {
                    seen.put(entry.name(), beside(rig, standing, call, true));
                }
            }
        }

        assertThat(seen).as("what each path does").isEqualTo(Expected.PATHS);
    }

    @Test
    void whileAWriteStandsASecondOfTheSameItemWaitsToo() throws Exception {
        // Harm: two writes of one item at GitHub at once, the later one judged on what the first
        // is about to change.
        final Map<String, String> seen = new TreeMap<>();
        int at = 0;
        for (final String name :
                List.of(
                        "setIssueFields (four: 4 calls)",
                        "setIssueText (four: 4 calls)",
                        "moveIssues",
                        "comment (four: 4 calls)",
                        "refreshItem (four: 4 calls)")) {
            try (WritePathRig rig = rig("same" + at++)) {
                final WritePathRig.Call call =
                        Objects.requireNonNull(entry(name).drive()).prepare(rig, 1);
                try (Standing standing = new Standing(rig, size(rig, WritePathRig.free(0)))) {
                    seen.put(name, beside(rig, standing, call, true));
                }
            }
        }

        assertThat(seen).as("what each does on the item written").isEqualTo(Expected.SAME_ITEM);
    }

    @Test
    void whileAWriteOfOneItemStandsATakeOfAnotherMarksWritesAndKeepsItsClaim() throws Exception {
        // Harm: the take's going on beside a standing write is a take that did nothing, so its
        // Start goes out with no issue taken.
        try (WritePathRig rig = rig("take")) {
            final String offer = WritePaths.ordered(rig, "Building", 1);
            try (Standing standing = new Standing(rig, size(rig, WritePathRig.free(30)))) {
                final var take = rig.work().take(offer);

                assertThat(standing.ended.isDone())
                        .as("the write of the other item still stands, holding the record's lock")
                        .isFalse();
                assertThat(take)
                        .as("the take wrote its issue")
                        .isEqualTo(
                                new org.fuin.porelo.planner.core.porelo.OfferTakes.Take.Taken(
                                        false, true));
                assertThat(
                                rig.work().snapshot().runs().values().stream()
                                        .flatMap(run -> run.offers().stream())
                                        .filter(each -> each.id().equals(offer))
                                        .findFirst()
                                        .orElseThrow()
                                        .claim())
                        .as("the record keeps the take")
                        .isNotNull();
            }
        }
    }

    @Test
    void whileAWriteStandsTheReadsGoOn() throws Exception {
        // Harm: the board and its items unreadable for as long as GitHub takes to answer a write.
        final Map<String, String> seen = new TreeMap<>();
        try (WritePathRig rig = rig("reads");
                Standing standing = new Standing(rig, size(rig, WritePathRig.free(30)))) {
            for (final String path : Expected.READS) {
                seen.put(
                        path,
                        beside(
                                rig,
                                standing,
                                () -> {
                                    final String id =
                                            path.contains("{story}")
                                                    ? WritePathRig.story(1)
                                                    : path.contains("{save}")
                                                            ? "11111111-1111-4111-8111-111111111111"
                                                            : path.contains("{plan}")
                                                                    ? "no-such-plan"
                                                                    : rig.issuesOf(1).getFirst();
                                    final var answer = rig.send("GET", path, List.of(id), "", null);
                                    assertThat(answer.getStatus())
                                            .as(path)
                                            .isEqualTo(Expected.STATUS.getOrDefault(path, 200));
                                },
                                false));
            }
            seen.put(
                    "the run's view",
                    beside(
                            rig,
                            standing,
                            () -> rig.work().view((board, snapshot) -> board.revision()),
                            false));
        }

        assertThat(seen)
                .as("what each read does")
                .hasSize(Expected.READS.size() + 1)
                .allSatisfy((path, what) -> assertThat(what).as(path).isEqualTo(GOES_ON));
    }

    @Test
    void everyReadOfAProjectIsAmongThem() throws Exception {
        // Harm: a new read that waits for a write, which nothing here sends beside one.
        final List<String> described = new ArrayList<>();
        try (InputStream in =
                Objects.requireNonNull(
                        Description.class.getResourceAsStream("/" + Description.RESOURCE))) {
            final JsonNode paths = WritePathRig.JSON.readTree(in).path("paths");
            for (final String path : paths.propertyNames()) {
                if (path.startsWith("/projects/{project}/") && paths.path(path).has("get")) {
                    described.add(path.substring("/projects/{project}".length()));
                }
            }
        }
        // The event stream waits for what it tells; its opening reads nothing.
        described.remove("/events");

        assertThat(Expected.READS.stream().map(read -> read.replaceAll("\\?.*", "")).toList())
                .as("the reads sent")
                .containsExactlyInAnyOrderElementsOf(described);
    }

    @Test
    void whileARunsSaveIsInFlightOnlyItsOwnItemsWait() throws Exception {
        // Harm: a run's save that takes long stops every write, or a write goes on beside it on an
        // item it is writing; or a wait for it that a test cannot tell from a call that hangs.
        final WritePaths.Entry ends = entry("taskEvent ENDED");
        final Map<String, String> seen = new TreeMap<>();
        for (final String what : List.of("another item", "an item of the run", "the board")) {
            try (WritePathRig rig = rig("flight" + what.replace(' ', '-'))) {
                final WritePathRig.Call save = Objects.requireNonNull(ends.drive()).prepare(rig, 1);
                final WritePathRig.Call call =
                        switch (what) {
                            case "another item" -> size(rig, WritePathRig.free(30));
                            case "an item of the run" -> moves(rig, rig.issuesOf(1).getFirst());
                            default ->
                                    () ->
                                            assertThat(
                                                            rig.send(
                                                                            "GET",
                                                                            "/stories",
                                                                            List.of(),
                                                                            "",
                                                                            null)
                                                                    .getStatus())
                                                    .as("the board")
                                                    .isEqualTo(200);
                        };
                try (Standing standing = new Standing(rig, save)) {
                    seen.put(what, beside(rig, standing, call, true));
                }
            }
        }

        assertThat(seen).as("what each does").isEqualTo(Expected.IN_FLIGHT);
    }

    private static WritePathRig.Call moves(final WritePathRig rig, final String id) {
        return () ->
                rig.call(
                        "POST",
                        "/states",
                        List.of(),
                        "{\"moves\":[{\"issue\":\"" + id + "\",\"to\":\"Analyzed\"}]}");
    }

    private static WritePaths.Entry entry(final String name) {
        return WritePaths.ALL.stream()
                .filter(each -> each.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    /** What is expected; a path that waits is named with what it waits for. */
    private static final class Expected {

        private static final List<String> READS =
                List.of(
                        "/workflow",
                        "/stories/finished?after=2026-01-01",
                        "/stories",
                        "/stories/{story}",
                        "/stories/{story}/issues",
                        "/work",
                        "/work/rules",
                        "/stories/{story}/work",
                        "/issues/{issue}",
                        "/issues/{issue}/work",
                        "/issues?story=none",
                        "/saves",
                        "/saves/{save}",
                        "/outline",
                        "/issues/{issue}/parts",
                        "/breaches",
                        "/search?words=works",
                        "/plans",
                        "/plans/{plan}",
                        "/plans/{plan}/events?since=1",
                        "/plans/{plan}/draft");

        /**
         * The status a read answers in a rig that holds no plan and queued no save under the name
         * it asks for; 200 for the others.
         */
        private static final Map<String, Integer> STATUS =
                Map.of(
                        "/plans/{plan}",
                        404,
                        "/plans/{plan}/events?since=1",
                        404,
                        "/plans/{plan}/draft",
                        404,
                        "/saves/{save}",
                        404);

        private static final Map<String, String> SAME_ITEM = new TreeMap<>();
        private static final Map<String, String> IN_FLIGHT = new TreeMap<>();
        private static final Map<String, String> PATHS = new TreeMap<>();

        private static void all(
                final Map<String, String> of, final String what, final String... names) {
            for (final String name : names) {
                of.put(name, what);
            }
        }

        static {
            all(
                    PATHS,
                    RECORD,
                    "addUnlistedIssue (four: 4 calls)",
                    "applyBoardChange, at its target",
                    "applyBoardChange, creates",
                    "applyBoardChange, creates of every part in a story, each blocked by the first",
                    "applyBoardChange, size and state",
                    "applyBoardChange, sizes",
                    "applyBoardChange, sizes of issues that join a story",
                    "applyBoardChange, title, worker, blockers, story and state",
                    "chooseReading (four: 4 calls)",
                    "comment (four: 4 calls)",
                    "createIssue (four: 4 calls)",
                    "createIssue, its issue left out of the answer (four: 4 calls)",
                    "createStory, from issues",
                    "createStory, with new issues",
                    "createStory, with new issues left out of the answer",
                    "discussIdea (four: 4 calls)",
                    "takeStageResult",
                    "the ask for a missing key",
                    "the settling of an offer whose work never lands",
                    "moveIssues",
                    "moveIssues, one the store cannot hold",
                    "orderStoryWork",
                    "orderStoryWork, a rework from Review with findings",
                    "previewCorrection, a priority (four: 4 calls)",
                    "previewCorrection, labels (four: 4 calls)",
                    "proposeStoryWork",
                    "resendSave, of a call",
                    "resendSave, of a run",
                    "saveCorrection, a priority (four: 4 calls)",
                    "saveCorrection, labels (four: 4 calls)",
                    "saveMoves",
                    "saveMoves, as many closed beside them",
                    "saveMoves, queued behind another of the same window",
                    "setBlockedBy",
                    "setFieldsOfMany",
                    "setIssueFields (four: 4 calls)",
                    "setIssueFields, of an issue read off the project right after it was made (four: 4 calls)",
                    "setIssueFields, its look runs inside the save",
                    "setIssueText (four: 4 calls)",
                    "setPriority (four: 4 calls)",
                    "setStoryIssues",
                    "setStoryText (four: 4 calls)",
                    "setWorker (four: 4 calls)",
                    "stopStoryWork",
                    "taskEvent ENDED",
                    "taskEvent LANDED",
                    "taskEvent REFUSED",
                    "taskEvent STARTED",
                    "taskEvent STARTED, of a task started by hand",
                    "taskEvent STOPPED",
                    "the Start of a taken offer kept as having made no task",
                    "the Start of a taken offer kept as sent",
                    "the take of an offer owed back",
                    "the place watch, a take given back",
                    "the place watch, a place read",
                    "the place watch, an issue freed",
                    "the report reader, an idea");
            all(
                    PATHS,
                    GOES_ON,
                    "dropSave",
                    "previewMoves",
                    "queryPlans (four: 4 calls)",
                    "queryTracker (four: 4 calls)",
                    "refreshItem (four: 4 calls)",
                    "refreshProject, the read it starts (four: 4 calls)",
                    "the place watch, a place left",
                    "the take of an offer's issues before its Start");
            all(
                    SAME_ITEM,
                    RECORD,
                    "setIssueFields (four: 4 calls)",
                    "setIssueText (four: 4 calls)",
                    "moveIssues",
                    "comment (four: 4 calls)");
            all(SAME_ITEM, GOES_ON, "refreshItem (four: 4 calls)");
            all(IN_FLIGHT, SAVE, "an item of the run");
            all(IN_FLIGHT, GOES_ON, "another item", "the board");
        }
    }
}
