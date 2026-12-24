package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Judgment;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.WrittenTogether;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Command groups run from the outbox without a project lock: one command per item at a time,
 * several items at once, each begun and ended on disk around its write.
 */
class CommandRunnerTest {

    @TempDir Path directory;

    /** Runs a resumed group's write at once, as a project with no other writer would. */
    private static Issue issue(final String id, final String state) {
        return new Issue(
                id,
                "porelo-lib",
                "Title of " + id,
                state,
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
                List.of());
    }

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Ready", "Building", "Review", "Done"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(),
                List.of(issues));
    }

    private static final Board BEFORE =
            board(issue("AA1", "Ready"), issue("AB2", "Ready"), issue("AC3", "Ready"));

    private static Command.Write move(final String id, final String issue, final String state) {
        return new Command.Write(
                id,
                issue,
                new Writes(Map.of(issue, state), Map.of()),
                Basis.of(BEFORE),
                Recheck.none());
    }

    /** A store that records its calls and answers each write as told. */
    private static final class Fake implements PlanningStore {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        volatile Board board = BEFORE;
        volatile Function<Command, Written> onWrite = command -> new Written.Done(null, null);
        volatile @Nullable RuntimeException judgeRefusal;
        volatile boolean readFails;
        volatile Runnable onJudge = () -> {};
        volatile Runnable onBoard = () -> {};

        @Override
        public Board board() {
            onBoard.run();
            return board;
        }

        @Override
        public Board refresh() {
            return board;
        }

        @Override
        public Board refreshItem(final String id) {
            return board;
        }

        @Override
        public void judge(final CommandGroup group) {
            calls.add("judge " + group.id());
            onJudge.run();
            final RuntimeException refusal = judgeRefusal;
            if (refusal != null) {
                throw refusal;
            }
        }

        @Override
        public Written writeAlone(final Command command) {
            calls.add("write " + command.id());
            return onWrite.apply(command);
        }

        /** Answers a judged group's write in one call as told, or as the older calls when not. */
        volatile @Nullable Function<List<Command>, List<CommandWritten>> onGroup;

        @Override
        public GroupWritten write(final Judgment judged, final List<Command> commands) {
            final Function<List<Command>, List<CommandWritten>> answer = onGroup;
            if (answer == null) {
                return PlanningStore.super.write(judged, commands);
            }
            calls.add("write " + String.join(",", commands.stream().map(Command::id).toList()));
            return new GroupWritten(answer.apply(commands), null);
        }

        /** Answers a group's writes together as told, or one after another when told nothing. */
        volatile @Nullable Function<List<Command.Write>, WrittenTogether> onTogether;

        /** Runs when writes come in together, before they are written. */
        volatile Runnable whileTogether = () -> {};

        /** The commands of each call that carried several, kept apart from the other calls. */
        final List<String> together = Collections.synchronizedList(new ArrayList<>());

        @Override
        public WrittenTogether writeTogether(final List<Command.Write> commands) {
            together.add(String.join(",", commands.stream().map(Command::id).toList()));
            whileTogether.run();
            final Function<List<Command.Write>, WrittenTogether> answer = onTogether;
            return answer != null
                    ? answer.apply(commands)
                    : PlanningStore.super.writeTogether(commands);
        }

        /** The commands each record of a task named, as "caller:id". */
        final List<String> named = Collections.synchronizedList(new ArrayList<>());

        /** Thrown once by the next record before it writes anything, as a planner that dies. */
        volatile @Nullable Error recordDies;

        @Override
        public Map<String, String> callerComments(
                final String caller,
                final Map<String, String> from,
                final List<Command> written,
                final Map<String, org.fuin.porelo.planner.store.CommandOutcome.Created> created) {
            final Error dies = recordDies;
            if (dies != null) {
                recordDies = null;
                throw dies;
            }
            written.forEach(command -> named.add(caller + ":" + command.id()));
            return Map.of();
        }

        /** Whether a version a write answered shows that write alone, by item and version. */
        volatile java.util.function.BiPredicate<String, org.fuin.porelo.planner.store.Version>
                shows = (id, version) -> true;

        @Override
        public boolean showsWriteAlone(
                final String id, final org.fuin.porelo.planner.store.Version version) {
            return shows.test(id, version);
        }

        @Override
        public Board readAfter(final Set<String> written) {
            calls.add("readAfter");
            if (readFails) {
                throw new StoreException.Unreachable("porelo-lib", "timed out");
            }
            return board;
        }
    }

    private CommandOutbox outbox() {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        outbox.open(ids -> BEFORE);
        return outbox;
    }

    /**
     * Where a command stands: among the kept ones, or in a save its caller was told the refusal of.
     */
    private static State state(final CommandOutbox outbox, final String group, final String id) {
        final CommandOutbox.Saved ended = outbox.saved(group).orElse(null);
        if (ended != null && ended.stopped()) {
            return ended.refused().stream()
                    .filter(each -> each.id().equals(id))
                    .map(CommandOutbox.Entry::state)
                    .findFirst()
                    .orElse(State.DONE);
        }
        return outbox.told(group).stream()
                .filter(told -> told.id().equals(id))
                .findFirst()
                .orElseThrow()
                .state();
    }

    @Test
    void twoItemsAreInsideTheirWritesAtOnce() throws Exception {
        // Harm: one save waiting for another's round trip to GitHub.
        final Fake store = new Fake();
        final CyclicBarrier both = new CyclicBarrier(2);
        store.onWrite =
                command -> {
                    try {
                        both.await(5, TimeUnit.SECONDS);
                    } catch (final Exception e) {
                        throw new IllegalStateException("the other write never came in", e);
                    }
                    return new Written.Done(null, null);
                };
        final CommandRunner runner = new CommandRunner(outbox(), store);

        final CompletableFuture<CommandOutcome> one =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))));
        final CompletableFuture<CommandOutcome> two =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g2", List.of(move("c2", "AB2", "Building")))));

        assertThat(one.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(two.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void oneItemsCommandsRunOneAfterAnother() throws Exception {
        // Harm: two writes of one item racing, so one overwrites the other unchecked.
        final Fake store = new Fake();
        final CountDownLatch firstInside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean secondInside = new AtomicBoolean();
        store.onWrite =
                command -> {
                    if (command.id().equals("c1")) {
                        firstInside.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        secondInside.set(true);
                    }
                    return new Written.Done(null, null);
                };
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> one =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))));
        assertThat(firstInside.await(10, TimeUnit.SECONDS))
                .as("the first write is inside")
                .isTrue();

        final CompletableFuture<CommandOutcome> two =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g2", List.of(move("c2", "AA1", "Review")))));
        // The second either waits for its turn or, wrongly, reaches the store.
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!runner.waits("g2") && !secondInside.get() && System.nanoTime() < end) {
            Thread.onSpinWait();
        }

        assertThat(secondInside).as("no second write while the first is inside").isFalse();
        assertThat(runner.waits("g2")).as("the second waits for its turn").isTrue();
        release.countDown();
        assertThat(one.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(two.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.calls).containsSubsequence("write c1", "write c2");
        assertThat(runner.ordered()).as("no save left in the order").isZero();
    }

    /**
     * Holds the write of the command named until told, and notes whether another came meanwhile.
     */
    private static final class Inside {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean another = new AtomicBoolean();

        Written write(final Command command, final String held) {
            if (command.id().equals(held)) {
                reached.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (release.getCount() > 0) {
                another.set(true);
            }
            return new Written.Done(null, null);
        }
    }

    private static Command.CreateIssue newIssue(final String id, final @Nullable String story) {
        return new Command.CreateIssue(
                id,
                new org.fuin.porelo.planner.store.NewIssue(
                        "porelo-lib",
                        "New",
                        "It works.",
                        "S",
                        Worker.MANUAL,
                        null,
                        "High",
                        story,
                        "Ready",
                        List.of()),
                Basis.none(),
                Recheck.none());
    }

    /** Runs both groups at once, the second while the first is at the store. */
    private void neverAtOnce(final Command first, final Command second) throws Exception {
        final Fake store = new Fake();
        final Inside inside = new Inside();
        store.onWrite = command -> inside.write(command, first.id());
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> one =
                CompletableFuture.supplyAsync(
                        () -> runner.submit(new CommandGroup("g1", List.of(first))));
        assertThat(inside.reached.await(10, TimeUnit.SECONDS)).as("the first is inside").isTrue();
        final CompletableFuture<CommandOutcome> two =
                CompletableFuture.supplyAsync(
                        () -> runner.submit(new CommandGroup("g2", List.of(second))));
        // The second either waits for its turn or, wrongly, reaches the store.
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!runner.waits("g2") && !inside.another.get() && System.nanoTime() < end) {
            Thread.onSpinWait();
        }

        assertThat(inside.another).as("no second write while the first is inside").isFalse();
        inside.release.countDown();
        assertThat(one.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(two.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void aNewIssueUnderAStoryAndAChangeOfThatStoryAreNeverWrittenAtOnce() throws Exception {
        // Harm: a story's list written from before the new issue, which then hangs under no story.
        neverAtOnce(newIssue("c1", "ST1"), raise("c2"));
    }

    @Test
    void twoNewIssuesOfOneRepositoryAreNeverMadeAtOnce() throws Exception {
        // Harm: two issues made side by side take one rank, and neither stands where it was put.
        neverAtOnce(newIssue("c1", null), newIssue("c2", null));
    }

    /**
     * A store that turns the first two writes of c1 away for the tracker's rate, before they wrote:
     * a run waits the first out itself and puts the save back to wait after the second.
     */
    private static Fake limitingTwice() {
        final Fake store = new Fake();
        final java.util.concurrent.atomic.AtomicInteger limits =
                new java.util.concurrent.atomic.AtomicInteger(2);
        store.onGroup =
                commands ->
                        commands.getFirst().id().equals("c1") && limits.getAndDecrement() > 0
                                ? List.of(
                                        new CommandWritten.Failed(
                                                "c1", limited(Duration.ofMillis(1))))
                                : List.of(new CommandWritten.Done(commands.getFirst().id(), null));
        return store;
    }

    /** What is told of a save put back to wait; it fails the first time. */
    private static Runnable failingOnce() {
        final AtomicBoolean fails = new AtomicBoolean(true);
        return () -> {
            if (fails.getAndSet(false)) {
                throw new IllegalStateException("its next run could not be set");
            }
        };
    }

    @Test
    void aGroupWhoseRunFailsBeforeItWroteKeepsItsPlaceBeforeALaterSaveOfItsIssue()
            throws Exception {
        // Harm: the later save is written first and the earlier one then puts its older value over
        // it.
        final Fake store = limitingTwice();
        final CommandRunner runner =
                new CommandRunner(outbox(), store, Duration.ofMillis(200), failingOnce());
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        runner.queue(new CommandGroup("g2", List.of(move("c2", "AA1", "Review"))).from("w2"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));

        until(() -> writes(store, "c1") == 3 && writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .containsExactly("write c1", "write c1", "write c1", "write c2");
        assertThat(runner.ordered()).as("no save left in the order").isZero();
    }

    @Test
    void aSaveWhoseCallerWaitedLeavesTheOrderWhenItsRunFails() throws Exception {
        // Harm: nobody tries it again here, so in the order it holds every later save of its issue
        // back for ever.
        final Fake store = limitingTwice();
        final CommandRunner runner =
                new CommandRunner(outbox(), store, Duration.ofMillis(200), failingOnce());

        assertThatThrownBy(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))))
                .hasMessageContaining("could not be set");

        assertThat(runner.ordered()).as("left the order").isZero();
    }

    @Test
    void aSaveWhoseCallerWaitsIsNamedAnewOnceItWakes() throws Exception {
        // Harm: its issue came into a story meanwhile, and it is written beside a save that
        // changes that story, judged on what the other is changing.
        final Fake store = new Fake();
        final Inside first = new Inside();
        final Inside third = new Inside();
        store.onWrite =
                command ->
                        command.id().equals("c3")
                                ? third.write(command, "c3")
                                : first.write(command, "c1");
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> one =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))));
        assertThat(first.reached.await(10, TimeUnit.SECONDS)).as("the first writes").isTrue();
        final Command reads =
                new Command.Write(
                        "c2",
                        "AA1",
                        new Writes(Map.of("AA1", "Review"), Map.of()),
                        Basis.of(BEFORE),
                        new Recheck(
                                java.util.EnumSet.of(Recheck.Need.PARENT),
                                Set.of("AA1"),
                                dependencies -> {}));
        final CompletableFuture<CommandOutcome> two =
                CompletableFuture.supplyAsync(
                        () -> runner.submit(new CommandGroup("g2", List.of(reads))));
        until(() -> runner.waits("g2"));
        store.board =
                new Board(
                        new Revision("r2"),
                        BEFORE.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                        "ST1",
                                        "A story",
                                        "Ready",
                                        "Low",
                                        null,
                                        List.of("AA1"),
                                        "",
                                        null)),
                        BEFORE.issues());
        final CompletableFuture<CommandOutcome> three =
                CompletableFuture.supplyAsync(
                        () -> runner.submit(new CommandGroup("g3", List.of(raise("c3")))));
        assertThat(third.reached.await(10, TimeUnit.SECONDS)).as("the story's writes").isTrue();

        first.release.countDown();
        one.get(10, TimeUnit.SECONDS);
        final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (writes(store, "c2") == 0 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        final long beside = writes(store, "c2");
        third.release.countDown();

        assertThat(beside).as("written beside the save of its story").isZero();
        assertThat(three.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(two.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void aSaveOnTheCallThatWritesWhatItDidNotNameIsToldOnceAndGoesOn() {
        // Harm: a save names too little when it takes its place, so another save of the same item
        // is written beside it, and nobody ever learns why one of the two was lost.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command instanceof Command.CreateIssue
                                ? new Written.Done(
                                        null, new CommandOutcome.Created("AD4", List.of()))
                                : new Written.Done(null, null);
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(CommandRunner.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try (var turn = runner.turns().admit(on("AA1"))) {
            turn.await();
            assertThat(turn.start(on("AA1"))).isTrue();
            runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
            assertThat(unnamed(lines.list)).as("it named what it wrote").isEmpty();
            runner.submit(new CommandGroup("g2", List.of(newIssue("c2", null))));
            runner.submit(new CommandGroup("g3", List.of(move("c3", "AD4", "Building"))));
            runner.submit(new CommandGroup("g4", List.of(move("c4", "AB2", "Building"))));
            assertThat(runner.submit(new CommandGroup("g5", List.of(move("c5", "AB2", "Review")))))
                    .as("the save goes on")
                    .isInstanceOf(CommandOutcome.Done.class);
        } finally {
            log.detachAppender(lines);
        }

        assertThat(unnamed(lines.list))
                .as("the repository of the new issue, never the issue made, and AB2 once")
                .satisfiesExactly(
                        line ->
                                assertThat(line)
                                        .contains("writes 1 ", "made")
                                        .doesNotContain("AD4"),
                        line -> assertThat(line).contains("writes 1 ", "AB2"));
    }

    private static List<String> unnamed(
            final List<ch.qos.logback.classic.spi.ILoggingEvent> lines) {
        return lines.stream()
                .filter(line -> line.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(line -> line.contains("did not name"))
                .toList();
    }

    @Test
    void aSaveWhoseCallerWaitsLeavesTheOrderWhenItCannotBeNamedAnew() throws Exception {
        // Harm: a failure between its place and its turn leaves it in the order, and no later save
        // of its issue is ever written.
        final Fake store = new Fake();
        final Inside inside = new Inside();
        store.onWrite = command -> inside.write(command, "c1");
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> one =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))));
        assertThat(inside.reached.await(10, TimeUnit.SECONDS)).as("the first writes").isTrue();
        final CompletableFuture<CommandOutcome> two = new CompletableFuture<>();
        final Thread second =
                Thread.ofPlatform()
                        .daemon(true)
                        .start(
                                () -> {
                                    try {
                                        two.complete(
                                                runner.submit(
                                                        new CommandGroup(
                                                                "g2",
                                                                List.of(
                                                                        move(
                                                                                "c2", "AA1",
                                                                                "Review")))));
                                    } catch (final Throwable failed) {
                                        two.completeExceptionally(failed);
                                    }
                                });
        until(() -> runner.waits("g2"));
        store.onBoard =
                () -> {
                    if (Thread.currentThread() == second) {
                        throw new LinkageError("no board");
                    }
                };

        inside.release.countDown();

        assertThat(one.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThatThrownBy(() -> two.get(10, TimeUnit.SECONDS)).hasRootCauseMessage("no board");
        assertThat(runner.ordered()).as("left the order").isZero();
    }

    @Test
    void aGroupThatLeftTheOutboxBetweenItsTriesLeavesTheWorkersQueue() throws Exception {
        // Harm: the worker picks a group that is gone over and over and never sleeps.
        final CommandOutbox outbox = outbox();
        final Fake store = new Fake();
        store.onGroup =
                commands -> List.of(new CommandWritten.Failed("c1", limited(Duration.ofMillis(1))));
        final java.util.concurrent.atomic.AtomicInteger tries =
                new java.util.concurrent.atomic.AtomicInteger();
        final CommandRunner runner =
                new CommandRunner(
                        outbox,
                        store,
                        Duration.ofMillis(20),
                        () -> {
                            if (tries.incrementAndGet() == 2) {
                                outbox.unqueue("g1");
                            }
                            throw new IllegalStateException("its next run could not be set");
                        });
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> tries.get() == 2);
            until(() -> runner.queued().isEmpty());
        } finally {
            runner.drain(Duration.ofSeconds(5));
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    void aSaveRefusedInOnePartKeepsThePlaceOfThePartThatWaits() throws Exception {
        // Harm: the part that waits loses its place as the whole save reads refused, and a later
        // save of its issue is written before it, which then puts the older value over it.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        commands.size() == 2
                                ? List.of(
                                        new CommandWritten.Failed(
                                                "c1",
                                                new StoreException.NotSavable(
                                                        "porelo-lib", "marker")),
                                        new CommandWritten.Failed(
                                                "c2", limited(Duration.ofMinutes(1))))
                                : List.of(new CommandWritten.Done(commands.getFirst().id(), null));
        final CommandRunner runner = new CommandRunner(outbox(clock), store);
        runner.submit(
                new CommandGroup(
                                "g1",
                                List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Review")))
                        .needing(Map.of("c2", List.of())));
        runner.queue(new CommandGroup("g2", List.of(move("c3", "AB2", "Building"))).from("w2"));
        runner.queue(new CommandGroup("g3", List.of(move("c4", "AC3", "Building"))).from("w3"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> writes(store, "c4") == 1);
        assertThat(writes(store, "c3")).as("not sent before the part that waits").isZero();

        clock.pass(Duration.ofMinutes(1));
        runner.resumeDue();
        until(() -> writes(store, "c3") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .as("the part that waited before the later save of its issue")
                .endsWith("write c2", "write c3");
    }

    /** A store's writes, each of the commands named held until it is let go. */
    private static final class HeldWrites {

        private final Map<String, CountDownLatch> inside = new java.util.HashMap<>();

        private final Map<String, CountDownLatch> go = new java.util.HashMap<>();

        HeldWrites(final Fake store, final String... commands) {
            for (final String command : commands) {
                inside.put(command, new CountDownLatch(1));
                go.put(command, new CountDownLatch(1));
            }
            store.onWrite =
                    command -> {
                        final CountDownLatch held = go.get(command.id());
                        if (held != null) {
                            java.util.Objects.requireNonNull(inside.get(command.id())).countDown();
                            try {
                                held.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return new Written.Done(null, null);
                    };
        }

        boolean inside(final String command) throws InterruptedException {
            return java.util.Objects.requireNonNull(inside.get(command)).await(5, TimeUnit.SECONDS);
        }

        void go(final String command) {
            java.util.Objects.requireNonNull(go.get(command)).countDown();
        }

        void goAll() {
            go.values().forEach(CountDownLatch::countDown);
        }
    }

    private static CommandGroup queuedMove(final int at, final String issue, final String state) {
        return new CommandGroup("g" + at, List.of(move("c" + at, issue, state))).from("w" + at);
    }

    @Test
    void queuedSavesOfTwoIssuesAreWrittenAtOnceAndEachIsToldAsTheOneBeingWritten()
            throws Exception {
        // Harm: one move the tracker does not answer holds up every move of other issues; or the
        // save under way is told as queued, or one still queued as saving.
        final Fake store = new Fake();
        final HeldWrites held = new HeldWrites(store, "c1", "c3");
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(queuedMove(1, "AA1", "Building"));
        runner.queue(queuedMove(2, "AA1", "Review"));
        runner.queue(queuedMove(3, "AB2", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            assertThat(held.inside("c1")).as("the first at the store").isTrue();
            assertThat(held.inside("c3")).as("the other issue's beside it").isTrue();

            assertThat(runner.working("g1")).as("the first").contains(List.of("AA1"));
            assertThat(runner.working("g3")).as("the other issue's").contains(List.of("AB2"));
            assertThat(runner.working("g2")).as("the one behind the first").isEmpty();
            assertThat(writes(store, "c2")).as("not written beside the first").isZero();

            held.go("c3");
            until(() -> runner.working("g3").isEmpty());
            assertThat(runner.working("g1")).as("still written").isPresent();
            held.go("c1");
            until(() -> writes(store, "c2") == 1);
        } finally {
            held.goAll();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .as("each written once")
                .containsExactlyInAnyOrder("write c1", "write c2", "write c3");
        assertThat(runner.ordered()).as("no place left").isZero();
    }

    /** A move of a window as the planner queues it: judged on the version of its own item alone. */
    private static CommandGroup ofOneWindow(final int at, final String issue, final String state) {
        return new CommandGroup("g" + at, List.of(onItsOwn("c" + at, issue, state))).from("w");
    }

    private static Command.Write onItsOwn(final String id, final String issue, final String state) {
        return new Command.Write(
                id,
                issue,
                new Writes(Map.of(issue, state), Map.of()),
                new Basis(
                        Map.of(
                                issue,
                                java.util.Objects.requireNonNull(Basis.of(BEFORE).of(issue)))),
                Recheck.none());
    }

    private static List<String> written(final Fake store) {
        return store.calls.stream().filter(call -> call.startsWith("write ")).toList();
    }

    @Test
    void movesOfTwoIssuesOfOneWindowAreWrittenAtOnceAndListedInTheOrderSent() throws Exception {
        // Harm: a person's move waits for their own move of another issue, which the tracker does
        // not answer; or the window shows its waiting moves in another order than it sent them.
        final Fake store = new Fake();
        final HeldWrites held = new HeldWrites(store, "c1", "c2");
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        runner.queue(ofOneWindow(1, "AA1", "Building"));
        runner.queue(ofOneWindow(2, "AB2", "Building"));
        runner.queue(ofOneWindow(3, "AA1", "Review"));
        runner.queue(ofOneWindow(4, "AB2", "Review"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            assertThat(held.inside("c1")).as("the first at the store").isTrue();
            assertThat(held.inside("c2")).as("the other issue's beside it").isTrue();
            assertThat(outbox.pending())
                    .extracting(CommandOutbox.Group::id)
                    .containsExactly("g1", "g2", "g3", "g4");
            held.go("c2");
            until(() -> writes(store, "c4") == 1);
            until(() -> outbox.saved("g4").isPresent());
            assertThat(outbox.pending())
                    .as("the later ones ended, the others as they were sent")
                    .extracting(CommandOutbox.Group::id)
                    .containsExactly("g1", "g3");
            assertThat(writes(store, "c3")).as("behind the first of its issue").isZero();
        } finally {
            held.goAll();
            until(() -> runner.ordered() == 0);
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(written(store))
                .as("each once")
                .containsExactlyInAnyOrder("write c1", "write c2", "write c3", "write c4");
    }

    @Test
    void aMovePutBackByTheTrackersLimitKeepsEveryLaterOneOfItsWindowBehindIt() throws Exception {
        // Harm: a person's later move is written while their earlier one waits to be sent again,
        // so what they did first stands last.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        final CountDownLatch tried = new CountDownLatch(1);
        final AtomicBoolean limited = new AtomicBoolean(true);
        store.onGroup =
                commands -> {
                    final String id = commands.getFirst().id();
                    if (id.equals("c1") && limited.get()) {
                        tried.countDown();
                        return List.of(
                                new CommandWritten.Failed("c1", limited(Duration.ofMinutes(1))));
                    }
                    return List.of(new CommandWritten.Done(id, null));
                };
        final CommandRunner runner = new CommandRunner(outbox(clock), store);
        runner.queue(ofOneWindow(1, "AA1", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        assertThat(tried.await(5, TimeUnit.SECONDS)).as("the first tried").isTrue();
        until(() -> runner.working("g1").isEmpty());
        runner.queue(ofOneWindow(2, "AB2", "Building"));
        runner.queue(queuedMove(3, "AC3", "Building"));
        until(() -> writes(store, "c3") == 1);
        Thread.sleep(100);
        assertThat(writes(store, "c2")).as("behind the one put back").isZero();

        limited.set(false);
        clock.pass(Duration.ofMinutes(1));
        runner.resumeDue();
        until(() -> writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(written(store)).containsExactly("write c1", "write c3", "write c1", "write c2");
    }

    @Test
    void aMoveWhoseTryFailedKeepsEveryLaterOneOfItsWindowBehindIt() throws Exception {
        // Harm: a person's later move is written while their earlier one waits for another try.
        final Fake store = limitingTwice();
        final CountDownLatch failed = new CountDownLatch(1);
        final Runnable fails = failingOnce();
        final CommandRunner runner =
                new CommandRunner(
                        outbox(),
                        store,
                        Duration.ofMillis(500),
                        () -> {
                            failed.countDown();
                            fails.run();
                        });
        runner.queue(ofOneWindow(1, "AA1", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        assertThat(failed.await(5, TimeUnit.SECONDS)).as("the first try failed").isTrue();
        until(() -> runner.working("g1").isEmpty());
        runner.queue(ofOneWindow(2, "AB2", "Building"));
        until(() -> writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(written(store))
                .as("the later one once the first stands")
                .containsExactly("write c1", "write c1", "write c1", "write c2");
    }

    @Test
    void aSaveJudgedOnAnItemAnEarlierOneOfItsWindowWritesWaitsForIt() throws Exception {
        // Harm: a save is judged on a version that its window's own save beside it replaces, and is
        // refused as changed by the person's own move.
        final Fake store = new Fake();
        final HeldWrites held = new HeldWrites(store, "c1");
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(ofOneWindow(1, "AA1", "Building"));
        // It writes another issue and no rule of it reads the first, but it saw both.
        runner.queue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))).from("w"));
        runner.queue(ofOneWindow(3, "AC3", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            assertThat(held.inside("c1")).as("the first at the store").isTrue();
            Thread.sleep(200);
            assertThat(writes(store, "c2")).as("judged on what the first writes").isZero();
            held.go("c1");
            until(() -> writes(store, "c2") == 1 && writes(store, "c3") == 1);
        } finally {
            held.goAll();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    void aMoveSavedInPartBesideAnotherOfItsWindowTouchesNeitherThatOneNorItsOwnSavedPart()
            throws Exception {
        // Harm: the part of a person's move the tracker refuses takes the move beside it along, or
        // the part that stands is written again.
        final Fake store = new Fake();
        final java.util.concurrent.CyclicBarrier both = new java.util.concurrent.CyclicBarrier(2);
        store.onGroup =
                commands -> {
                    if (commands.stream().noneMatch(each -> each.id().equals("c4"))) {
                        try {
                            both.await(5, TimeUnit.SECONDS);
                        } catch (final Exception e) {
                            throw new IllegalStateException("not beside each other", e);
                        }
                    }
                    return commands.stream()
                            .map(
                                    each ->
                                            each.id().equals("c2")
                                                    ? new CommandWritten.Failed(
                                                            "c2",
                                                            new StoreException.NotSavable(
                                                                    "porelo-lib", "marker"))
                                                    : (CommandWritten)
                                                            new CommandWritten.Done(
                                                                    each.id(), null))
                            .toList();
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        runner.queue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        onItsOwn("c1", "AA1", "Building"),
                                        onItsOwn("c2", "AC3", "Review")))
                        .needing(Map.of("c2", List.of()))
                        .from("w"));
        runner.queue(ofOneWindow(3, "AB2", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> runner.ordered() == 0);
            runner.queue(ofOneWindow(4, "AA1", "Review"));
            until(() -> writes(store, "c4") == 1);
            until(() -> runner.ordered() == 0);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(written(store))
                .as("each sent once, the later one of the saved part's issue last")
                .containsExactlyInAnyOrder("write c1,c2", "write c3", "write c4")
                .endsWith("write c4");
        assertThat(state(outbox, "g1", "c2")).as("the refused part").isEqualTo(State.REFUSED);
        assertThat(outbox.saved("g3")).as("the one beside it").isPresent();
        assertThat(outbox.saved("g4")).as("the later one").isPresent();
    }

    @Test
    void twoMovesCutByAStopBesideEachOtherStandOnceAndALaterOneOfTheIssueComesLast()
            throws Exception {
        // Harm: of two moves under way when the planner ends one is sent twice or lost, or a later
        // move of the same issue is written before it after the start.
        final Fake store = new Fake();
        final HeldWrites held = new HeldWrites(store, "c1", "c2");
        final CommandOutbox first = outbox();
        final CommandRunner before = new CommandRunner(first, store);
        before.queue(ofOneWindow(1, "AA1", "Building"));
        before.queue(ofOneWindow(2, "AB2", "Building"));
        before.queue(ofOneWindow(3, "AA1", "Review"));
        final Thread worker = Thread.ofPlatform().start(() -> before.work(() -> {}));
        assertThat(held.inside("c1")).as("the first at the store").isTrue();
        assertThat(held.inside("c2")).as("the second beside it").isTrue();
        assertThat(before.drain(Duration.ofMillis(100))).as("both ended in time").isFalse();
        // The first stands at the tracker, though its answer came too late; the second does not.
        store.board = board(issue("AA1", "Building"), issue("AB2", "Ready"), issue("AC3", "Ready"));
        held.goAll();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        store.calls.clear();
        store.onWrite = command -> new Written.Done(null, null);

        final CommandOutbox again =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        again.open(ids -> store.board);
        final CommandRunner after = new CommandRunner(again, store);
        after.opened();
        after.feed(again.waiting());
        final Thread next = Thread.ofPlatform().start(() -> after.work(() -> {}));
        until(() -> after.ordered() == 0);
        assertThat(after.drain(Duration.ofSeconds(5))).isTrue();
        next.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(written(store))
                .as("the one that did not stand sent again, the one that did not, the later last")
                .containsExactlyInAnyOrder("write c2", "write c3");
        assertThat(again.pending()).as("nothing left").isEmpty();
    }

    @Test
    void theWorkerLeavesAResultAStopCutOffUntilTheTrackerMustShowItsTry() throws Exception {
        // Harm: a stage's result whose write the tracker does not show yet is sent a second time,
        // so its comment stands twice.
        final VirtualClock clock = new VirtualClock();
        final org.fuin.porelo.planner.store.StageResult result =
                new org.fuin.porelo.planner.store.StageResult(
                        org.fuin.porelo.planner.store.StageResult.Kind.ESTIMATE,
                        List.of(
                                new org.fuin.porelo.planner.store.StageResult.ForIssue(
                                        "AA1",
                                        "Ready",
                                        "Building",
                                        null,
                                        "S",
                                        "One file.",
                                        30,
                                        List.of(),
                                        List.of())));
        final CommandOutbox first = outbox(clock);
        first.enqueue(
                new CommandGroup(
                        "r",
                        List.of(
                                new Command.SaveResult(
                                        "r/0",
                                        "AA1",
                                        result,
                                        null,
                                        Basis.of(BEFORE),
                                        Recheck.none())),
                        true));
        first.begin("r/0");
        first.close();
        final Fake store = new Fake();
        final CommandOutbox again = outbox(clock);
        assertThat(again.resultCutOff("r")).as("cut off as it was sent").isTrue();
        final CommandRunner runner = new CommandRunner(again, store);
        runner.feed(List.of("r"));
        runner.queue(ofOneWindow(2, "AB2", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> writes(store, "c2") == 1);
            Thread.sleep(100);
            assertThat(writes(store, "r/0")).as("before its wait has passed").isZero();
            clock.pass(again.untoldWait().plusSeconds(1));
            runner.resumeDue();
            until(() -> writes(store, "r/0") == 1);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(writes(store, "r/0")).as("sent once").isEqualTo(1);
    }

    @Test
    void anErrorInOneQueuedWriteHoldsWhatItTouchesUntilTheNextStartAndStopsNoOther()
            throws Exception {
        // Harm: after one save that met an Error in its write no other queued save is written until
        // the next start; or a later save of its issue goes out, judged on what nobody knows.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c1")) {
                        throw new StackOverflowError();
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        runner.queue(queuedMove(1, "AA1", "Building"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> writes(store, "c1") == 1);
            until(() -> runner.working("g1").isEmpty());
            runner.queue(queuedMove(2, "AA1", "Review"));
            runner.queue(queuedMove(3, "AB2", "Building"));
            until(() -> writes(store, "c3") == 1);
            until(() -> runner.queued().equals(List.of("g2")));
            assertThat(runner.working("g1")).as("no claim left").isEmpty();
            assertThatThrownBy(
                            () ->
                                    runner.submit(
                                            new CommandGroup(
                                                    "g4", List.of(move("c4", "AA1", "Review")))))
                    .as("a caller's own save of it is told at once")
                    .isInstanceOf(StoreException.Busy.class);
            Thread.sleep(100);
            assertThat(writes(store, "c2")).as("judged on an end nobody knows").isZero();
            assertThat(writes(store, "c4")).as("the caller's too").isZero();
            assertThat(state(outbox, "g1", "c1"))
                    .as("begun, for the next start to settle")
                    .isEqualTo(State.IN_FLIGHT);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(writes(store, "c1")).as("not sent again").isEqualTo(1);
    }

    @Test
    void aQueuedSaveThatMetAnErrorAsItsTurnBeganIsTriedAgainBeforeALaterOne() throws Exception {
        // Harm: a save whose turn began and that met an Error before its run holds its issue for
        // good, as nothing starts it again.
        final Fake store = new Fake();
        final java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(queuedMove(1, "AA1", "Building"));
        runner.queue(queuedMove(2, "AA1", "Review"));
        runner.onTurn(
                group -> {
                    if (asked.incrementAndGet() == 1) {
                        throw new LinkageError("as its turn began");
                    }
                });
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> writes(store, "c2") == 1);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .containsExactly("write c1", "write c2");
        assertThat(runner.ordered()).as("no place left").isZero();
    }

    @Test
    void aQueuedSaveNoThreadWasStartedForIsTriedAgainAndHoldsNoOtherOfItsWindow() throws Exception {
        // Harm: one thread the system does not give ends the worker for good, leaves a stop
        // waiting for a save nobody runs, or holds a person's moves of other issues.
        final Fake store = new Fake();
        final CommandRunner runner =
                new CommandRunner(outbox(), store, Duration.ofMillis(400), () -> {});
        runner.queue(ofOneWindow(1, "AA1", "Building"));
        runner.queue(ofOneWindow(2, "AB2", "Building"));
        final java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();
        runner.startsBy(
                thread -> {
                    if (asked.incrementAndGet() == 1) {
                        throw new IllegalStateException("no thread");
                    }
                    thread.start();
                });
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> writes(store, "c1") == 1 && writes(store, "c2") == 1);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).as("none left counted").isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .as("the other went meanwhile")
                .containsExactly("write c2", "write c1");
    }

    @Test
    void aQueuedSaveThatMetAnErrorBeforeItWasSentIsTriedAgainBeforeALaterOne() throws Exception {
        // Harm: a save that met an Error before it was sent is forgotten until the next start,
        // which then puts its older value over a later save of its issue.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(queuedMove(1, "AA1", "Building"));
        final Thread test = Thread.currentThread();
        store.onBoard =
                () -> {
                    if (Thread.currentThread() != test) {
                        store.onBoard = () -> {};
                        throw new LinkageError("no board");
                    }
                };
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            runner.queue(queuedMove(2, "AA1", "Review"));
            until(() -> writes(store, "c2") == 1);
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .containsExactly("write c1", "write c2");
        assertThat(runner.ordered()).as("no place left").isZero();
    }

    @Test
    void aStopWaitsForEveryQueuedSaveUnderWayAndBeginsNoOther() throws Exception {
        // Harm: of several saves under way at a stop one is cut in its write, or a further one is
        // begun with less than its whole time left.
        final Fake store = new Fake();
        final HeldWrites held = new HeldWrites(store, "c1", "c2");
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        runner.queue(queuedMove(1, "AA1", "Building"));
        runner.queue(queuedMove(2, "AB2", "Building"));
        runner.queue(queuedMove(3, "AA1", "Review"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            assertThat(held.inside("c1")).as("the first at the store").isTrue();
            assertThat(held.inside("c2")).as("the second at the store").isTrue();
            runner.takeNoMore();
            final CompletableFuture<Boolean> drained =
                    CompletableFuture.supplyAsync(() -> runner.drain(Duration.ofSeconds(20)));

            held.go("c1");
            until(() -> runner.working("g1").isEmpty());
            assertThatThrownBy(() -> drained.get(300, TimeUnit.MILLISECONDS))
                    .as("the stop waits for the second too")
                    .isInstanceOf(TimeoutException.class);
            held.go("c2");

            assertThat(drained.get(10, TimeUnit.SECONDS)).as("all ended in time").isTrue();
        } finally {
            held.goAll();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(worker.isAlive()).as("the worker ended").isFalse();
        assertThat(writes(store, "c3")).as("the one behind the first, not begun").isZero();
        final CommandOutbox next = outbox();
        assertThat(next.pending())
                .as("left for the next start")
                .extracting(CommandOutbox.Group::id)
                .containsExactly("g3");
        next.close();
    }

    @Test
    void noMoreQueuedSavesAreUnderWayThanTheMostAndNoneIsPassedOver() throws Exception {
        // Harm: a long queue starts a thread for each save, or one beyond the most is forgotten.
        final int all = CommandRunner.MOST_AT_ONCE + 2;
        final String[] commands = new String[all];
        final Issue[] issues = new Issue[all];
        for (int at = 0; at < all; at++) {
            commands[at] = "c" + at;
            issues[at] = issue("AD" + at, "Ready");
        }
        final Fake store = new Fake();
        store.board = board(issues);
        final HeldWrites held = new HeldWrites(store, commands);
        final CommandRunner runner = new CommandRunner(outbox(), store);
        for (int at = 0; at < all; at++) {
            runner.queue(queuedMove(at, "AD" + at, "Building"));
        }
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            for (int at = 0; at < CommandRunner.MOST_AT_ONCE; at++) {
                assertThat(held.inside("c" + at)).as("save %s at the store", at).isTrue();
            }
            Thread.sleep(200);
            assertThat(store.calls.stream().filter(call -> call.startsWith("write ")))
                    .as("the saves under way")
                    .hasSize(CommandRunner.MOST_AT_ONCE);
            held.goAll();
            until(() -> runner.ordered() == 0);
        } finally {
            held.goAll();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .as("each written once")
                .doesNotHaveDuplicates()
                .hasSize(all);
    }

    @Test
    void savesTheTrackerLimitedTakeNoPlaceOfThoseUnderWay() throws Exception {
        // Harm: as many saves as may be under way at once wait for the tracker's limit, and every
        // other one waits with them.
        final int limited = CommandRunner.MOST_AT_ONCE + 1;
        final Issue[] issues = new Issue[limited + 1];
        for (int at = 0; at <= limited; at++) {
            issues[at] = issue("AD" + at, "Ready");
        }
        final Fake store = new Fake();
        store.board = board(issues);
        store.onGroup =
                commands ->
                        commands.getFirst().id().equals("c" + limited)
                                ? List.of(new CommandWritten.Done("c" + limited, null))
                                : List.of(
                                        new CommandWritten.Failed(
                                                commands.getFirst().id(),
                                                limited(Duration.ofMinutes(1))));
        final CommandRunner runner = new CommandRunner(outbox(new VirtualClock()), store);
        for (int at = 0; at <= limited; at++) {
            runner.queue(queuedMove(at, "AD" + at, "Building"));
        }
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            until(() -> writes(store, "c" + limited) == 1);
            until(() -> runner.ordered() == limited);
            for (int at = 0; at <= limited; at++) {
                // A limited save stays in the order, which tells nothing of its thread's end.
                final String save = "g" + at;
                until(() -> runner.working(save).isEmpty());
            }
        } finally {
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    void aSaveBehindOneTheTrackerLimitedWaitsForItAndNoOther() throws Exception {
        // Harm: a later save of an issue written before the earlier one the tracker held back,
        // which then puts the older value over it.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        final AtomicBoolean limited = new AtomicBoolean(true);
        store.onGroup =
                commands ->
                        commands.getFirst().id().equals("c1") && limited.get()
                                ? List.of(
                                        new CommandWritten.Failed(
                                                "c1", limited(Duration.ofMinutes(1))))
                                : List.of(new CommandWritten.Done(commands.getFirst().id(), null));
        final CommandRunner runner = new CommandRunner(outbox(clock), store);
        runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        runner.queue(new CommandGroup("g2", List.of(move("c2", "AA1", "Review"))).from("w2"));
        runner.queue(new CommandGroup("g3", List.of(move("c3", "AB2", "Building"))).from("w3"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> writes(store, "c3") == 1);
        assertThat(writes(store, "c2")).as("not sent before the one held back").isZero();

        limited.set(false);
        clock.pass(Duration.ofMinutes(1));
        runner.resumeDue();
        until(() -> writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .containsExactly("write c1", "write c3", "write c1", "write c2");
    }

    @Test
    void aSaveWhoseCallerHoldsTheLockGoesAheadOfTheOnesThatNeedIt() throws Exception {
        // Harm: a run's save waits for a queued one, whose worker waits for the lock the run holds.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));

        final CompletableFuture<CommandOutcome> under =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g2", List.of(move("c2", "AA1", "Review")))));

        assertThat(under.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.calls).contains("write c2").doesNotContain("write c1");
    }

    private static org.fuin.porelo.planner.store.SaveOrder.Names on(final String... items) {
        return new org.fuin.porelo.planner.store.SaveOrder.Names(Set.of(items), Set.of());
    }

    @Test
    void aSaveOnTheCallThatWaitedAsLongAsItMayIsBusyAndLeavesTheOrder() throws Exception {
        // Harm: a caller hangs behind a save that never ends, or is written after it gave up.
        final CommandRunner runner = new CommandRunner(outbox(), new Fake());
        runner.callsWait(Duration.ofMillis(50));
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        try (var turn = runner.turns().admit(on("AA1"))) {
            assertThatThrownBy(turn::await).isInstanceOf(StoreException.Busy.class);
            assertThatThrownBy(() -> turn.start(on("AB2")))
                    .as("started late, though nothing holds it back any more")
                    .isInstanceOf(StoreException.Busy.class);
        }

        assertThat(runner.ordered()).as("the saves still in the order").isEqualTo(1);
    }

    @Test
    void theSavesOfOneCallWaitTogetherNoLongerThanTheCallHasTimeLeft() throws Exception {
        // Harm: a call of many items waits for each as long as for one, past its caller's end; or
        // an item begun is cut though nothing holds it back.
        final CommandRunner runner = new CommandRunner(outbox(), new Fake());
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        final CallBudget.Started spent = new CallBudget.Started(() -> 100L, 0L, 100L);

        ScopedValue.where(CallBudget.CALL, spent)
                .run(
                        () -> {
                            try (var turn = runner.turns().admit(on("AA1"))) {
                                assertThatThrownBy(turn::await)
                                        .as("held back with no time left")
                                        .isInstanceOf(StoreException.Busy.class);
                            }
                            try (var turn = runner.turns().admit(on("AB2"))) {
                                turn.await();
                                assertThat(turn.start(on("AB2")))
                                        .as("one that nothing holds back goes on")
                                        .isTrue();
                            }
                        });
    }

    @Test
    void aSaveWithItsPlaceIsPassedByNoneAndOneNotSentAfterAllHoldsNoneBack() {
        // Harm: a save that waited already begins between a run's mark and its save; or a run whose
        // mark was refused holds every later save of its issue for ever.
        final CommandRunner runner = new CommandRunner(outbox(), new Fake());
        final CommandGroup group =
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building")));
        try (var earlier = runner.turns().admit(on("AA1"))) {
            final var place = runner.place(group);

            assertThat(earlier.start(on("AA1"))).as("begun beside the place").isFalse();
            place.close();
            assertThat(earlier.start(on("AA1"))).as("begun once the place is given up").isTrue();
        }

        assertThat(runner.ordered()).as("the saves still in the order").isZero();
    }

    @Test
    void aSaveWithItsPlaceIsNotSentOnceTheStopBeganAndLeavesTheOrder() {
        // Harm: a stop writes a save it should leave, or waits for one that never comes.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        final CommandGroup group = new CommandGroup("g1", List.of(move("c1", "AA1", "Building")));
        final var place = runner.place(group);
        runner.takeNoMore();

        assertThatThrownBy(() -> runner.submit(group)).isInstanceOf(StoreException.Busy.class);

        place.close();
        assertThat(store.calls).as("sent").doesNotContain("write c1");
        assertThat(outbox.waiting()).as("kept for the next start").isEmpty();
        assertThat(runner.ordered()).as("the saves still in the order").isZero();
    }

    @Test
    void aStopEndsTheWaitOfASaveOnTheCallAtOnce() throws Exception {
        // Harm: a project that is closed waits for a save that can never start.
        final CommandRunner runner = new CommandRunner(outbox(), new Fake());
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        final CompletableFuture<Boolean> ended =
                CompletableFuture.supplyAsync(
                        () -> {
                            try (var turn = runner.turns().admit(on("AA1"))) {
                                turn.await();
                                return false;
                            } catch (final StoreException.Busy busy) {
                                return true;
                            }
                        });
        until(() -> runner.ordered() == 2);
        runner.drain(Duration.ofSeconds(5));

        assertThat(ended.get(10, TimeUnit.SECONDS)).as("ended as busy").isTrue();
    }

    @Test
    void aBegunStopTellsAWaitingSaveOnTheCallAtOnceAndLetsTheRunningOneEnd() throws Exception {
        // Harm: a caller hears only after a minute that its save was not sent, and holds the stop
        // up meanwhile; or the save that runs is cut between its groups.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        try (var running = runner.turns().admit(on("AA1"))) {
            running.await();
            assertThat(running.start(on("AA1"))).as("the first save runs").isTrue();
            final CompletableFuture<Boolean> waits =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try (var turn = runner.turns().admit(on("AA1"))) {
                                    turn.await();
                                    return false;
                                } catch (final StoreException.Busy busy) {
                                    return true;
                                }
                            });
            until(() -> runner.ordered() == 2);

            runner.takeNoMore();

            assertThat(waits)
                    .as("told at once that it was not sent")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isEqualTo(true);
            assertThat(
                            runner.submit(
                                    new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))))
                    .as("the running save writes its group")
                    .isInstanceOf(CommandOutcome.Done.class);
        }
        assertThatThrownBy(() -> runner.turns().admit(on("AB2")))
                .as("no new save is taken")
                .isInstanceOf(StoreException.Busy.class);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
    }

    /** Has the stop begin while the thread names its save, right before that save's begin. */
    private static void stopsAsItNames(
            final Fake store,
            final CommandRunner runner,
            final java.util.function.Predicate<Thread> whose) {
        store.onBoard =
                () -> {
                    if (whose.test(Thread.currentThread())) {
                        store.onBoard = () -> {};
                        runner.takeNoMore();
                    }
                };
    }

    @Test
    void aStopBetweenTheWorkersPickAndItsBeginLeavesTheGroupWaiting() throws Exception {
        // Harm: a save begun after the stop, with less than its whole time left, is cut.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        final Thread test = Thread.currentThread();
        stopsAsItNames(store, runner, thread -> thread != test);

        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(worker.isAlive()).as("the worker ended").isFalse();
        assertThat(store.calls).as("nothing judged or written").isEmpty();
        assertThat(state(outbox, "g1", "c1")).as("not begun").isEqualTo(State.QUEUED);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void aStopRightBeforeASubmittedSaveBeginsAnswersItAsNotSentAndKeepsNothingOfIt() {
        // Harm: its caller hears that it was not sent and sends it again, and the next start sends
        // the one kept as well.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        stopsAsItNames(store, runner, thread -> true);

        assertThatThrownBy(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))))
                .isInstanceOf(StoreException.Busy.class);

        assertThat(store.calls).as("nothing judged or written").isEmpty();
        assertThat(outbox.pending()).as("nothing the next start would send").isEmpty();
        assertThat(runner.ordered()).isZero();
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void aStopRightBeforeAHeldSaveIsSentAgainLeavesItHeld() {
        // Harm: the person hears that it was not sent, and the next start sends it unasked.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.hold("g1", new IllegalStateException("held for a person"));
        final CommandRunner runner = new CommandRunner(outbox, store);
        stopsAsItNames(store, runner, thread -> true);

        assertThatThrownBy(() -> runner.resend("g1")).isInstanceOf(StoreException.Busy.class);

        assertThat(store.calls).as("nothing judged or written").isEmpty();
        assertThat(state(outbox, "g1", "c1")).as("still held").isEqualTo(State.HELD);
        assertThat(runner.ordered()).isZero();
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void aStopBeforeAResumedGroupBeginsLeavesItAndThoseBehindItWaiting() {
        // Harm: a group resumed at open begun late in the stop is cut in its write, or lost.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final CommandRunner runner = new CommandRunner(again, store);
        stopsAsItNames(store, runner, thread -> true);

        final boolean ended = runner.resume(again.waiting());

        assertThat(ended).as("not every group run").isFalse();
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        assertThat(store.calls).as("nothing of the groups written").isEmpty();
        final CommandOutbox next = outbox();
        assertThat(state(next, "g1", "c1")).isEqualTo(State.QUEUED);
        assertThat(state(next, "g2", "c2")).isEqualTo(State.QUEUED);
    }

    @Test
    void aRunsSaveAndAPersonsSaveOfOneIssueEndInBothOrders() throws Exception {
        // Harm: the run's save waits behind the person's, which waits for the run's mark to end,
        // and both end as busy.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CommandGroup first = new CommandGroup("g1", List.of(move("c1", "AA1", "Building")));
        try (var turn = runner.turns().admit(on("AA1"))) {
            turn.await();
            assertThat(turn.start(on("AA1"))).as("the person's save has its turn").isTrue();
            // It finds the run's mark, gives the lock back and waits for the run's save to end.
            turn.pause();
            assertThat(
                            CompletableFuture.supplyAsync(() -> runner.submit(first))
                                    .get(10, TimeUnit.SECONDS))
                    .as("the run's save beside the waiting one")
                    .isInstanceOf(CommandOutcome.Done.class);
            turn.await();
            assertThat(turn.start(on("AA1"))).as("the person's save goes on").isTrue();
            assertThat(runner.submit(new CommandGroup("g2", List.of(move("c2", "AA1", "Review")))))
                    .isInstanceOf(CommandOutcome.Done.class);
            turn.pause();
        }

        final Inside inside = new Inside();
        store.onWrite = command -> inside.write(command, "c3");
        final CompletableFuture<CommandOutcome> run =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g3", List.of(move("c3", "AA1", "Building")))));
        assertThat(inside.reached.await(10, TimeUnit.SECONDS)).as("the run's is inside").isTrue();
        try (var turn = runner.turns().admit(on("AA1"))) {
            assertThat(turn.start(on("AA1"))).as("the person's save while the run's is").isFalse();
            inside.release.countDown();
            turn.await();
            assertThat(turn.start(on("AA1"))).as("once the run's save ended").isTrue();
            turn.pause();
        }
        assertThat(run.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(runner.ordered()).as("every save has left the order").isZero();
    }

    @Test
    void everyStepOfOneSaveIsWrittenBeforeALaterSaveOfItsIssueThoughThatOneWaits()
            throws Exception {
        // Harm: a later save lands between two stages of one move, or the move waits for a save
        // that waits for the move.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> later;
        try (var turn = runner.turns().admit(on("AA1"))) {
            turn.await();
            assertThat(turn.start(on("AA1"))).isTrue();
            runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
            later =
                    CompletableFuture.supplyAsync(
                            () ->
                                    runner.submit(
                                            new CommandGroup(
                                                    "g3", List.of(move("c3", "AA1", "Ready")))));
            until(() -> runner.waits("g3"));
            runner.submit(new CommandGroup("g2", List.of(move("c2", "AA1", "Review"))));
            turn.pause();
        }
        later.get(10, TimeUnit.SECONDS);

        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .containsExactly("write c1", "write c2", "write c3");
    }

    @Test
    void aNewSaveAfterARestartWaitsForTheOneLeftWaitingFromBefore() throws Exception {
        // Harm: a save made right after a restart written first, and the older one then over it.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final CommandRunner runner = new CommandRunner(again, store);
        final List<String> atOpen = again.waiting();
        runner.opened();

        runner.queue(new CommandGroup("g2", List.of(move("c2", "AA1", "Review"))).from("w2"));
        runner.queue(new CommandGroup("g3", List.of(move("c3", "AB2", "Building"))).from("w3"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> worker.getState() == Thread.State.TIMED_WAITING);
        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")))
                .as("none before the one from before")
                .isEmpty();
        runner.resume(atOpen);
        until(() -> writes(store, "c2") == 1 && writes(store, "c3") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.calls.stream().filter(call -> call.startsWith("write ")).toList())
                .startsWith("write c1")
                .containsExactlyInAnyOrder("write c1", "write c2", "write c3");
    }

    @Test
    void whoIsToldOfATryAfterARestartMayWaitForANewSave() throws Exception {
        // Harm: the end of a run's save needs the record a new save's caller holds, and that save
        // waits for the next one left: both stand until the caller is refused.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final CommandRunner runner = new CommandRunner(again, store);
        final List<String> atOpen = again.waiting();
        runner.opened();
        runner.given();
        final CountDownLatch written = new CountDownLatch(1);
        final List<String> told = Collections.synchronizedList(new ArrayList<>());
        runner.onTried(
                group -> {
                    try {
                        told.add(group + " " + written.await(3, TimeUnit.SECONDS));
                    } catch (final InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });
        final Thread caller =
                Thread.ofPlatform()
                        .start(
                                () -> {
                                    runner.submit(
                                            new CommandGroup(
                                                    "g3", List.of(move("c3", "AC3", "Building"))));
                                    written.countDown();
                                });
        until(
                () ->
                        caller.getState() == Thread.State.WAITING
                                || caller.getState() == Thread.State.TIMED_WAITING);

        runner.resume(atOpen);
        caller.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(told).containsExactly("g1 true", "g2 true");
    }

    @Test
    void aSaveHeldForAPersonHoldsNoLaterOneBackAfterARestart() throws Exception {
        // Harm: every later save of an issue waits until a person has looked at an older one.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.hold("g1", new StoreException.Unreachable("porelo-lib", "timed out"));
        first.close();
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.opened();

        runner.queue(new CommandGroup("g2", List.of(move("c2", "AA1", "Review"))).from("w2"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
    }

    /** One save of each kind that rests on what an earlier one of its item left. */
    static List<Command> laterSaves() {
        return List.of(
                move("c2", "AA1", "Review"),
                new Command.SetText(
                        "c2",
                        "AA1",
                        new org.fuin.porelo.planner.store.TextEdit(
                                org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                "New",
                                Map.of(),
                                Set.of()),
                        Basis.of(BEFORE),
                        Recheck.none()),
                new Command.SetStoryIssues(
                        "c2", "ST1", List.of("AA1"), Basis.of(BEFORE), Recheck.none()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("laterSaves")
    void aSaveBehindARefusedOneIsJudgedOnceThatOneEnded(final Command later) throws Exception {
        // Harm: a save judged on what an earlier one was to leave, which then was refused.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command.id().equals("c1")
                                ? new Written.Conflict(List.of("ITEM"))
                                : new Written.Done(null, null);
        final CommandRunner runner = new CommandRunner(outbox(), store);
        runner.queue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))).from("w1"));
        runner.queue(new CommandGroup("g2", List.of(later)).from("w2"));
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> writes(store, "c2") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.calls).containsSubsequence("judge g1", "write c1", "judge g2", "write c2");
    }

    private static void until(final java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertThat(condition.getAsBoolean()).as("came about in time").isTrue();
    }

    @Test
    void aWriteTheStoreDoesNotOfferIsRefusedAndNotHeldAsIfItMightStand() {
        // Harm: a caller told its save waits for a person although nothing was ever sent.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
                };

        final CommandOutcome outcome =
                new CommandRunner(outbox(), store)
                        .submit(new CommandGroup("g1", List.of(newIssue("c1", null))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isFalse());
    }

    @Test
    void theOutboxSaysBegunWhileTheStoreWrites() {
        // Harm: a crash during the call to GitHub leaving no trace that the command may stand.
        final Fake store = new Fake();
        final List<String> seen = new ArrayList<>();
        store.onWrite =
                command -> {
                    try {
                        seen.add(Files.readString(directory.resolve(CommandOutbox.FILE)));
                    } catch (final java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                    return new Written.Done(null, null);
                };
        final CommandRunner runner = new CommandRunner(outbox(), store);

        runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(seen).singleElement().asString().contains("\"state\":\"IN_FLIGHT\"");
    }

    @Test
    void aFailureAfterWritingIsHeldUnlessTheBoardShowsIt() {
        // Harm: a command that may stand in part sent again, or a written one held without need.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c1")) {
                        store.board = board(issue("AA1", "Building"), issue("AB2", "Ready"));
                    }
                    throw new IllegalStateException("GitHub answered 502");
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"))));

        assertThat(state(outbox, "g1", "c1")).as("the board shows it").isEqualTo(State.DONE);
        assertThat(state(outbox, "g1", "c2")).as("it may stand").isEqualTo(State.HELD);
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isTrue());
    }

    @Test
    void aSaveItsRechecksRuleRefusesEndsRefusedWithTheRulesReasonAndNothingHeld() {
        // Harm: a save a rule refused before anything was written held for the owner account as
        // one that may stand, and the person told the store failed instead of the rule's reason.
        final Moves.Refused rule =
                new Moves.Refused("EditNotAllowed", "The rule refuses it.", Map.of("item", "AA1"));
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    // The store runs the rule on what it reads afresh, before it writes.
                    command.recheck().rule().accept(Dependencies.of(store.board));
                    return new Written.Done(null, null);
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        new Command.SetText(
                                                "c1",
                                                "AA1",
                                                new TextEdit(
                                                        TextEdit.Kind.ISSUE,
                                                        "New title",
                                                        Map.of(),
                                                        Set.of()),
                                                Basis.of(BEFORE),
                                                new Recheck(
                                                        Set.of(),
                                                        Set.of("AA1"),
                                                        now -> {
                                                            throw rule;
                                                        })))));

        assertThat(outcome)
                .as("the save")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.cause()).as("the rule's refusal").isSameAs(rule);
                            assertThat(refused.mayHaveWritten())
                                    .as("refused before anything was written")
                                    .isFalse();
                        });
        assertThat(outbox.pending()).as("nothing held for the owner account").isEmpty();
        assertThat(state(outbox, "g1", "c1")).as("its end can be read").isEqualTo(State.REFUSED);
    }

    @Test
    void anErrorDuringTheWriteLeavesTheCommandBegunForTheNextOpen() {
        // Harm: a command the planner cannot tell about settled as refused, though it may stand.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    throw new StackOverflowError();
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(state(outbox, "g1", "c1")).isEqualTo(State.IN_FLIGHT);
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isTrue());
    }

    @Test
    void aConflictRefusesForTheOwnerWithItsPlacesAndHoldsWhatWaitsOnItsItem() {
        // Harm: a command on an item that conflicted written over the change the owner account
        // must decide.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command.id().equals("c2")
                                ? new Written.Conflict(List.of("STATE"))
                                : new Written.Done(null, null);
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        final Command first = move("c1", "AA1", "Building");
        final Command second = move("c2", "AB2", "Building");
        final Command third = move("c3", "AB2", "Review");

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(store.calls).as("nothing sent for the item").doesNotContain("write c3");
        assertThat(state(outbox, "g1", "c2")).isEqualTo(State.REFUSED);
        assertThat(outbox.saved("g1").orElseThrow().why().places()).containsExactly("STATE");
        assertThat(state(outbox, "g1", "c3")).isEqualTo(State.HELD);
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).isEqualTo(second);
                            assertThat(refused.done()).containsExactly(first);
                            assertThat(refused.unsent()).containsExactly(third);
                            assertThat(refused.cause()).isInstanceOf(StoreException.Changed.class);
                        });
        assertThatThrownBy(() -> CommandGroups.done(outcome, store))
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly.issues())
                                    .as("the issues that stand")
                                    .containsExactly("AA1=Building");
                            assertThat(partly.pushed()).containsExactly("porelo-lib");
                        });
    }

    @Test
    void aSaveOfFourMovesIsJudgedOnceAndWrittenInOneCall() {
        // Harm: a save of N moves costing the tracker N reads or N calls.
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        commands.stream()
                                .<CommandWritten>map(c -> new CommandWritten.Done(c.id(), null))
                                .toList();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building"),
                                        move("c4", "AD4", "Building"))));

        assertThat(store.calls)
                .as("one judgment, one write of all four, one read after")
                .containsExactly("judge g1", "write c1,c2,c3,c4", "readAfter");
        assertThat(outcome).as("the group stands whole").isInstanceOf(CommandOutcome.Done.class);
        assertThat(outbox.pending()).as("nothing left in the outbox").isEmpty();
    }

    @Test
    void aConflictOnOneOfThreeIndependentItemsLetsTheOtherTwoBeWritten() {
        // Harm: a change by another writer on one item keeping the person's other moves unsaved,
        // or a written move told unsaved so the person makes it again.
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        List.of(
                                new CommandWritten.Done("c1", null),
                                new CommandWritten.Conflict("c2", List.of("STATE")),
                                new CommandWritten.Done("c3", null));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        final Command first = move("c1", "AA1", "Building");
        final Command second = move("c2", "AB2", "Building");
        final Command third = move("c3", "AC3", "Building");

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(store.calls)
                .as("one write for all three")
                .containsExactly("judge g1", "write c1,c2,c3", "readAfter");
        assertThat(state(outbox, "g1", "c1")).as("the first stands").isEqualTo(State.DONE);
        assertThat(state(outbox, "g1", "c2"))
                .as("the conflict waits for the owner account")
                .isEqualTo(State.REFUSED);
        assertThat(outbox.saved("g1").orElseThrow().why().places())
                .as("its places")
                .containsExactly("STATE");
        assertThat(state(outbox, "g1", "c3")).as("the third stands").isEqualTo(State.DONE);
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).as("the conflict").isEqualTo(second);
                            assertThat(refused.done())
                                    .as("both others written")
                                    .containsExactly(first, third);
                            assertThat(refused.unsent()).as("nothing unsent").isEmpty();
                            assertThat(refused.mayHaveWritten())
                                    .as("a conflict wrote nothing")
                                    .isFalse();
                        });
    }

    @Test
    void theOutboxKeepsEachCommandsOwnOutcome() {
        // Harm: a command that may stand sent again unseen, a refused one held as if it stood, or
        // a written one held behind another's failure.
        final Fake store = new Fake();
        final StoreException.NotSavable refused =
                new StoreException.NotSavable("porelo-lib", "marker");
        final StoreException.Unreachable cut =
                new StoreException.Unreachable("porelo-lib", "timed out");
        store.onGroup =
                commands ->
                        List.of(
                                new CommandWritten.Failed("c1", refused),
                                new CommandWritten.Unchanged("c2"),
                                new CommandWritten.Unknown("c3", cut),
                                new CommandWritten.NotSent("c4"));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building"),
                                        move("c4", "AC3", "Review"))));

        assertThat(state(outbox, "g1", "c1")).as("refused before writing").isEqualTo(State.REFUSED);
        assertThat(state(outbox, "g1", "c2")).as("standing already").isEqualTo(State.DONE);
        assertThat(state(outbox, "g1", "c3"))
                .as("may stand, and the board does not show it")
                .isEqualTo(State.HELD);
        assertThat(state(outbox, "g1", "c4"))
                .as("not sent, held behind the others")
                .isEqualTo(State.HELD);
        assertThat(outbox.waiting()).as("nothing runs again unasked").isEmpty();
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        told -> {
                            assertThat(told.refused().id()).as("the first refused").isEqualTo("c1");
                            assertThat(told.done().stream().map(Command::id))
                                    .as("what stands")
                                    .containsExactly("c2");
                            assertThat(told.unsent().stream().map(Command::id))
                                    .as("what does not stand")
                                    .containsExactly("c3", "c4");
                        });
    }

    @Test
    void aGroupIsJudgedOnceBeforeAndReadOnceAfter() {
        // Harm: a move of N issues reading N times what one save reads today.
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox(), store);

        runner.submit(
                new CommandGroup(
                        "g1",
                        List.of(
                                move("c1", "AA1", "Building"),
                                move("c2", "AB2", "Building"),
                                move("c3", "AC3", "Building"))));

        assertThat(store.calls)
                .containsExactly("judge g1", "write c1", "write c2", "write c3", "readAfter");
    }

    @Test
    void aGroupRefusedAtItsJudgmentWritesNothingAndStaysNowhere() {
        // Harm: a save refused before any write kept for the owner account as if part stood, or
        // written although its read set moved.
        final Fake store = new Fake();
        store.judgeRefusal = new StoreException.Changed(List.of("AB2"));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(store.calls).containsExactly("judge g1");
        assertThat(outbox.pending()).isEmpty();
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isFalse());
    }

    @Test
    void aStoreThatStaysBusyKeepsTheRestOfTheSaveAndItIsSentAgainByItself() {
        // Harm: a save refused or held for a person because another held the project a while, or a
        // part written told as nothing.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c2")) {
                        throw new StoreException.Busy("porelo-lib");
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox outbox = outbox(clock);
        final CommandRunner runner = new CommandRunner(outbox, store);
        final Command first = move("c1", "AA1", "Building");
        final Command second = move("c2", "AB2", "Building");

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(first, second)));

        assertThat(writes(store, "c2")).isEqualTo(CommandRunner.BUSY_TRIES);
        assertThat(state(outbox, "g1", "c2")).as("keeps its place").isEqualTo(State.QUEUED);
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> {
                            assertThat(held.done()).containsExactly(first);
                            assertThat(held.unsent()).containsExactly(second);
                            assertThat(held.until()).as("when it is sent again").isNotNull();
                        });
        assertThatThrownBy(() -> CommandGroups.done(outcome, store))
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly.issues()).containsExactly("AA1=Building");
                            assertThat(partly.getMessage())
                                    .as("told that the rest is sent, so it is not made again")
                                    .contains("AB2 not saved yet", "sent again");
                        });

        store.onWrite = command -> new Written.Done(null, null);
        clock.pass(Duration.ofHours(1));
        runner.resumeDue();
        assertThat(outbox.pending()).as("written").isEmpty();
        assertThat(writes(store, "c1")).as("the part that stood, once").isEqualTo(1);
    }

    @Test
    void aFailedReadAfterStillTellsTheGroupDone() {
        // Harm: a group written whole told as failed, so the person makes it again.
        final Fake store = new Fake();
        store.readFails = true;
        final CommandRunner runner = new CommandRunner(outbox(), store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Done.class, done -> assertThat(done.board()).isNull());
    }

    @Test
    void aHeldGroupIsSentAgainOnlyWhenTheOwnerAccountSaysSo() {
        // Harm: a held save lost, or sent again with nobody asking.
        final Fake store = new Fake();
        store.onWrite = command -> new Written.Conflict(List.of("STATE"));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        // No caller waits for its answer, so its refusal is held for the person.
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        runner.resume(outbox.waiting());
        runner.resume(outbox.waiting());
        assertThat(store.calls.stream().filter(call -> call.equals("write c1")).count())
                .as("never resumed on its own")
                .isEqualTo(1);

        store.onWrite = command -> new Written.Done(null, null);
        final CommandOutcome outcome = runner.resend("g1");

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(outbox.pending()).isEmpty();
    }

    @Test
    void aResentGroupRunsOnOneThreadOnlyThoughResumeOrAnotherResendComesMeanwhile()
            throws Exception {
        // Harm: a group run by two threads at once, so a command such as a comment or a create is
        // written twice, or the trailing run holds a command the leading one has at the store.
        final Fake store = new Fake();
        store.onWrite = command -> new Written.Conflict(List.of("STATE"));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        runner.resume(outbox.waiting());
        store.onWrite = command -> new Written.Done(null, null);
        store.calls.clear();
        final CountDownLatch judging = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);
        store.onJudge =
                () -> {
                    if (first.getAndSet(false)) {
                        judging.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                };
        final CompletableFuture<CommandOutcome> resent =
                CompletableFuture.supplyAsync(() -> runner.resend("g1"));
        assertThat(judging.await(5, TimeUnit.SECONDS)).as("queued again, being judged").isTrue();

        runner.resume(outbox.waiting());
        assertThatThrownBy(() -> runner.resend("g1"))
                .as("a second resend leaves the running group alone")
                .isInstanceOf(IllegalStateException.class);
        release.countDown();

        assertThat(resent.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.calls)
                .as("judged and written once, by the resend alone")
                .containsExactly("judge g1", "write c1", "write c2", "readAfter");
        assertThat(outbox.pending()).as("done whole").isEmpty();
    }

    @Test
    void aResumedGroupWaitsForAnEarlierSaveOfItsIssueAndTheNextIsRun() throws Exception {
        // Harm: a group resumed at open written beside a save of the same issue, or the groups
        // after it left until that save ends.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final CommandRunner runner = new CommandRunner(again, store);
        final CountDownLatch standing = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        store.onWrite =
                command -> {
                    if (command.id().equals("c0")) {
                        standing.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return new Written.Done(null, null);
                };
        final CompletableFuture<CommandOutcome> earlier =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g0", List.of(move("c0", "AA1", "Review")))));
        assertThat(standing.await(5, TimeUnit.SECONDS)).as("a save at the store").isTrue();

        assertThat(runner.resume(again.waiting())).as("every group tried").isTrue();

        assertThat(writes(store, "c1")).as("written beside the save of its issue").isZero();
        assertThat(writes(store, "c2")).as("the group behind it").isEqualTo(1);
        release.countDown();
        assertThat(earlier.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        until(() -> writes(store, "c1") == 1);
        assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(again.pending()).isEmpty();
    }

    @Test
    void groupsLeftWaitingAtOpenAreRunByResume() {
        // Harm: a save queued before a restart never sent.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final CommandRunner runner = new CommandRunner(again, store);

        runner.resume(again.waiting());

        assertThat(store.calls).containsExactly("judge g1", "write c1", "readAfter");
        assertThat(again.pending()).isEmpty();
    }

    @Test
    void drainingWaitsForTheWriteAtTheStoreSoTheNextOpenFindsItDone() throws Exception {
        // Harm: the planner stopping while a write is at GitHub, so the next open finds the
        // command begun and queues it again, though it was written.
        final Fake store = new Fake();
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        store.onWrite =
                command -> {
                    inside.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new Written.Done(null, null);
                };
        final CommandRunner runner = new CommandRunner(outbox(), store);
        final CompletableFuture<CommandOutcome> save =
                CompletableFuture.supplyAsync(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))));
        assertThat(inside.await(5, TimeUnit.SECONDS)).as("the write is at the store").isTrue();

        final CompletableFuture<Boolean> drained =
                CompletableFuture.supplyAsync(() -> runner.drain(Duration.ofSeconds(10)));
        assertThatThrownBy(() -> drained.get(300, TimeUnit.MILLISECONDS))
                .as("drain waits for the write")
                .isInstanceOf(TimeoutException.class);
        assertThatThrownBy(
                        () ->
                                runner.submit(
                                        new CommandGroup(
                                                "g2", List.of(move("c2", "AB2", "Building")))))
                .as("nothing new is taken, and the caller is told to wait")
                .isInstanceOf(StoreException.Busy.class);
        release.countDown();

        assertThat(drained.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(save.get(10, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(outbox().pending()).as("done in the file, nothing to queue again").isEmpty();
    }

    private CommandOutbox brokenWhen(final AtomicBoolean broken) {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final PrivateFiles files = PrivateFiles.ofSystem();
        final DurableFile durable =
                new DurableFile(
                        files,
                        (written, target) -> {
                            if (broken.get()) {
                                throw new java.io.IOException("the disk is full");
                            }
                            Files.move(
                                    written,
                                    target,
                                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        });
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment, directory, "planning", "porelo-lib", "main", durable);
        outbox.open(ids -> BEFORE);
        return outbox;
    }

    @Test
    void aCommandTheOutboxCannotMarkBegunWaitsAndIsNeverSent() {
        // Harm: a write sent with no trace on disk, or a save lost because its mark failed.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox outbox = brokenWhen(broken);
        final Fake store = new Fake();
        store.onJudge = () -> broken.set(true);
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Held.class);
        assertThat(store.calls).doesNotContain("write c1");
        assertThat(state(outbox, "g1", "c1")).isEqualTo(State.QUEUED);
        assertThat(runner.ordered()).as("its place given up").isZero();
    }

    @Test
    void aWriteThatStandsIsNeverToldFailedWhenTheOutboxCannotMarkItDone() {
        // Harm: a save that stands told as failed, so the person makes it again.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox outbox = brokenWhen(broken);
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    broken.set(true);
                    return new Written.Done(null, null);
                };
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
    }

    @Test
    void aFailureThatMayHaveWrittenTheOutboxCannotKeepIsHeldAsMayHaveWritten() {
        // Harm: a save that may stand told as held with nothing written, so its run goes on as if
        // it was never sent.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox outbox = brokenWhen(broken);
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    broken.set(true);
                    throw new IllegalStateException("GitHub answered 502");
                };
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> {
                            assertThat(held.done()).as("nothing known written").isEmpty();
                            assertThat(held.mayHaveWritten()).as("but it may stand").isTrue();
                        });
    }

    @Test
    void aBusyGroupTheOutboxCannotHoldIsHeldAsMayStillBeSent() {
        // Harm: a group the file keeps waiting told as unwritten, so the next open sends it behind
        // a run that went on without it.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox outbox = brokenWhen(broken);
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    broken.set(true);
                    throw new StoreException.Busy("planning");
                };
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> assertThat(held.mayHaveWritten()).as("it may be sent").isTrue());
    }

    @Test
    void resumeRunsOnlyTheGroupsWaitingAtOpenNeverALiveOneQueuedSince() {
        // Harm: a live group its submitter handed back run a second time by the resume, or its
        // state flipped under the submitter.
        final CommandOutbox outbox = outbox();
        final Fake store = new Fake();
        final CommandRunner runner = new CommandRunner(outbox, store);
        final List<String> atOpen = outbox.waiting();
        outbox.enqueue(new CommandGroup("live", List.of(move("c9", "AA1", "Building"))));

        runner.resume(atOpen);

        assertThat(store.calls).as("the live group is not run").doesNotContain("write c9");
        assertThat(state(outbox, "live", "c9")).isEqualTo(State.QUEUED);
    }

    @Test
    void aRefusedSaveTheOutboxCannotDropIsToldItMayStillBeSent() {
        // Harm: a save told refused that the file keeps, so a restart sends it unseen.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox outbox = brokenWhen(broken);
        final Fake store = new Fake();
        store.onJudge = () -> broken.set(true);
        store.judgeRefusal = new StoreException.Changed(List.of("AA1"));
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .as("may still be sent")
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> {
                            assertThat(held.done()).as("nothing known written").isEmpty();
                            // A run's save answered so halts its run, as a save written in part.
                            assertThat(held.mayHaveWritten()).as("it may yet be sent").isTrue();
                        });
    }

    @Test
    void aRecoveredGroupRefusedAtItsJudgmentIsKeptForTheOwnerAccount() {
        // Harm: a save the window was told waits, dropped unseen at a restart's judgment.
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        final CommandOutbox again = outbox();
        final Fake store = new Fake();
        store.judgeRefusal = new StoreException.Changed(List.of("AA1"));
        final CommandRunner runner = new CommandRunner(again, store);

        runner.resume(again.waiting());

        assertThat(state(again, "g1", "c1")).isEqualTo(State.REFUSED);
        assertThat(store.calls).doesNotContain("write c1");
    }

    @Test
    void oneRecoveredGroupThatFailsNeverStopsTheOthers() {
        // Harm: one broken group leaving every save after it unsent until the next restart.
        final CommandOutbox first = outbox();
        for (final String n : List.of("1", "2", "3")) {
            first.enqueue(new CommandGroup("g" + n, List.of(move("c" + n, "AA" + n, "Building"))));
        }
        first.close();
        final CommandOutbox again = outbox();
        final Fake store = new Fake();
        // The owner account drops g2 between the list of waiting groups and its run.
        store.onJudge =
                () -> {
                    if (store.calls.size() == 1) {
                        again.unqueue("g2");
                    }
                };
        final CommandRunner runner = new CommandRunner(again, store);

        runner.resume(again.waiting());

        assertThat(store.calls).contains("judge g1", "judge g3");
    }

    @Test
    void aResumedCommandTheBoardShowsIsDoneThoughItsCallWasRefused() {
        // Harm: a command that stood before the restart held for the owner account as unknown.
        final CommandOutbox first = outbox();
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin("c1");
        first.close();
        final CommandOutbox again = outbox();
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    store.board = board(issue("AA1", "Building"), issue("AB2", "Ready"));
                    throw new StoreException.Changed(List.of("AA1"));
                };
        final CommandRunner runner = new CommandRunner(again, store);

        runner.resume(again.waiting());

        assertThat(again.pending()).as("done, nothing kept").isEmpty();
    }

    /** A story's run that keeps one refused event under the group its refusal names. */
    private static final class Kept implements RefusedEventResave {
        @Nullable String group;
        Function<String, Board> resave = group -> BEFORE;

        Kept(final String group) {
            this.group = group;
        }

        @Override
        public boolean resavable(final String group) {
            return group.equals(this.group);
        }

        @Override
        public Board resave(final String group) {
            return resave.apply(group);
        }
    }

    /**
     * Keeps a run's group of one move refused before writing, as a task's refused end leaves it.
     */
    private static void refusedEnd(final CommandOutbox outbox, final String group) {
        outbox.enqueue(
                new CommandGroup(group, List.of(move(group + "/0", "AA1", "Building")), true));
        outbox.begin(group + "/0");
        outbox.refused(group + "/0", new StoreException.NotSavable("AA1", "failed"), false, null);
    }

    private static List<String> ids(final CommandOutbox outbox) {
        return outbox.pending().stream().map(CommandOutbox.Group::id).toList();
    }

    @Test
    void aResaveRefusedAtItsJudgmentKeepsTheOneGroupItsRefusalNames() {
        // Harm: a task's end saved again and refused before writing stays under Needs you, but its
        // new group leaves the outbox at its judgment and the old one is dropped, so nothing is
        // left to send it again; or both stay, and one end is offered twice.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        refusedEnd(outbox, "g1");
        final Kept run = new Kept("g1");
        final StoreException.Changed changed = new StoreException.Changed(List.of("AA1"));
        run.resave =
                group -> {
                    store.judgeRefusal = changed;
                    final CommandOutcome outcome =
                            runner.submit(
                                    new CommandGroup(
                                            "g2", List.of(move("g2/0", "AA1", "Building")), true));
                    if (outcome instanceof CommandOutcome.Refused refused
                            && !refused.mayHaveWritten()) {
                        // The run keeps its event under the group the refusal names now.
                        run.group = "g2";
                        throw (RuntimeException) refused.cause();
                    }
                    throw new AssertionError("refused at its judgment: " + outcome);
                };

        final OutboxResave again = new OutboxResave(run, new OutboxHeldSaves(outbox, runner));
        assertThatThrownBy(() -> again.resave("g1")).isSameAs(changed);

        assertThat(run.group).as("the kept refusal names the new group").isEqualTo("g2");
        assertThat(ids(outbox)).as("exactly the group the refusal names").containsExactly("g2");
        assertThat(outbox.refusedUnwritten("g2")).as("kept refused before writing").isTrue();
    }

    @Test
    void aRunsGroupRefusedAtItsJudgmentStaysRefusedForTheOwnerAccount() {
        // Harm: a task's end refused at its judgment kept under Needs you by its run while its
        // group leaves the outbox, so the owner account is never shown a save to send again.
        final Fake store = new Fake();
        store.judgeRefusal = new StoreException.Changed(List.of("AA1"));
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("g1/0", "AA1", "Building"),
                                        move("g1/1", "AB2", "Building")),
                                true));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isFalse());
        assertThat(store.calls).as("nothing written").containsExactly("judge g1");
        assertThat(ids(outbox)).as("kept for the owner account").containsExactly("g1");
        assertThat(outbox.refusedUnwritten("g1")).as("kept refused before writing").isTrue();
    }

    @Test
    void aResaveWhoseNewGroupTheOutboxDoesNotKeepLeavesTheOldGroup() {
        // Harm: the old group of a kept end dropped although no other group stands in the outbox,
        // so the owner account has nothing left to send the end again.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        refusedEnd(outbox, "g1");
        final Kept run = new Kept("g1");
        final StoreException.Changed changed = new StoreException.Changed(List.of("AA1"));
        run.resave =
                group -> {
                    run.group = "g2";
                    throw changed;
                };

        final OutboxResave again = new OutboxResave(run, new OutboxHeldSaves(outbox, runner));
        assertThatThrownBy(() -> again.resave("g1")).isSameAs(changed);

        assertThat(ids(outbox)).as("the old group stays").containsExactly("g1");
    }

    @Test
    void aRunsGroupHeldOnABusyStoreBeforeWritingLeavesTheOutboxOnceItsEndIsSavedAgain() {
        // Harm: a task's end held on a busy store, which the run keeps refused before writing,
        // stays in the outbox after the owner account saved it again, shown as a halted run's save
        // that nothing ever clears; or a group of which a part stands is dropped unseen.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (!command.id().equals("g3/0")) {
                        throw new StoreException.Busy("porelo-lib");
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        assertThat(
                        runner.submit(
                                new CommandGroup(
                                        "g1", List.of(move("g1/0", "AA1", "Building")), true)))
                .isInstanceOf(CommandOutcome.Held.class);
        assertThat(
                        runner.submit(
                                new CommandGroup(
                                        "g3",
                                        List.of(
                                                move("g3/0", "AB2", "Building"),
                                                move("g3/1", "AC3", "Building")),
                                        true)))
                .isInstanceOf(CommandOutcome.Held.class);

        assertThat(outbox.refusedUnwritten("g1")).as("held unbegun: nothing written").isTrue();
        assertThat(outbox.refusedUnwritten("g3")).as("held after a command written").isFalse();

        final Kept run = new Kept("g1");
        run.resave =
                group -> {
                    run.group = null;
                    return BEFORE;
                };
        assertThat(new OutboxResave(run, new OutboxHeldSaves(outbox, runner)).resave("g1"))
                .isSameAs(BEFORE);
        assertThat(ids(outbox)).as("the saved end's group left the outbox").containsExactly("g3");
    }

    private static Board withStory(final String version) {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Ready", "Building", "Review", "Done"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "A story",
                                "Ready",
                                "Low",
                                null,
                                List.of(),
                                "",
                                null,
                                true,
                                null,
                                List.of(),
                                org.fuin.porelo.planner.store.Version.of(version))),
                List.of());
    }

    private static final Basis STORY_V0 =
            new Basis(Map.of("ST1", org.fuin.porelo.planner.store.Version.of("v0")));

    private static Command.SetStoryIssues list(final String id) {
        return new Command.SetStoryIssues(id, "ST1", List.of("AA1"), STORY_V0, Recheck.none());
    }

    private static Command.Write raise(final String id) {
        return new Command.Write(
                id,
                "ST1",
                new Writes(Map.of(), Map.of(), Map.of(), Map.of("ST1", "High")),
                STORY_V0,
                Recheck.none());
    }

    @Test
    void aLaterCommandIsJudgedOnTheVersionTheEarlierWriteOfThisRunAnsweredNotOnTheBoardsNow() {
        // Harm: the raise taking the version that stands after the list, so another writer's
        // change in between is written over.
        final Fake store = new Fake();
        store.board = withStory("v-other");
        final List<Command> written = new ArrayList<>();
        store.onWrite =
                command -> {
                    written.add(command);
                    return new Written.Done(withStory("v1"), null);
                };

        final CommandOutcome outcome =
                new CommandRunner(outbox(), store)
                        .submit(new CommandGroup("g1", List.of(list("c1"), raise("c2"))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(written.get(1).basis().of("ST1"))
                .as("the version the list's write answered")
                .isEqualTo(org.fuin.porelo.planner.store.Version.of("v1"));
    }

    @Test
    void aWriteThatAnsweredNoBoardLeavesTheNextCommandOnItsOwnBasis() {
        // Harm: a version read from the store after a write that answered none.
        final Fake store = new Fake();
        store.board = withStory("v-now");
        final List<Command> written = new ArrayList<>();
        store.onWrite =
                command -> {
                    written.add(command);
                    return new Written.Done(null, null);
                };

        new CommandRunner(outbox(), store)
                .submit(new CommandGroup("g1", List.of(list("c1"), raise("c2"))));

        assertThat(written.get(1).basis()).isEqualTo(STORY_V0);
    }

    @Test
    void aGroupResumedAfterARestartJudgesItsLaterCommandOnItsOwnBasis() {
        // Harm: a raise resumed hours later taking whatever version stands then, over a priority
        // set meanwhile.
        final Fake store = new Fake();
        store.board = withStory("v-hours-later");
        final List<Command> written = new ArrayList<>();
        store.onWrite =
                command -> {
                    written.add(command);
                    return new Written.Done(withStory("v1"), null);
                };
        final CommandOutbox outbox = outbox();
        outbox.enqueue(new CommandGroup("g1", List.of(list("c1"), raise("c2"))));
        outbox.begin("c1");
        outbox.done("c1");

        new CommandRunner(outbox, store).resume(outbox.waiting());

        assertThat(written).extracting(Command::id).containsExactly("c2");
        assertThat(written.getFirst().basis())
                .as("no version was answered in this run, so the command keeps its own")
                .isEqualTo(STORY_V0);
    }

    @Test
    void aRaiseAfterACreateIsJudgedOnTheVersionTheCreateLeftOfTheStoryItGoesUnder() {
        // Harm: the outbox naming a create by its repository, so the raise of the story the new
        // issue joined is never put on the version the create left.
        final Fake store = new Fake();
        final List<Command> written = new ArrayList<>();
        store.onWrite =
                command -> {
                    written.add(command);
                    return new Written.Done(withStory("v1"), null);
                };
        final org.fuin.porelo.planner.store.NewIssue made =
                new org.fuin.porelo.planner.store.NewIssue(
                        "porelo-lib",
                        "New",
                        "It works.",
                        "S",
                        Worker.MANUAL,
                        null,
                        "High",
                        "ST1",
                        "Ready",
                        List.of());

        new CommandRunner(outbox(), store)
                .submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        new Command.CreateIssue(
                                                "c1", made, STORY_V0, Recheck.none()),
                                        raise("c2"))));

        assertThat(written.get(1).basis().of("ST1"))
                .isEqualTo(org.fuin.porelo.planner.store.Version.of("v1"));
    }

    @Test
    void aNewIssueUnderAStoryRefusedAsChangedNamesTheStoryNotItsRepository() {
        // Harm: the window is told the repository is a gone item, and nothing shows the story
        // whose version the save was judged by.
        final Fake store = new Fake();
        store.onWrite = command -> new Written.Conflict(List.of("ITEM"));
        final org.fuin.porelo.planner.store.NewIssue made =
                new org.fuin.porelo.planner.store.NewIssue(
                        "porelo-lib",
                        "New",
                        "It works.",
                        "S",
                        Worker.MANUAL,
                        null,
                        "High",
                        "ST1",
                        "Ready",
                        List.of());

        final CommandOutcome outcome =
                new CommandRunner(outbox(), store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                new Command.CreateIssue(
                                                        "c1", made, STORY_V0, Recheck.none()))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused ->
                                assertThat(refused.cause())
                                        .isInstanceOfSatisfying(
                                                StoreException.Changed.class,
                                                changed ->
                                                        assertThat(changed.ids())
                                                                .containsExactly("ST1")));
    }

    @Test
    void aGroupsMovesAreBegunTogetherWrittenInOneCallAndEndedTogether() {
        // Harm: a large batch of moves written one issue at a time, each with its own check read
        // at GitHub, so the caller's wait runs out before the planner answers.
        final Fake store = new Fake();
        final CommandOutbox outbox = outbox();
        final List<State> begun = new ArrayList<>();
        store.whileTogether =
                () -> List.of("c1", "c2", "c3").forEach(id -> begun.add(state(outbox, "g1", id)));
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building"))));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.together).as("one call for the three").containsExactly("c1,c2,c3");
        assertThat(store.calls).as("judged once, read once after").containsOnlyOnce("readAfter");
        assertThat(begun)
                .as("every command begun on disk before the call")
                .containsOnly(State.IN_FLIGHT);
        assertThat(outbox.pending()).as("all ended done").isEmpty();
    }

    @Test
    void aCallThatCarriedSeveralAndFailedEndsEachAsTheBoardShowsIt() {
        // Harm: a command the failed call may have written sent again unseen, or one the board
        // shows written held for the owner account.
        final Fake store = new Fake();
        store.onTogether =
                commands -> {
                    store.board =
                            board(
                                    issue("AA1", "Building"),
                                    issue("AB2", "Building"),
                                    issue("AC3", "Ready"));
                    return new WrittenTogether(
                            List.of(),
                            new IllegalStateException("GitHub answered 502"),
                            commands.size());
                };
        final CommandOutbox outbox = outbox();
        final CommandRunner runner = new CommandRunner(outbox, store);
        final Command first = move("c1", "AA1", "Building");
        final Command second = move("c2", "AB2", "Building");
        final Command third = move("c3", "AC3", "Building");

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(first, second, third)));

        assertThat(state(outbox, "g1", "c1")).as("the board shows it").isEqualTo(State.DONE);
        assertThat(state(outbox, "g1", "c2")).as("the board shows it").isEqualTo(State.DONE);
        assertThat(state(outbox, "g1", "c3")).as("it may stand").isEqualTo(State.HELD);
        assertThat(store.calls).as("nothing sent again").doesNotContain("write c3");
        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.refused()).isEqualTo(third);
                            assertThat(refused.mayHaveWritten()).isTrue();
                            assertThat(refused.done()).containsExactly(first, second);
                        });
    }

    @Test
    void aGroupBegunTogetherAndNeverEndedIsSettledAtTheNextOpenAndTheRestRunOnce() {
        // Harm: after a crash during a call that carried several commands, one that stands is
        // written again, or one never written is lost.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c2")) {
                        // The planner dies here: c1 stands at the store, its answer lost.
                        store.board =
                                board(
                                        issue("AA1", "Building"),
                                        issue("AB2", "Ready"),
                                        issue("AC3", "Ready"));
                        throw new StackOverflowError();
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox first = outbox();
        final CommandRunner dying = new CommandRunner(first, store);

        final CommandOutcome outcome =
                dying.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> assertThat(refused.mayHaveWritten()).isTrue());
        assertThat(List.of("c1", "c2", "c3"))
                .as("every command of the call left begun on disk")
                .allSatisfy(id -> assertThat(state(first, "g1", id)).isEqualTo(State.IN_FLIGHT));
        first.close();

        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox again =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        final Map<String, State> settled = again.open(ids -> store.board);
        assertThat(settled)
                .as("each begun command settled against the board on its own")
                .containsEntry("c1", State.DONE)
                .containsEntry("c2", State.QUEUED)
                .containsEntry("c3", State.QUEUED);
        store.calls.clear();
        store.onWrite = command -> new Written.Done(null, null);
        final CommandRunner restarted = new CommandRunner(again, store);

        assertThat(restarted.resume(again.waiting())).isTrue();

        assertThat(store.calls)
                .as("only those not standing written, once each")
                .contains("write c2", "write c3")
                .doesNotContain("write c1");
        assertThat(again.pending()).as("all done").isEmpty();
    }

    @Test
    void aStopWhileAWriteIsOutLeavesItUnknownAndSettledAtTheNextOpen() {
        // Harm: a command whose request was out at a stop told done or dropped unseen, or settled
        // at the next open against a board copy taken before the write, which never shows it.
        final Fake store = new Fake();
        final Board copy = store.board;
        final Board tracker =
                board(issue("AA1", "Building"), issue("AB2", "Ready"), issue("AC3", "Ready"));
        store.onGroup =
                commands -> {
                    // The request is out and c1 lands at the tracker; the planner stops before
                    // any answer comes back.
                    throw new StackOverflowError();
                };
        final CommandOutbox first = outbox();

        final CommandOutcome outcome =
                new CommandRunner(first, store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                move("c2", "AB2", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused ->
                                assertThat(refused.mayHaveWritten())
                                        .as("its effect is not known")
                                        .isTrue());
        assertThat(List.of("c1", "c2"))
                .as("each command left begun on disk, neither done nor dropped")
                .allSatisfy(
                        id ->
                                assertThat(state(first, "g1", id))
                                        .as("its state on disk")
                                        .isEqualTo(State.IN_FLIGHT));
        first.close();

        final List<Set<String>> asked = new ArrayList<>();
        final Map<String, State> settled =
                new CommandOutbox(
                                Map.of("XDG_STATE_HOME", directory.toString()),
                                directory,
                                "planning",
                                "porelo-lib",
                                "main",
                                PrivateFiles.ofSystem())
                        .open(
                                ids -> {
                                    asked.add(ids);
                                    // Read by name, the items stand as the tracker holds them;
                                    // the copy knows nothing of the write.
                                    return ids.containsAll(Set.of("AA1", "AB2")) ? tracker : copy;
                                });

        assertThat(asked)
                .as("one read at open, of the items the begun commands name")
                .singleElement()
                .satisfies(ids -> assertThat(ids).as("the items named").contains("AA1", "AB2"));
        assertThat(settled)
                .as("each settled from the read by name")
                .containsEntry("c1", State.DONE)
                .containsEntry("c2", State.QUEUED);
    }

    @Test
    void aTasksGroupCutOffByACrashNamesTheTaskOnEveryCommandThatStandsOnceResumed() {
        // Harm: a task's write that stands when the planner dies is never named in the tracker.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c2")) {
                        // The planner dies here: c1 stands at the store, its answer lost.
                        store.board =
                                board(
                                        issue("AA1", "Building"),
                                        issue("AB2", "Ready"),
                                        issue("AC3", "Ready"));
                        throw new StackOverflowError();
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox first = outbox();
        new CommandRunner(first, store)
                .submit(
                        new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                move("c2", "AB2", "Building"),
                                                move("c3", "AC3", "Building")))
                                .by("task:walk357:coord"));
        first.close();
        assertThat(store.named).as("nothing stands as written before the crash").isEmpty();

        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox again =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        again.open(ids -> store.board);
        store.onWrite = command -> new Written.Done(null, null);

        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(CommandRunner.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        final ch.qos.logback.classic.Level level = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        lines.start();
        logger.addAppender(lines);
        try {
            assertThat(new CommandRunner(again, store).resume(again.waiting())).isTrue();
        } finally {
            logger.detachAppender(lines);
            logger.setLevel(level);
        }

        assertThat(lines.list)
                .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .as("the resumed save's line names the task")
                .anyMatch(line -> line.contains("g1") && line.contains("task:walk357:coord"));
        assertThat(store.named)
                .as("each command named once: the one found standing and those resumed")
                .containsExactlyInAnyOrder(
                        "task:walk357:coord:c1", "task:walk357:coord:c2", "task:walk357:coord:c3");
    }

    @Test
    void aTasksCommandIsNamedAsSoonAsItStandsBeforeALaterOneFails() {
        // Harm: a write that stands left unnamed because a later command of its group failed.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    if (command.id().equals("c2")) {
                        throw new StoreException.Unreachable("porelo-lib", "timed out");
                    }
                    return new Written.Done(null, null);
                };
        final CommandOutbox outbox = outbox();

        new CommandRunner(outbox, store)
                .submit(
                        new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                move("c2", "AA1", "Review")))
                                .by("task:walk357:coord"));

        assertThat(store.named).containsExactly("task:walk357:coord:c1");
    }

    /** The outbox as the next start opens it, after the one before was closed. */
    private CommandOutbox reopened(final Fake store) {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox again =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        again.open(ids -> store.board);
        return again;
    }

    /** Opens the outbox again, resumes its runner, and closes it as a stop would. */
    private void restarted(final Fake store) {
        final CommandOutbox again = reopened(store);
        assertThat(new CommandRunner(again, store).resume(again.waiting())).isTrue();
        again.close();
    }

    @Test
    void aWindowsSaveEndsWithTheStatesItMovedItsItemFromAndTo() {
        // Harm: a window's move nobody can read later, or one a later start ends again.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();

        new CommandRunner(first, store)
                .submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        restarted(store);

        assertThat(reopened(store).since(0).saves())
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.id()).isEqualTo("g1");
                            assertThat(save.caller()).as("the person's").isEmpty();
                            assertThat(save.before()).isEqualTo(Map.of("AA1", "Ready"));
                            assertThat(save.after()).isEqualTo(Map.of("AA1", "Building"));
                        });
    }

    @Test
    void aWindowsSaveWhosePlannerDiedInItsWriteEndsOnceAfterTheRestartWithWhereItCameFrom() {
        // Harm: a stop between a window's write and its end loses the move, or ends it at every
        // later start anew.
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    store.board = board(issue("AA1", "Building"), issue("AB2", "Ready"));
                    throw new StackOverflowError();
                };
        final CommandOutbox first = outbox();
        new CommandRunner(first, store)
                .submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        assertThat(first.since(0).saves()).as("not ended before the stop").isEmpty();
        first.close();

        restarted(store);
        restarted(store);

        assertThat(reopened(store).since(0).saves())
                .as("ended once")
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.before())
                                        .as("from the state before its write")
                                        .isEqualTo(Map.of("AA1", "Ready")));
    }

    @Test
    void aRunsSaveEndsWithNoMoveAsItsRunTellsItsMoves() {
        // Harm: a run's save told twice in the plan's log, once by its run and once as a save.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();

        new CommandRunner(first, store)
                .submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true));

        assertThat(first.since(0).saves())
                .as("kept for its run alone")
                .allSatisfy(save -> assertThat(save.after()).as("its moves").isEmpty());
    }

    @Test
    void aBoardThatCannotBeReadBeforeAWriteNeverKeepsTheSaveBack() {
        // Harm: a save refused, or left unended, because where its item came from was not read.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        store.onBoard =
                () -> {
                    throw new StoreException.Unreachable("porelo-lib", "timed out");
                };

        new CommandRunner(first, store)
                .submitUnread(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(store.calls).as("written").contains("write c1");
        assertThat(first.since(0).saves())
                .singleElement()
                .satisfies(save -> assertThat(save.after()).as("no move is told").isEmpty());
    }

    @Test
    void aTasksSaveCutOffBeforeItsNameIsNamedOnceAndEndsOnce() {
        // Harm: a stop between a task's write and its name repeats the one or the other.
        final Fake store = new Fake();
        store.recordDies = new StackOverflowError();
        final CommandOutbox first = outbox();

        assertThatThrownBy(
                        () ->
                                new CommandRunner(first, store)
                                        .submit(
                                                new CommandGroup(
                                                                "g1",
                                                                List.of(
                                                                        move(
                                                                                "c1",
                                                                                "AA1",
                                                                                "Building")))
                                                        .by("task:walk357:coord")))
                .isInstanceOf(StackOverflowError.class);
        first.close();
        restarted(store);
        restarted(store);

        assertThat(store.named).as("named once").containsExactly("task:walk357:coord:c1");
        assertThat(reopened(store).since(0).saves())
                .as("ended once, as the task's")
                .singleElement()
                .satisfies(save -> assertThat(save.caller()).isEqualTo("task:walk357:coord"));
    }

    @Test
    void aTasksWriteDoneButNotYetNamedAtAStopIsNamedOnceAfterTheRestart() {
        // Harm: a task's move that stands in the tracker reads as the person's own, because the
        // planner stopped after the write and before its record comment.
        final Fake store = new Fake();
        store.recordDies = new StackOverflowError();
        final CommandOutbox first = outbox();

        assertThatThrownBy(
                        () ->
                                new CommandRunner(first, store)
                                        .submit(
                                                new CommandGroup(
                                                                "g1",
                                                                List.of(
                                                                        move(
                                                                                "c1",
                                                                                "AA1",
                                                                                "Building")))
                                                        .by("task:walk357:coord")))
                .as("the planner dies between the write and its record")
                .isInstanceOf(StackOverflowError.class);
        first.close();
        assertThat(store.named).as("no record before the stop").isEmpty();

        restarted(store);
        assertThat(store.named)
                .as("named after the restart")
                .containsExactly("task:walk357:coord:c1");

        restarted(store);
        assertThat(store.named)
                .as("never named twice by a later restart")
                .containsExactly("task:walk357:coord:c1");
    }

    @Test
    void aTasksCommandsDoneButNotYetNamedAtAStopAreNamedOnceAfterTheRestart() {
        // Harm: the moves of a task's group stand unnamed because the planner stopped after the
        // group's write and before its records.
        final Fake store = new Fake();
        store.recordDies = new StackOverflowError();
        final CommandOutbox first = outbox();

        assertThatThrownBy(
                        () ->
                                new CommandRunner(first, store)
                                        .submit(
                                                new CommandGroup(
                                                                "g1",
                                                                List.of(
                                                                        move(
                                                                                "c1",
                                                                                "AA1",
                                                                                "Building"),
                                                                        move(
                                                                                "c2", "AA1",
                                                                                "Review")))
                                                        .by("task:walk357:coord")))
                .isInstanceOf(StackOverflowError.class);
        first.close();
        assertThat(store.calls)
                .as("both written by the group's one write before the stop")
                .contains("write c1", "write c2");

        restarted(store);
        assertThat(store.named)
                .as("both stopped records written")
                .containsExactly("task:walk357:coord:c1", "task:walk357:coord:c2");

        restarted(store);
        assertThat(store.named).as("never named twice").hasSize(2);
    }

    @Test
    void aTasksWriteNamedBeforeAStopIsNeverNamedAgainAfterTheRestart() {
        // Harm: a task's change named twice in the tracker, read as two changes.
        final Fake store = new Fake();
        final CommandOutbox first = outbox();
        new CommandRunner(first, store)
                .submit(
                        new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                                .by("task:walk357:coord"));
        first.close();

        restarted(store);

        assertThat(store.named).containsExactly("task:walk357:coord:c1");
        assertThat(reopened(store).pending()).as("nothing left in the outbox").isEmpty();
    }

    @Test
    void aTasksWriteTheOutboxCannotMarkDoneIsNamedByTheNextStartAloneAndOnce() {
        // Harm: a task's change named at once and again by the next start, which finds it begun
        // and settles it as done, so the tracker reads it as two changes.
        final AtomicBoolean broken = new AtomicBoolean();
        final CommandOutbox first = brokenWhen(broken);
        final Fake store = new Fake();
        store.onWrite =
                command -> {
                    broken.set(true);
                    store.board =
                            board(
                                    issue("AA1", "Building"),
                                    issue("AB2", "Ready"),
                                    issue("AC3", "Ready"));
                    return new Written.Done(null, null);
                };

        final CommandOutcome outcome =
                new CommandRunner(first, store)
                        .submit(
                                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                                        .by("task:walk357:coord"));
        first.close();

        assertThat(outcome).as("the write stands").isInstanceOf(CommandOutcome.Done.class);
        assertThat(store.named).as("not named while its done is not kept").isEmpty();

        restarted(store);
        assertThat(store.named)
                .as("named by the next start")
                .containsExactly("task:walk357:coord:c1");

        restarted(store);
        assertThat(store.named).as("never named twice").containsExactly("task:walk357:coord:c1");
    }

    @Test
    void aCommandStandingBehindOneNotWrittenWaitsBehindItAfterACrash() {
        // Harm: a file the next open refuses because a command stands done behind one that was
        // never written, or a command that stands written again blind.
        final Fake store = new Fake();
        store.onTogether =
                commands -> {
                    // The planner dies after GitHub took the second command's field, before the
                    // first command's close.
                    store.board =
                            board(
                                    issue("AA1", "Ready"),
                                    issue("AB2", "Building"),
                                    issue("AC3", "Ready"));
                    throw new StackOverflowError();
                };
        final CommandOutbox first = outbox();
        final CommandOutcome outcome =
                new CommandRunner(first, store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                move("c1", "AA1", "Building"),
                                                move("c2", "AB2", "Building"))));
        assertThat(outcome).isInstanceOf(CommandOutcome.Refused.class);
        first.close();
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox again =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());

        final Map<String, State> settled = again.open(ids -> store.board);

        assertThat(settled).containsEntry("c1", State.QUEUED).containsEntry("c2", State.QUEUED);
        assertThat(again.resumed("c2")).as("it may stand").isTrue();
        again.close();
        final CommandOutbox third =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        PrivateFiles.ofSystem());
        assertThat(third.open(ids -> store.board)).as("the file reads again").isEmpty();
    }

    /** AA1 builds and blocks AB2, which waits in Ready. */
    private static Board blocking() {
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Ready", "Building", "Review", "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Building", "Review"))
                        .marked(List.of("Building"), "Review"),
                List.of(),
                List.of(
                        issue("AA1", "Building"),
                        new Issue(
                                "AB2",
                                "porelo-lib",
                                "Title",
                                "Ready",
                                null,
                                List.of("AA1"),
                                null,
                                null,
                                "")));
    }

    @Test
    void aMoveOfAnIssueAndOfTheOneItBlocksSendsTheFreedLinkOnTheVersionTheMoveWasJudgedOn() {
        // Harm: a link freed by a move of several issues sent on a version of the blocked issue
        // that no write answered, or rebased on a guess, so the store cannot tell a change of its
        // blockers by another person from the group's own move and either refuses the whole move
        // or writes over the change.
        final Board judged = blocking();
        final Writes writes = new Writes(Map.of("AA1", "Review", "AB2", "Building"), Map.of());
        final Fake store = new Fake();
        final List<Command> sent = new ArrayList<>();
        store.onWrite =
                command -> {
                    sent.add(command);
                    return new Written.Done(null, null);
                };

        final CommandOutcome outcome =
                new CommandRunner(outbox(), store)
                        .submit(CommandGroups.of(writes, Basis.of(judged), Recheck.none(), judged));

        assertThat(outcome).as("written whole").isInstanceOf(CommandOutcome.Done.class);
        assertThat(sent.getLast())
                .as("the link, after the moves, on the version judged")
                .isInstanceOfSatisfying(
                        Command.SetBlockers.class,
                        set -> {
                            assertThat(set.issue()).isEqualTo("AB2");
                            assertThat(set.blockedBy()).isEmpty();
                            assertThat(set.basis().of("AB2"))
                                    .isEqualTo(judged.issue("AB2").orElseThrow().version());
                        });
    }

    private static Issue versioned(final String id, final String version) {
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
                org.fuin.porelo.planner.store.Version.of(version),
                List.of());
    }

    /** A board with one story and two issues at the versions given. */
    private static Board twoIssues(final Map<String, String> versions) {
        return new Board(
                new Revision("r-" + versions.hashCode()),
                new Workflow(List.of("Ready", "Building", "Review", "Done"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "A story",
                                "Ready",
                                "Low",
                                null,
                                List.of(),
                                "",
                                null,
                                true,
                                null,
                                List.of(),
                                org.fuin.porelo.planner.store.Version.of(versions.get("ST1")))),
                List.of(
                        versioned("AA1", versions.get("AA1")),
                        versioned("AB2", versions.get("AB2"))));
    }

    @Test
    void aListAfterFieldsWritesOfTwoIssuesIsRefusedForTheOneAnotherWriterChangedMeanwhile() {
        // Harm: a story list put on the version the store read after the group's fields write of
        // an issue it gains, which already carries another writer's change of that issue, so the
        // change is written over without a word.
        final Map<String, String> live =
                new java.util.concurrent.ConcurrentHashMap<>(
                        Map.of("ST1", "s0", "AA1", "a0", "AB2", "b0"));
        final Fake store = new Fake();
        store.board = twoIssues(live);
        final List<Command> sent = new ArrayList<>();
        store.onWrite =
                command -> {
                    sent.add(command);
                    final List<String> changed =
                            command.basis().items().entrySet().stream()
                                    .filter(
                                            item ->
                                                    !item.getValue()
                                                            .equals(
                                                                    org.fuin.porelo.planner.store
                                                                            .Version.of(
                                                                            live.get(
                                                                                    item
                                                                                            .getKey()))))
                                    .map(Map.Entry::getKey)
                                    .sorted()
                                    .toList();
                    if (!changed.isEmpty()) {
                        throw new StoreException.Changed(changed);
                    }
                    switch (command) {
                        case Command.SetFields set when set.issue().equals("AA1") ->
                                live.put("AA1", "a1");
                        // Another writer changes the issue between the write and the read after.
                        case Command.SetFields set -> live.put(set.issue(), "b1+other");
                        default -> live.put("ST1", "s1");
                    }
                    return new Written.Done(twoIssues(live), null);
                };
        store.shows =
                (id, version) ->
                        !version.equals(org.fuin.porelo.planner.store.Version.of("b1+other"));
        final Fields size = new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null);
        final Basis judged = Basis.of(twoIssues(live));

        final CommandOutcome outcome =
                new CommandRunner(outbox(), store)
                        .submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                new Command.SetFields(
                                                        "c1", "AA1", size, judged, Recheck.none()),
                                                new Command.SetFields(
                                                        "c2", "AB2", size, judged, Recheck.none()),
                                                new Command.SetStoryIssues(
                                                        "c3",
                                                        "ST1",
                                                        List.of("AA1", "AB2"),
                                                        judged,
                                                        Recheck.none()))));

        assertThat(outcome)
                .as("the list is refused")
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused -> {
                            assertThat(refused.cause())
                                    .as("as changed, for the issue the other writer changed")
                                    .isInstanceOfSatisfying(
                                            StoreException.Changed.class,
                                            changed ->
                                                    assertThat(changed.ids())
                                                            .containsExactly("AB2"));
                            assertThat(refused.done())
                                    .as("both fields writes stand")
                                    .extracting(Command::id)
                                    .containsExactly("c1", "c2");
                        });
        assertThat(sent.getLast().basis().of("AA1"))
                .as("the list put on the version the confirmed fields write left")
                .isEqualTo(org.fuin.porelo.planner.store.Version.of("a1"));
        assertThat(live)
                .as("the other writer's change stands and no list was written")
                .containsEntry("AB2", "b1+other")
                .containsEntry("ST1", "s0");
    }

    /** An outbox whose waits and tries are timed by the clock given. */
    private CommandOutbox outbox(final java.time.Clock clock) {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment,
                        directory,
                        "planning",
                        "porelo-lib",
                        "main",
                        new DurableFile(PrivateFiles.ofSystem()),
                        clock);
        outbox.open(ids -> BEFORE);
        return outbox;
    }

    /** The tracker's refusal of a write it limited, with its wait, as the store gives it. */
    private static StoreException limited(final Duration wait) {
        return new StoreException.RateLimited("porelo-lib", "Too many calls.", wait);
    }

    /** How often the store was asked to write the command given. */
    private static long writes(final Fake store, final String id) {
        // Copied whole: the worker adds to it meanwhile.
        return Stream.of(store.calls.toArray(String[]::new))
                .filter(
                        call ->
                                call.startsWith("write ")
                                        && List.of(call.substring(6).split(",")).contains(id))
                .count();
    }

    /** The text save of an item's attachments. */
    private static org.fuin.porelo.planner.store.Command attachment(
            final String id, final org.fuin.porelo.planner.store.AttachmentEdit edit) {
        return new org.fuin.porelo.planner.store.Command.SetText(
                id,
                "AA1",
                org.fuin.porelo.planner.store.TextEdit.of(
                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE, edit),
                Basis.of(BEFORE),
                Recheck.none());
    }

    private static final String ADDRESS = "https://files.example.org/a/1";

    static Stream<StoreException> passing() {
        return Stream.of(
                limited(Duration.ofMinutes(1)),
                new StoreException.Busy("porelo-lib"),
                new StoreException.Unreachable("porelo-lib", "No route."));
    }

    @ParameterizedTest
    @MethodSource("passing")
    void anAttachTurnedAwayIsRefusedAndNeverSentLater(final StoreException why) {
        // Harm: the person attaches the file again after the refusal, and the planner writes the
        // first one's line later, so the text holds the file twice.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onGroup = commands -> List.of(new CommandWritten.Failed("c1", why));
        final CommandOutbox outbox = outbox(clock);
        final CommandRunner runner =
                new CommandRunner(outbox, store, CommandRunner.SHORTEST_WAIT, () -> {});

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        attachment(
                                                "c1",
                                                new org.fuin.porelo.planner.store.AttachmentEdit
                                                        .Add(
                                                        ADDRESS, "- ![a.png](" + ADDRESS + ")")))));

        assertThat(outcome).as("refused for good").isInstanceOf(CommandOutcome.Refused.class);
        final long sent = writes(store, "c1");
        clock.pass(Duration.ofHours(1));
        runner.resumeDue();
        assertThat(writes(store, "c1")).as("nothing is sent later").isEqualTo(sent);
        assertThat(outbox.nextWait(group -> true)).as("nothing waits").isEmpty();
    }

    @Test
    void aRemovalTheTrackerLimitedWaitsAsAnyTextSave() {
        // Harm: a removal is lost to a limit that passes by itself.
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        List.of(new CommandWritten.Failed("c1", limited(Duration.ofMinutes(1))));
        final CommandRunner runner =
                new CommandRunner(
                        outbox(new VirtualClock()), store, CommandRunner.SHORTEST_WAIT, () -> {});

        assertThat(
                        runner.submit(
                                new CommandGroup(
                                        "g1",
                                        List.of(
                                                attachment(
                                                        "c1",
                                                        new org.fuin.porelo.planner.store
                                                                .AttachmentEdit.Remove(
                                                                ADDRESS,
                                                                "- ![a.png](" + ADDRESS + ")",
                                                                0))))))
                .isInstanceOf(CommandOutcome.Held.class);
    }

    @Test
    void aCommandTheTrackerLimitedWaitsAndIsSentAgainOnceTheWaitPassed() {
        // Harm: a save the tracker only asked to wait for refused for good, so the person makes
        // it again by hand or loses it; or sent again before the tracker's wait ended.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        final List<Integer> calls = new ArrayList<>();
        store.onGroup =
                commands -> {
                    calls.add(commands.size());
                    return calls.size() == 1
                            ? List.of(
                                    new CommandWritten.Failed("c1", limited(Duration.ofMinutes(1))))
                            : List.of(new CommandWritten.Done("c1", null));
                };
        final CommandOutbox outbox = outbox(clock);
        final List<String> set = new ArrayList<>();
        final CommandRunner runner =
                new CommandRunner(outbox, store, CommandRunner.SHORTEST_WAIT, () -> set.add("set"));

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .as("told it waits until the tracker's time, not refused")
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> {
                            assertThat(held.why()).contains("2026-01-05T08:01:00Z");
                            assertThat(held.until())
                                    .as("the time the planner sends it")
                                    .isEqualTo(java.time.Instant.parse("2026-01-05T08:01:00Z"));
                        });
        assertThat(state(outbox, "g1", "c1")).as("kept as not written").isEqualTo(State.QUEUED);
        assertThat(set).as("its next run set").isNotEmpty();
        assertThat(outbox.nextWait(group -> true))
                .contains(java.time.Instant.parse("2026-01-05T08:01:00Z"));

        clock.pass(Duration.ofSeconds(59));
        assertThat(runner.resumeDue()).isTrue();
        assertThat(writes(store, "c1")).as("not sent before the wait passed").isEqualTo(1);

        clock.pass(Duration.ofSeconds(1));
        assertThat(runner.resumeDue()).isTrue();
        runner.resumeDue();

        assertThat(writes(store, "c1")).as("sent again once, after the wait").isEqualTo(2);
        assertThat(outbox.pending()).as("written").isEmpty();
    }

    @Test
    void theRestOfASaveTheTrackerLimitedPartWayIsSentAgainByItselfAndItsPartOnce() {
        // Harm: a save written in part before the tracker's limit held for a person to send by
        // hand, or the part that stood written again with the rest.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        commands.size() == 2
                                ? List.of(
                                        new CommandWritten.Done("c1", null),
                                        new CommandWritten.Failed(
                                                "c2", limited(Duration.ofMinutes(1))))
                                : List.of(new CommandWritten.Done("c2", null));
        final CommandOutbox outbox = outbox(clock);
        final CommandRunner runner =
                new CommandRunner(outbox, store, CommandRunner.SHORTEST_WAIT, () -> {});

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held -> {
                            assertThat(held.until())
                                    .as("the tracker's own wait")
                                    .isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));
                            assertThat(held.done())
                                    .extracting(Command::id)
                                    .as("told which part stands")
                                    .containsExactly("c1");
                        });
        assertThat(HeldSaveLines.saving(outbox.pending().getFirst()))
                .as("a part is written, so it is being saved and not only queued")
                .isTrue();
        clock.pass(Duration.ofMinutes(1));
        runner.resumeDue();
        assertThat(store.calls)
                .filteredOn(call -> call.startsWith("write"))
                .containsExactly("write c1,c2", "write c2");
        assertThat(outbox.pending()).as("written").isEmpty();
    }

    @Test
    void aBatchTheTrackerLimitedWholeWaitsAndIsSentAgainOnceTheWaitPassed() {
        // Harm: a save the tracker turned away whole before writing anything held as one that may
        // stand, so the person has to look at it and send it again by hand.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onGroup =
                commands -> {
                    throw limited(Duration.ofMinutes(1));
                };
        final CommandOutbox outbox = outbox(clock);
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"))));

        assertThat(outcome)
                .as("told it waits, not refused")
                .isInstanceOf(CommandOutcome.Held.class);
        assertThat(state(outbox, "g1", "c1")).as("kept as not written").isEqualTo(State.QUEUED);
        assertThat(state(outbox, "g1", "c2")).as("waits behind it").isEqualTo(State.QUEUED);
        assertThat(HeldSaveLines.stopped(outbox.pending().getFirst()))
                .as("not offered as held")
                .isFalse();
        assertThatThrownBy(() -> runner.resend("g1"))
                .as("not sent again by the owner account meanwhile")
                .isInstanceOf(IllegalStateException.class);

        store.onGroup =
                commands ->
                        commands.stream()
                                .map(c -> (CommandWritten) new CommandWritten.Done(c.id(), null))
                                .toList();
        clock.pass(Duration.ofMinutes(1));
        runner.resumeDue();

        assertThat(store.calls)
                .as("judged again on the board as it then stands, and sent in the group's order")
                .containsSubsequence("judge g1", "write c1,c2", "judge g1", "write c1,c2");
        assertThat(outbox.pending()).as("written").isEmpty();
    }

    @Test
    void aSaveTheTrackerHoldsBackForHoursKeepsItsPlaceAndIsSentAfterThatWait() {
        // Harm: a save of a long limit refused, for the person to make again, though the planner
        // sends it itself once the tracker takes calls.
        final VirtualClock clock = new VirtualClock();
        final Duration wait = Duration.ofHours(3);
        final Fake store = new Fake();
        store.onGroup = commands -> List.of(new CommandWritten.Failed("c1", limited(wait)));
        final CommandOutbox outbox = outbox(clock);
        final CommandRunner runner = new CommandRunner(outbox, store);

        final CommandOutcome outcome =
                runner.submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Held.class,
                        held ->
                                assertThat(held.until())
                                        .as("the tracker's own wait")
                                        .isEqualTo(clock.instant().plus(wait)));
        assertThat(state(outbox, "g1", "c1")).isEqualTo(State.QUEUED);

        store.onGroup = commands -> List.of(new CommandWritten.Done("c1", null));
        clock.pass(wait);
        runner.resumeDue();

        assertThat(writes(store, "c1")).as("sent again by itself").isEqualTo(2);
        assertThat(outbox.pending()).as("written").isEmpty();
    }

    @Test
    void aRestartDuringTheTrackersWaitSendsTheSaveOnceAndOnlyAfterTheWait() {
        // Harm: a save the tracker held back sent before its wait ended after a restart, sent
        // twice, or never sent.
        final VirtualClock clock = new VirtualClock();
        final Fake store = new Fake();
        store.onGroup =
                commands ->
                        List.of(new CommandWritten.Failed("c1", limited(Duration.ofMinutes(1))));
        final CommandOutbox first = outbox(clock);
        new CommandRunner(first, store)
                .submit(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        clock.pass(Duration.ofSeconds(30));

        final CommandOutbox again = outbox(clock);
        final CommandRunner runner = new CommandRunner(again, store);
        store.onGroup = commands -> List.of(new CommandWritten.Done("c1", null));
        runner.resume(again.waiting());
        runner.resumeDue();

        assertThat(writes(store, "c1")).as("not sent before the wait").isEqualTo(1);
        assertThat(again.nextWait(group -> true))
                .as("the wait kept across the restart")
                .contains(java.time.Instant.parse("2026-01-05T08:01:00Z"));

        clock.pass(Duration.ofSeconds(30));
        runner.resumeDue();
        runner.resumeDue();
        again.close();
        final CommandOutbox third = outbox(clock);
        new CommandRunner(third, store).resume(third.waiting());

        assertThat(writes(store, "c1")).as("sent once after the wait").isEqualTo(2);
        assertThat(third.pending()).isEmpty();
    }
}
