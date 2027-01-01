package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * Which calls wait and which go on while a write of one item stands at GitHub. A call that waits is
 * seen at what it waits for, never by time: the work record's lock, a save in flight, or the
 * store's own lock. The limits here only end a broken test.
 */
class WriteBlockingTest {

    private static final String GOES_ON = StandingSave.GOES_ON;
    private static final String CALL = StandingSave.CALL;

    @TempDir Path state;

    /** A write stopped at its first write to GitHub. */
    private static StandingSave standing(final WritePathRig rig, final WritePathRig.Call write)
            throws Exception {
        return new StandingSave(rig, StandingSave.Hold.AT_ITS_CALL, write);
    }

    private WritePathRig rig(final String name) {
        return WritePathRig.sideBySide(state.resolve(name));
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
                try (StandingSave standing =
                        standing(rig, SaveKind.size(rig, WritePathRig.free(30)))) {
                    seen.put(entry.name(), standing.beside(call, true));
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
                try (StandingSave standing =
                        standing(rig, SaveKind.size(rig, WritePathRig.free(0)))) {
                    seen.put(name, standing.beside(call, true));
                }
            }
        }

        assertThat(seen).as("what each does on the item written").isEqualTo(Expected.SAME_ITEM);
    }

    @Test
    void aTakeThatWaitedForTheWriteOfAnotherItemMarksWritesAndKeepsItsClaim() throws Exception {
        // Harm: a take that waited for the board's call under way did nothing, so its Start goes
        // out with no issue taken.
        try (WritePathRig rig = rig("take")) {
            final String offer = WritePaths.ordered(rig, "Building", 1);
            try (StandingSave standing = standing(rig, SaveKind.size(rig, WritePathRig.free(30)))) {
                final var take =
                        new java.util.concurrent.atomic.AtomicReference<
                                org.fuin.porelo.planner.core.porelo.OfferTakes.Take>();

                assertThat(standing.beside(() -> take.set(rig.work().take(offer)), false))
                        .as("what the take does beside the write of the other item")
                        .isEqualTo(CALL);
                assertThat(take.get())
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
                StandingSave standing = standing(rig, SaveKind.size(rig, WritePathRig.free(30)))) {
            for (final String path : Expected.READS) {
                seen.put(
                        path,
                        standing.beside(
                                () -> {
                                    final String id =
                                            path.contains("{story}")
                                                    ? WritePathRig.story(1)
                                                    : path.contains("{save}")
                                                            ? "11111111-1111-4111-8111-111111111111"
                                                            : path.contains("{plan}")
                                                                    ? "no-such-plan"
                                                                    : path.contains("{analysis}")
                                                                            ? "no-such-analysis"
                                                                            : rig.issuesOf(1)
                                                                                    .getFirst();
                                    final var answer =
                                            rig.send(
                                                    "GET",
                                                    path,
                                                    path.contains("{attachment}")
                                                            ? List.of(id, "none")
                                                            : List.of(id),
                                                    "",
                                                    null);
                                    assertThat(answer.getStatus())
                                            .as(path)
                                            .isEqualTo(Expected.STATUS.getOrDefault(path, 200));
                                },
                                false));
            }
            seen.put(
                    "the run's view",
                    standing.beside(
                            () -> rig.work().view((board, snapshot) -> board.revision()), false));
        }

        assertThat(seen)
                .as("what each read does")
                .hasSize(Expected.READS.size() + 1)
                .allSatisfy((path, what) -> assertThat(what).as(path).isEqualTo(GOES_ON));
    }

    @Test
    void whileTheWriteOfAnAcceptStandsItsAnalysisIsRead() throws Exception {
        // Harm: the window shows no analysis of the project for as long as the tracker takes to
        // answer each write of an acceptance.
        try (WritePathRig rig = rig("accept")) {
            final String id = rig.answeredAnalysis(1);
            try (StandingSave standing =
                    standing(
                            rig,
                            () ->
                                    rig.call(
                                            "POST",
                                            "/analyses/{id}/accept",
                                            List.of(id),
                                            "{\"undecided\":[]}"))) {
                assertThat(
                                standing.beside(
                                        () ->
                                                assertThat(
                                                                rig.call(
                                                                                "GET",
                                                                                "/analyses/{id}",
                                                                                List.of(id),
                                                                                "")
                                                                        .path("state")
                                                                        .asString())
                                                        .as("as it stood before")
                                                        .isEqualTo("RUNNING"),
                                        false))
                        .as("what a read of the analysis does")
                        .isEqualTo(GOES_ON);
            }
        }
    }

    @Test
    void everyReadOfAProjectIsAmongThem() throws Exception {
        // Harm: a new read that waits for a write, which nothing here sends beside one.
        final List<String> described = new ArrayList<>();
        try (InputStream in =
                Objects.requireNonNull(
                        DescriptionController.class.getResourceAsStream(
                                "/" + DescriptionController.RESOURCE))) {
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
                            case "another item" -> SaveKind.size(rig, WritePathRig.free(30));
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
                try (StandingSave standing = standing(rig, save)) {
                    seen.put(what, standing.beside(call, true));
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
                        "/assistant",
                        "/stories/{story}/work",
                        "/issues/{issue}",
                        "/issues/{issue}/work",
                        "/issues?story=none",
                        "/saves",
                        "/saves/{save}",
                        "/outline",
                        "/issues/{issue}/parts",
                        "/items/{item}/attachments/{attachment}",
                        "/breaches",
                        "/search?words=works",
                        "/plan-candidates",
                        "/plans",
                        "/plans/{plan}",
                        "/plans/{plan}/events?since=1",
                        "/plans/{plan}/variants",
                        "/plans/{plan}/report",
                        "/plans/{plan}/draft",
                        "/plans/{plan}/watch",
                        "/plans/{plan}/work",
                        "/analyses/{analysis}");

        /**
         * The status a read answers in a rig that holds no plan or analysis and queued no save
         * under the name it asks for; 200 for the others.
         */
        private static final Map<String, Integer> STATUS =
                Map.of(
                        "/plans/{plan}",
                        404,
                        "/plans/{plan}/events?since=1",
                        404,
                        "/plans/{plan}/variants",
                        404,
                        "/plans/{plan}/report",
                        404,
                        "/plans/{plan}/draft",
                        404,
                        "/plans/{plan}/watch",
                        404,
                        "/plans/{plan}/work",
                        404,
                        "/saves/{save}",
                        404,
                        "/analyses/{analysis}",
                        404,
                        "/items/{item}/attachments/{attachment}",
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
            // What asks the tracker waits for the one call of the board under way, and for no more.
            all(
                    PATHS,
                    CALL,
                    "RunAccounts, a run that ended",
                    "acceptAllAnalysisPoints",
                    "acceptAnalysis",
                    "addUnlistedIssue (four: 4 calls)",
                    "applyBoardChange, at its target",
                    "applyBoardChange, creates",
                    "applyBoardChange, creates of every part in a story, each blocked by the first",
                    "applyBoardChange, size and state",
                    "applyBoardChange, sizes",
                    "applyBoardChange, sizes of issues that join a story",
                    "applyBoardChange, title, worker, blockers, story and state",
                    "attachFile (four: 4 calls)",
                    "chooseReading (four: 4 calls)",
                    "comment (four: 4 calls)",
                    "createIssue (four: 4 calls)",
                    "createIssue, its issue left out of the answer (four: 4 calls)",
                    "createStory, from issues",
                    "createStory, with new issues",
                    "createStory, with new issues left out of the answer",
                    "moveIssues",
                    "moveIssues, one the store cannot hold",
                    "orderStoryWork",
                    "orderStoryWork, a rework from Review with findings",
                    "orderStoryWork, into a state whose rule asks for the story's analysis",
                    "previewCorrection, labels (four: 4 calls)",
                    "releasePlan, of one story",
                    "releasePlan, with the blockers its analysis set",
                    "refreshItem (four: 4 calls)",
                    "refreshProject, the read it starts (four: 4 calls)",
                    "removeAttachment (four: 4 calls)",
                    "resendSave",
                    "resaveWork",
                    "saveCorrection, a priority (four: 4 calls)",
                    "saveCorrection, labels (four: 4 calls)",
                    "saveMoves",
                    "saveMoves, as many closed beside them",
                    "saveMoves, into a closed state the tracker answers as unchanged",
                    "saveMoves, queued behind another of the same window",
                    "setBlockedBy",
                    "startAssistant, for a story without issues (four: 4 calls)",
                    "setFieldsOfMany",
                    "setIssueFields (four: 4 calls)",
                    "setIssueFields, its look runs inside the save",
                    "setIssueFields, of an issue read off the project right after it was made (four: 4 calls)",
                    "setIssueText (four: 4 calls)",
                    "setPriority (four: 4 calls)",
                    "setStoryIssues",
                    "setStoryText (four: 4 calls)",
                    "setWorker (four: 4 calls)",
                    "issues a split made join a running plan",
                    "splitStory (four: 4 calls)",
                    // The stop stands in the record before; what waits is its issues' moves back.
                    "stopStoryWork, of a story being analyzed",
                    "takeStageResult",
                    "taskEvent ENDED",
                    "taskEvent STARTED, of a task started by hand",
                    "the landing of all the work a task had left unpushed",
                    "the moves back of a story's ended analysis",
                    "the moves of a draft's accepted analysis",
                    "the moves of a story's accepted analysis",
                    "the place watch, a take given back",
                    "the place watch, an issue freed",
                    "the stories left in their pre-analysis by assistants that ended",
                    "the take of an offer's issues before its Start");
            all(
                    PATHS,
                    GOES_ON,
                    "answerNeedsYou",
                    "changePlanInputs (four: 4 calls)",
                    "startAssistant (four: 4 calls)",
                    "dropSave",
                    "endAnalysis",
                    "movesOverWork",
                    "previewCorrection, a priority (four: 4 calls)",
                    "previewMoves",
                    "proposeStoryWork",
                    "reportTask",
                    "queryPlans (four: 4 calls)",
                    "queryTracker (four: 4 calls)",
                    "stopStoryWork",
                    "taskEvent LANDED",
                    "taskEvent REFUSED",
                    "taskEvent STARTED",
                    "taskEvent STOPPED",
                    "the Start of a taken offer kept as having made no task",
                    "the Start of a taken offer kept as sent",
                    "the ask for a missing key",
                    "the place watch, a place left",
                    "the place watch, a place read",
                    "the place watch, the address of a build's pull request",
                    "the release end a pass read for a waiting offer",
                    "the settling of an offer whose work never lands",
                    "the take of an offer owed back");
            all(
                    SAME_ITEM,
                    StandingSave.TURN,
                    // Its save is queued and gets its turn there.
                    "moveIssues",
                    "setIssueFields (four: 4 calls)",
                    "setIssueText (four: 4 calls)",
                    "comment (four: 4 calls)");
            all(SAME_ITEM, CALL, "refreshItem (four: 4 calls)");
            // A move is queued, so its call ends; its write has its turn after the run's.
            all(IN_FLIGHT, GOES_ON, "an item of the run");
            all(IN_FLIGHT, CALL, "another item");
            all(IN_FLIGHT, GOES_ON, "the board");
        }
    }
}
