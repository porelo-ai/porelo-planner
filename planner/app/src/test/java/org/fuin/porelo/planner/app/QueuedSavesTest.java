package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Saves taken into a project's queue and written by its worker in the order taken: a window's later
 * save of an item is judged on what its earlier save left, a restart resumes them with their
 * window, and a group written whole is kept to be read.
 */
class QueuedSavesTest {

    @TempDir Path directory;

    /** Runs a group's write at once, as a project with no other writer would. */
    private static final Fields SIZE = new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null);

    private static final Fields LARGER =
            new Fields(Set.of(Fields.Field.SIZE), "L", null, null, null);

    /**
     * A tracker that keeps each item's version and refuses a write whose basis names another, as
     * the adapter's expectation does; the board it answers lays each write's answer on it.
     */
    private static final class Tracker implements PlanningStore {

        /** The versions the tracker holds, by item. */
        final Map<String, String> live = new ConcurrentHashMap<>(Map.of("AA1", "a0", "AB2", "b0"));

        /** The board the store holds, each write's answer laid on it. */
        volatile Board board = boardOf(live);

        /** The version the write after the next one answers, so another writer changes it then. */
        final List<String> written = Collections.synchronizedList(new ArrayList<>());

        /** Run after each write stands, as another writer who changes the tracker meanwhile. */
        volatile Runnable afterWrite = () -> {};

        @Override
        public Board board() {
            return board;
        }

        @Override
        public Board refresh() {
            return board;
        }

        @Override
        public Written writeAlone(final Command command) {
            final String target = ((Command.SetFields) command).issue();
            final Version seen = command.basis().of(target);
            if (seen == null || !seen.equals(Version.of(live.get(target)))) {
                throw new StoreException.Changed(List.of(target));
            }
            final String next = target.toLowerCase(java.util.Locale.ROOT) + written.size();
            live.put(target, next);
            written.add(command.id());
            board = boardOf(live);
            final Board answered = board;
            afterWrite.run();
            return new Written.Done(answered, null);
        }

        @Override
        public Board readAfter(final Set<String> items) {
            return board;
        }
    }

    private static Issue issue(final String id, final String version) {
        return new Issue(
                id,
                "porelo-lib",
                "Title of " + id,
                "Ready",
                null,
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of(),
                Version.of(version),
                List.of());
    }

    private static Board boardOf(final Map<String, String> versions) {
        return new Board(
                new Revision("r-" + versions.get("AA1") + "-" + versions.get("AB2")),
                new Workflow(List.of("Ready", "Building", "Review", "Done"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(),
                List.of(issue("AA1", versions.get("AA1")), issue("AB2", versions.get("AB2"))));
    }

    private CommandOutbox outbox(final Tracker tracker) {
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        outbox.open(ids -> tracker.board);
        return outbox;
    }

    /** A window's save of one issue's size, judged on the board the window saw. */
    private static CommandGroup sized(
            final String group, final Fields fields, final Basis seen, final String window) {
        return new CommandGroup(
                        group,
                        List.of(
                                new Command.SetFields(
                                        group + "/c", "AA1", fields, seen, Recheck.none())))
                .from(window);
    }

    /** Runs the worker over the groups queued until it has nothing left, then drains. */
    private static void worked(final CommandRunner runner) throws InterruptedException {
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!runner.queued().isEmpty() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(runner.queued()).as("the worker ran every group").isEmpty();
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(worker.isAlive()).as("the worker ended with the drain").isFalse();
    }

    @Test
    void twoQueuedSavesOfOneWindowWritingTheSameIssueAreBothWritten() throws Exception {
        // Harm: a person's second move of an issue, sent before the first was written, refused as
        // changed by the person's own first move.
        final Tracker tracker = new Tracker();
        final Basis seen = Basis.of(tracker.board);
        final CommandOutbox outbox = outbox(tracker);
        final CommandRunner runner = new CommandRunner(outbox, tracker);

        runner.queue(sized("g1", SIZE, seen, "w1"));
        runner.queue(sized("g2", LARGER, seen, "w1"));
        assertThat(tracker.written).as("nothing is sent on the caller's thread").isEmpty();
        worked(runner);

        assertThat(tracker.written)
                .as("both written, in the order taken")
                .containsExactly("g1/c", "g2/c");
        assertThat(outbox.saved("g1")).as("the first kept written").isPresent();
        assertThat(outbox.saved("g2"))
                .as("the second kept written with the revision it left")
                .hasValueSatisfying(
                        saved -> {
                            assertThat(saved.window()).isEqualTo("w1");
                            assertThat(saved.revision())
                                    .isEqualTo(tracker.board.revision().value());
                            assertThat(saved.items()).containsExactly("AA1");
                        });
    }

    @Test
    void aChangeByAnotherWriterBetweenTwoQueuedSavesStillRefusesTheSecond() throws Exception {
        // Harm: a save queued behind the person's own earlier one written over a change another
        // writer made on the tracker in between.
        final Tracker tracker = new Tracker();
        final Basis seen = Basis.of(tracker.board);
        final CommandOutbox outbox = outbox(tracker);
        final CommandRunner runner = new CommandRunner(outbox, tracker);
        tracker.afterWrite =
                () -> {
                    // Another writer changes the issue right after the first save; the board the
                    // store holds still shows the first save's answer.
                    tracker.live.put("AA1", "changed by another");
                    tracker.afterWrite = () -> {};
                };

        runner.queue(sized("g1", SIZE, seen, "w1"));
        runner.queue(sized("g2", LARGER, seen, "w1"));
        worked(runner);

        assertThat(tracker.written).as("only the first written").containsExactly("g1/c");
        assertThat(tracker.live).containsEntry("AA1", "changed by another");
        assertThat(outbox.saved("g2")).as("not kept written").isEmpty();
        assertThat(outbox.told("g2").getFirst().state())
                .as("kept for the person")
                .isEqualTo(State.REFUSED);
    }

    @Test
    void anotherWindowsSaveIsNotJudgedBehindTheFirst() throws Exception {
        // Harm: a save judged on a version another window's save left, which its caller never
        // saw, written over that save.
        final Tracker tracker = new Tracker();
        final Basis seen = Basis.of(tracker.board);
        final CommandOutbox outbox = outbox(tracker);
        final CommandRunner runner = new CommandRunner(outbox, tracker);

        runner.queue(sized("g1", SIZE, seen, "w1"));
        runner.queue(sized("g2", LARGER, seen, "w2"));
        worked(runner);

        assertThat(tracker.written).containsExactly("g1/c");
        assertThat(outbox.told("g2").getFirst().state()).isEqualTo(State.REFUSED);
    }

    @Test
    void aRestartResumesAQueuedSaveWithItsWindow() throws Exception {
        // Harm: a save queued behind the person's own earlier one, left waiting at a stop, refused
        // after the restart because its window was not kept.
        final Tracker tracker = new Tracker();
        final Basis seen = Basis.of(tracker.board);
        final CommandOutbox first = outbox(tracker);
        final CommandRunner before = new CommandRunner(first, tracker);
        before.queue(sized("g1", SIZE, seen, "w1"));
        before.queue(sized("g2", LARGER, seen, "w1"));
        assertThat(before.drain(Duration.ofSeconds(5))).isTrue();

        final CommandOutbox again = outbox(tracker);
        assertThat(again.window("g1")).isEqualTo("w1");
        assertThat(again.window("g2")).as("its window kept across the restart").isEqualTo("w1");
        final CommandRunner after = new CommandRunner(again, tracker);
        after.feed(again.waiting());
        worked(after);

        assertThat(tracker.written).containsExactly("g1/c", "g2/c");
        assertThat(again.saved("g2")).isPresent();
    }

    @Test
    void aWrittenGroupIsKeptAndTheNewestThousandStay() {
        // Harm: an agent asking how its save ended told it is unknown although it was written, or
        // an outbox that grows with every save.
        final Tracker tracker = new Tracker();
        final CommandOutbox outbox = outbox(tracker);

        for (int each = 0; each <= CommandOutbox.MOST_WRITTEN; each++) {
            outbox.keep("g" + each, "", "r" + each, List.of("AA1"), Map.of());
        }

        assertThat(outbox.saved("g0")).as("the oldest dropped by the 1001st").isEmpty();
        assertThat(outbox.saved("g1")).as("the next oldest kept").isPresent();
        assertThat(outbox.saved("g" + CommandOutbox.MOST_WRITTEN))
                .hasValueSatisfying(saved -> assertThat(saved.revision()).isEqualTo("r1000"));
        outbox.close();
        final CommandOutbox again = outbox(tracker);
        assertThat(again.saved("g1")).as("kept across a restart").isPresent();
        assertThat(again.saved("g0")).isEmpty();
    }

    @Test
    void aFullOutboxKeepsWhatAWaitingSaveStandsOnAndTheWaitingSaveItself() {
        // Harm: with the outbox full, the person's second move loses the versions their first one
        // left, and is refused as changed by that move of their own.
        final Tracker tracker = new Tracker();
        final CommandOutbox outbox = outbox(tracker);
        outbox.enqueue(sized("g1", SIZE, Basis.of(tracker.board), "w1"));
        outbox.enqueue(sized("g2", SIZE, Basis.of(tracker.board), "w1"));
        outbox.begin("g1/c");
        outbox.done(
                List.of("g1/c"),
                Map.of(),
                new CommandOutbox.Left("g1", "r1", Map.of("AA1", "left-by-g1")));
        // Each takes near 100 KiB, so together they pass the file's bound several times.
        final List<String> many =
                java.util.stream.IntStream.range(0, 4000)
                        .mapToObj(each -> "a-repository-of-a-name#" + (100000 + each))
                        .toList();

        for (int each = 0; each < 600; each++) {
            outbox.keep("x" + each, "", "r" + each, many, Map.of());
        }

        assertThat(outbox.saved("x0")).as("an ended save made room").isEmpty();
        assertThat(outbox.saved("x599")).as("the newest end").isPresent();
        assertThat(outbox.saved("g1")).as("what the waiting save stands on").isPresent();
        assertThat(outbox.waiting()).as("never one that waits").containsExactly("g2");
        assertThat(outbox.rebase("g2")).as("put on what the first one left").isTrue();
        assertThat(outbox.told("g2").getFirst().judged()).containsEntry("AA1", "left-by-g1");
        outbox.close();
        final CommandOutbox again = outbox(tracker);
        assertThat(again.waiting()).as("a file that opens").containsExactly("g2");
    }

    /** How a first save of a window changes a story that a later one of it raises. */
    private enum SharedStory {
        RAISED {
            @Override
            List<Command> first(final Basis seen) {
                return raising("g1", "AB2", "High", seen);
            }
        },
        LIST_CHANGED {
            @Override
            List<Command> first(final Basis seen) {
                return List.of(
                        new Command.SetStoryIssues(
                                "g1/0", "ST1", List.of("AA1"), own(seen, "ST1"), Recheck.none()));
            }
        };

        /** The first save, which shares the story alone with the later one. */
        abstract List<Command> first(Basis seen);
    }

    private static Basis own(final Basis seen, final String item) {
        return new Basis(Map.of(item, java.util.Objects.requireNonNull(seen.of(item))));
    }

    /** A move of an issue that raises its story, as the planner queues one. */
    private static List<Command> raising(
            final String group, final String issue, final String priority, final Basis seen) {
        return List.of(
                new Command.Write(
                        group + "/0",
                        issue,
                        new org.fuin.porelo.planner.store.Writes(
                                Map.of(issue, "Building"), Map.of()),
                        own(seen, issue),
                        Recheck.none()),
                new Command.Write(
                        group + "/1",
                        "ST1",
                        new org.fuin.porelo.planner.store.Writes(
                                Map.of(), Map.of(), Map.of(), Map.of("ST1", priority)),
                        own(seen, "ST1"),
                        Recheck.none()));
    }

    /** A tracker of one story of two issues that refuses a write judged on an older version. */
    private static final class OneStory implements PlanningStore {

        final Map<String, String> live =
                new ConcurrentHashMap<>(Map.of("AA1", "a0", "AB2", "b0", "ST1", "s0"));

        final List<String> written = Collections.synchronizedList(new ArrayList<>());

        final java.util.concurrent.CountDownLatch inside =
                new java.util.concurrent.CountDownLatch(1);

        final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);

        private volatile List<String> issues = List.of("AA1", "AB2");

        private volatile Board board = made();

        private Board made() {
            return new Board(
                    new Revision("r" + written.size()),
                    new Workflow(
                                    List.of("Ready", "Building", "Review", "Done"),
                                    List.of(),
                                    List.of())
                            .marked(List.of("Building"), "Review"),
                    List.of(
                            new org.fuin.porelo.planner.store.Story(
                                    "ST1",
                                    "A story",
                                    "Ready",
                                    "Medium",
                                    null,
                                    issues,
                                    "",
                                    null,
                                    true,
                                    null,
                                    List.of(),
                                    Version.of(live.get("ST1")),
                                    List.of())),
                    List.of(
                            QueuedSavesTest.issue("AA1", live.get("AA1")),
                            QueuedSavesTest.issue("AB2", live.get("AB2"))));
        }

        @Override
        public Board board() {
            return board;
        }

        @Override
        public Board refresh() {
            return board;
        }

        @Override
        public Board readAfter(final Set<String> items) {
            return board;
        }

        @Override
        public void judge(final CommandGroup group) {}

        @Override
        public org.fuin.porelo.planner.store.GroupWritten write(
                final org.fuin.porelo.planner.store.Judgment judged, final List<Command> commands) {
            if (commands.getFirst().id().startsWith("g1/")) {
                inside.countDown();
                try {
                    if (!go.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("never let go");
                    }
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            synchronized (this) {
                for (final Command command : commands) {
                    final String target = org.fuin.porelo.planner.store.Rebasing.target(command);
                    if (!Version.of(live.get(target)).equals(command.basis().of(target))) {
                        throw new StoreException.Changed(List.of(target));
                    }
                }
                for (final Command command : commands) {
                    live.put(
                            org.fuin.porelo.planner.store.Rebasing.target(command),
                            "after-" + command.id());
                    if (command instanceof Command.SetStoryIssues set) {
                        issues = set.issues();
                    }
                    written.add(command.id());
                }
                board = made();
                return new org.fuin.porelo.planner.store.GroupWritten(
                        commands.stream()
                                .map(
                                        each ->
                                                (org.fuin.porelo.planner.store.CommandWritten)
                                                        new org.fuin.porelo.planner.store
                                                                .CommandWritten.Done(
                                                                each.id(), null))
                                .toList(),
                        board);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(SharedStory.class)
    void withAFullOutboxASaveThatSharesOnlyAStoryWithAnEarlierOneOfItsWindowStandsOnWhatItLeft(
            final SharedStory how) throws Exception {
        // Harm: a person moves two issues of one story, and the second move is refused because
        // their own first save changed the story.
        final OneStory tracker = new OneStory();
        final Basis seen = Basis.of(tracker.board());
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        outbox.open(ids -> tracker.board());
        final List<String> many =
                java.util.stream.IntStream.range(0, 40000)
                        .mapToObj(each -> "a-repository-of-a-name#" + (100000 + each))
                        .toList();
        for (int each = 0; each < 60; each++) {
            outbox.keep("x" + each, "", "r" + each, many, Map.of());
        }
        assertThat(outbox.saved("x0")).as("the outbox is full").isEmpty();
        final CommandRunner runner = new CommandRunner(outbox, tracker);
        runner.queue(new CommandGroup("g1", how.first(seen)).from("w1"));
        runner.queue(new CommandGroup("g2", raising("g2", "AA1", "Highest", seen)).from("w1"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            assertThat(tracker.inside.await(10, TimeUnit.SECONDS)).as("the first sent").isTrue();
            Thread.sleep(200);
            assertThat(runner.working("g2")).as("the second waits for the first").isEmpty();
            tracker.go.countDown();
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (runner.ordered() > 0 && System.nanoTime() < end) {
                Thread.sleep(5);
            }
        } finally {
            tracker.go.countDown();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }

        assertThat(tracker.written)
                .as("both, the later one last")
                .containsExactlyElementsOf(
                        java.util.stream.Stream.concat(
                                        how.first(seen).stream().map(Command::id),
                                        java.util.stream.Stream.of("g2/0", "g2/1"))
                                .toList());
        assertThat(outbox.saved("g2")).as("not refused for their own save").isPresent();
        assertThat(outbox.pending()).as("nothing refused or held").isEmpty();
    }

    @Test
    void aThousandLaterSavesNeverTakeWhatAWaitingSaveStandsOn() {
        // Harm: while a person's second move waits for the tracker, other saves push out what
        // their first one left, and it is refused as changed by that move of their own.
        final Tracker tracker = new Tracker();
        final CommandOutbox outbox = outbox(tracker);
        outbox.enqueue(sized("g1", SIZE, Basis.of(tracker.board), "w1"));
        outbox.enqueue(sized("g2", SIZE, Basis.of(tracker.board), "w1"));
        outbox.begin("g1/c");
        outbox.done(
                List.of("g1/c"),
                Map.of(),
                new CommandOutbox.Left("g1", "r1", Map.of("AA1", "left-by-g1")));

        for (int each = 0; each <= CommandOutbox.MOST_WRITTEN; each++) {
            outbox.keep("x" + each, "", "r" + each, List.of("AA1"), Map.of());
        }
        outbox.close();

        final CommandOutbox again = outbox(tracker);
        assertThat(again.saved("x" + CommandOutbox.MOST_WRITTEN)).as("the newest").isPresent();
        assertThat(again.saved("x0")).as("another made room").isEmpty();
        assertThat(again.saved("g1")).as("what the waiting save stands on").isPresent();
        assertThat(again.rebase("g2")).isTrue();
        assertThat(again.told("g2").getFirst().judged()).containsEntry("AA1", "left-by-g1");
    }

    @Test
    void anOutboxOfTheFormBeforeWindowsOpensWithNoWindow() throws IOException {
        // Harm: saves kept by the planner before the update lost or refused by the updated one.
        final Tracker tracker = new Tracker();
        final CommandOutbox first = outbox(tracker);
        first.enqueue(sized("g1", SIZE, Basis.of(tracker.board), "w1"));
        first.close();
        final Path file = directory.resolve(CommandOutbox.FILE);
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file));
        former.put("format", 7);
        CommandOutboxTest.formTen(former);
        former.remove("written");
        former.get("entries")
                .values()
                .forEach(
                        each -> {
                            ((tools.jackson.databind.node.ObjectNode) each).remove("window");
                            ((tools.jackson.databind.node.ObjectNode) each).remove("behind");
                        });
        Files.writeString(file, WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox(tracker);

        assertThat(again.waiting()).containsExactly("g1");
        assertThat(again.window("g1")).as("queued by no window").isEmpty();
    }

    @Test
    void aGroupKeptWrittenInTheFormBeforeNotesReadsWithNoNote() throws IOException {
        // Harm: saves kept written by the planner before the update refused as unreadable, or told
        // to the person as found or sent again by the planner though they were written as sent.
        final Tracker tracker = new Tracker();
        final CommandOutbox first = outbox(tracker);
        first.keep("g1", "", "r1", List.of("AA1"), Map.of());
        first.close();
        final Path file = directory.resolve(CommandOutbox.FILE);
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file));
        assertThat(former.get("format").asInt()).as("written in this form").isEqualTo(14);
        former.put("format", 9);
        CommandOutboxTest.formTen(former);
        former.get("written")
                .values()
                .forEach(each -> ((tools.jackson.databind.node.ObjectNode) each).remove("note"));
        Files.writeString(file, WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox(tracker);

        assertThat(again.saved("g1"))
                .as("kept, with no note")
                .hasValueSatisfying(
                        saved -> assertThat(saved.note()).isEqualTo(CommandOutbox.Note.NONE));
        again.keep("g2", "", "r2", List.of("AA1"), Map.of());
        assertThat(Files.readString(file))
                .as("written in the new form")
                .contains("\"format\":14", "\"note\":\"NONE\"");
        again.close();
    }
}
