package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.HeldChange;
import org.fuin.porelo.contracts.planner.HeldCommand;
import org.fuin.porelo.contracts.planner.HeldOutcome;
import org.fuin.porelo.contracts.planner.HeldSave;
import org.fuin.porelo.contracts.planner.SaveEnding;
import org.fuin.porelo.contracts.planner.SaveState;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.MemoryTracker;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Each way a save ends, over a real tracker store and the outbox's file, read as getSave tells it
 * and read again after a restart.
 */
class SaveEndingsTest {

    private static final String FORGE = "https://github.com";

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Building", "Finished", "Rejected");

    private static final Duration WAIT = Duration.ofMinutes(2);

    private static final Failure LIMITED = new Failure.RateLimited(WAIT, "Too many calls.");

    private final MemoryTracker memory =
            new MemoryTracker(STATES, new ScopeRef(FORGE + "/example-org/example-project"));

    private final List<IssueRef> refs = new ArrayList<>();

    /** What the tracker does of the next write instead of taking it whole, once. */
    private final AtomicReference<@Nullable Function<List<Batch>, List<BatchResult>>> next =
            new AtomicReference<>();

    /** Whether the tracker answers no read, as while it is away. */
    private volatile boolean away;

    /** How many writes the tracker was sent. */
    private volatile int writes;

    private final VirtualClock clock = new VirtualClock();

    @TempDir Path directory;

    private PlanningStore store;

    private CommandOutbox outbox;

    private CommandRunner runner;

    private WorkRecord records;

    private ChangesRegistry changes;

    private HeldSavesService service;

    @BeforeEach
    void serve() throws Exception {
        for (int i = 0; i < 3; i++) {
            refs.add(memory.seed("Issue " + i, "Idea"));
        }
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        "example-org",
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of("example-project")),
                        new Workflow(
                                STATES,
                                List.of(new Workflow.Phase("All", STATES)),
                                List.of("Finished", "Rejected")),
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.get(0),
                        "github",
                        FORGE + "/orgs/example-org/projects/7");
        final IssueTracker tracker =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        if (away) {
                            throw new org.fuin.porelo.issues.api.TrackerException(
                                    new Failure.Unreachable("No answer."));
                        }
                        return memory.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        writes++;
                        final Function<List<Batch>, List<BatchResult>> instead =
                                next.getAndSet(null);
                        return instead == null
                                ? memory.execute(batches, within)
                                : instead.apply(batches);
                    }
                };
        store =
                new IssuesStoreOpener(
                                new TokenHold(
                                        origin -> "invented-token-0123456789",
                                        Duration.ofMinutes(1)),
                                (access, board) -> tracker,
                                Duration.ofSeconds(2))
                        .labelling(Runnable::run)
                        .clocked(clock::instant)
                        .open(project, () -> project);
        memory.dated(clock::instant);
        store.board();
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        final Projects projects = TestProjects.of((name, repository, branch) -> store, records);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new HeldSavesService(
                        projects.tracker(), changes, name -> new OutboxHeldSaves(outbox, runner));
        GivenInTests.give(
                projects,
                "alpha",
                "{\"repository\": \"git@example.org:example-org/example-project.git\"}");
        start();
    }

    @AfterEach
    void close() {
        outbox.close();
        changes.close();
        records.close();
    }

    private void start() {
        outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "alpha",
                        "git@example.org:example-org/example-project.git",
                        "main",
                        new DurableFile(PrivateFiles.ofSystem()),
                        clock);
        outbox.open(ids -> store.board());
        runner = new CommandRunner(outbox, store);
    }

    private void restart() {
        outbox.close();
        start();
    }

    private String id(final int issue) {
        return "example-project#" + memory.copyOf(refs.get(issue)).number;
    }

    private @Nullable String column(final int issue) {
        return memory.copyOf(refs.get(issue)).column;
    }

    private CommandGroup moving(final Writes written) {
        final Board board = store.board();
        return CommandGroups.of(written, Basis.of(board), Recheck.none(), board);
    }

    /** One save that moves every issue into a state. */
    private CommandGroup movingAll(final String state) {
        final Map<String, String> to = new LinkedHashMap<>();
        for (int i = 0; i < refs.size(); i++) {
            to.put(id(i), state);
        }
        return moving(new Writes(to, Map.of()));
    }

    /** The comments of the first issue as the tracker holds them, oldest first. */
    private List<String> comments() {
        return memory.read(new View.Comments(refs.get(0))).stream()
                .map(org.fuin.porelo.issues.api.model.Comment::text)
                .toList();
    }

    private SaveState state(final CommandGroup save) {
        return service.state("alpha", save.id());
    }

    /** Takes the named batches of the next write, and loses the answer of every one of them. */
    private void losesTheAnswer(final int... takes) {
        next.set(
                batches -> {
                    final List<BatchResult> results = new ArrayList<>();
                    for (int at = 0; at < batches.size(); at++) {
                        final Batch batch = batches.get(at);
                        final int one = at;
                        if (java.util.Arrays.stream(takes).anyMatch(take -> take == one)) {
                            memory.execute(List.of(batch), WAIT);
                        }
                        results.add(
                                new BatchResult.Written(
                                        batch.id(),
                                        batch.commands().stream()
                                                .<CommandResult>map(
                                                        each ->
                                                                new CommandResult.Unknown(
                                                                        each.id(),
                                                                        new Failure.Unreachable(
                                                                                "No answer.")))
                                                .toList(),
                                        Map.of(),
                                        Map.of(),
                                        List.of()));
                    }
                    return results;
                });
    }

    @Test
    void fourQueuedSavesMakeOneCallUntilTheToldWaitPassedAndAreThenEachWrittenOnce()
            throws Exception {
        // Harm: each queued save meets the tracker's limit by itself and lengthens it, or one held
        // back by the wait is given up or written twice.
        refs.add(memory.seed("Issue 3", "Idea"));
        store.refresh();
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        next.set(
                batches -> {
                    held(release);
                    return batches.stream()
                            .<BatchResult>map(
                                    batch -> new BatchResult.NotWritten(batch.id(), null, LIMITED))
                            .toList();
                });
        final List<CommandGroup> saves = new ArrayList<>();
        for (int i = 0; i < refs.size(); i++) {
            saves.add(moving(new Writes(Map.of(id(i), "Backlog"), Map.of())).from("window-1"));
        }
        saves.forEach(runner::queue);
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            // One not under way yet would wait behind the first of its window, and be told no time.
            atTheTurn(saves.size() - 1);
            release.countDown();
            awaited(
                    () ->
                            saves.stream()
                                    .allMatch(save -> outbox.waitsUntil(save.id()).isPresent()));
            assertThat(writes).as("calls inside the wait").isEqualTo(1);
            assertThat(saves)
                    .as("the time each window is told")
                    .allSatisfy(
                            save ->
                                    assertThat(outbox.waitsUntil(save.id()).orElseThrow())
                                            .isAfterOrEqualTo(clock.instant().plus(WAIT)));

            clock.pass(WAIT.plusSeconds(1));
            // Again and again, as the planner's own runs: one passes over a save whose first try is
            // told as waiting while the worker still holds it.
            awaited(
                    () -> {
                        runner.resumeDue();
                        return outbox.pending().isEmpty();
                    });
        } finally {
            release.countDown();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(5_000);
        }
        assertThat(writes).as("each save written once after it").isEqualTo(1 + saves.size());
        for (int i = 0; i < refs.size(); i++) {
            assertThat(column(i)).isEqualTo("Backlog");
        }
    }

    /** Holds a call of the tracker until the latch opens. */
    private static void held(final java.util.concurrent.CountDownLatch release) {
        try {
            assertThat(release.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Has one save's write under way until the latch given opens; then the next one is set. */
    private CommandGroup writeUnderWay(
            final java.util.concurrent.CountDownLatch release,
            final @Nullable Function<List<Batch>, List<BatchResult>> then)
            throws InterruptedException {
        final java.util.concurrent.CountDownLatch under =
                new java.util.concurrent.CountDownLatch(1);
        next.set(
                batches -> {
                    under.countDown();
                    held(release);
                    next.set(then);
                    return memory.execute(batches, WAIT);
                });
        final CommandGroup save = noted(0);
        runner.queue(save);
        return save;
    }

    /** A save that writes a comment on an issue, so one written twice is seen twice. */
    private CommandGroup noted(final int issue) {
        return new CommandGroup(
                        "note-" + issue,
                        List.of(new Command.Comment("note-" + issue, id(issue), "The saved note")))
                .from("window-" + issue);
    }

    private long notes(final int issue) {
        return memory.read(new View.Comments(refs.get(issue))).stream()
                .filter(comment -> comment.text().contains("The saved note"))
                .count();
    }

    /**
     * Queues a save for each of four issues behind the write under way, each ready for its turn.
     */
    private List<CommandGroup> fourReady() throws InterruptedException {
        final List<CommandGroup> saves = new ArrayList<>();
        awaited(() -> writes == 1);
        for (int i = 1; i <= 4; i++) {
            saves.add(noted(i));
            runner.queue(saves.getLast());
        }
        atTheTurn(4);
        return saves;
    }

    /** Waits until so many saves under way wait for the board's turn. */
    private static void atTheTurn(final int count) throws InterruptedException {
        awaited(
                () ->
                        Thread.getAllStackTraces().entrySet().stream()
                                        .filter(
                                                each ->
                                                        each.getKey()
                                                                .getName()
                                                                .startsWith(
                                                                        CommandRunner.SAVE_THREAD))
                                        .filter(
                                                each ->
                                                        java.util.Arrays.stream(each.getValue())
                                                                .anyMatch(
                                                                        at ->
                                                                                at.getClassName()
                                                                                        .endsWith(
                                                                                                "BoardTurns")))
                                        .filter(
                                                each ->
                                                        each.getKey().getState()
                                                                == Thread.State.WAITING)
                                        .count()
                                >= count);
    }

    @Test
    void fourSavesReadyBehindOneUnderWayStandAfterOneFurtherWrite() throws Exception {
        // Harm: the save under way takes a place of the queue's, so one of four waits a call more.
        for (int i = 3; i < 5; i++) {
            refs.add(memory.seed("Issue " + i, "Idea"));
        }
        store.refresh();
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        writeUnderWay(release, null);
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            fourReady();
            release.countDown();
            awaited(() -> outbox.pending().isEmpty());
        } finally {
            release.countDown();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(5_000);
        }
        assertThat(writes).as("the one under way and one more").isEqualTo(2);
        for (int i = 0; i < 5; i++) {
            assertThat(notes(i)).as("the note on issue %s", i).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ofASharedWriteWhoseAnswerIsLostEachSaveStandsOnceAlsoAfterAStop(final boolean stopped)
            throws Exception {
        // Harm: a save of a shared write is sent a second time, or one is never told its end.
        for (int i = 3; i < 5; i++) {
            refs.add(memory.seed("Issue " + i, "Idea"));
        }
        store.refresh();
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger lost =
                new java.util.concurrent.atomic.AtomicInteger();
        writeUnderWay(
                release,
                batches -> {
                    lost.set(batches.size());
                    // Two of the four are written before the answer is lost.
                    memory.execute(batches.subList(0, Math.min(2, batches.size())), WAIT);
                    throw new org.fuin.porelo.issues.api.TrackerException(
                            new Failure.Unreachable("The answer was lost."));
                });
        final Thread worker = Thread.ofPlatform().start(() -> runner.work(() -> {}));
        try {
            final List<CommandGroup> saves = fourReady();
            release.countDown();
            // Those the tracker shows written have ended by then, the others stand as untold.
            awaited(
                    () ->
                            lost.get() > 0
                                    && outbox.pending().stream()
                                            .allMatch(
                                                    each ->
                                                            UnknownOutcomes.untoldTries(each)
                                                                    == 1));
            assertThat(lost).as("the saves of the lost call").hasValue(4);
            if (stopped) {
                assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
                restart();
            }

            for (int time = 0; time < 3; time++) {
                judgedAgain();
                runner.resumeDue();
            }

            for (int i = 1; i <= 4; i++) {
                assertThat(notes(i)).as("the note on issue %s", i).isEqualTo(1);
                assertThat(state(saves.get(i - 1)).state())
                        .as("the save of issue %s", i)
                        .isEqualTo(SaveState.StateWords.SAVED);
            }
        } finally {
            release.countDown();
            assertThat(runner.drain(Duration.ofSeconds(5))).isTrue();
            worker.join(5_000);
        }
    }

    private static void awaited(final java.util.function.BooleanSupplier met)
            throws InterruptedException {
        final long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!met.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited too long").isLessThan(end);
            Thread.sleep(5);
        }
    }

    @Test
    void aSaveTheTrackerTakesEndsSavedWithWhatItWroteAlsoAfterARestart() {
        // Harm: a save that stands told as unknown after a restart, so it is made again.
        final CommandGroup save = movingAll("Backlog");

        assertThat(runner.submit(save)).isInstanceOf(CommandOutcome.Done.class);
        for (int start = 0; start < 2; start++) {
            final SaveState ended = state(save);
            assertThat(ended.state()).isEqualTo(SaveState.StateWords.SAVED);
            assertThat(ended.items()).containsExactly(id(0), id(1), id(2));
            assertThat(ended.revision()).as("the revision it left").isNotNull();
            restart();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void ofSeveralMovesOnlyTheOneTheTrackerRefusesEndsRefusedWhereverItStands(final int refused) {
        // Harm: one issue the tracker refuses keeps the person's other moves unsaved, or stays in
        // the held saves though the person was told the refusal.
        next.set(
                batches -> {
                    final List<BatchResult> results = new ArrayList<>();
                    for (int at = 0; at < batches.size(); at++) {
                        results.addAll(
                                at == refused
                                        ? List.of(
                                                new BatchResult.NotWritten(
                                                        batches.get(at).id(),
                                                        batches.get(at).commands().getFirst().id(),
                                                        new Failure.Refused(
                                                                null, "Not in this state.")))
                                        : memory.execute(List.of(batches.get(at)), WAIT));
                    }
                    return results;
                });
        final CommandGroup save = movingAll("Backlog");

        final CommandOutcome outcome = runner.submit(save);

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        one -> {
                            assertThat(one.cause())
                                    .as("named, so its move alone is told MoveNotAllowed")
                                    .isInstanceOfSatisfying(
                                            StoreException.NotSavable.class,
                                            why ->
                                                    assertThat(why.subject())
                                                            .isEqualTo(id(refused)));
                            assertThat(one.done()).hasSize(2);
                        });
        for (int i = 0; i < refs.size(); i++) {
            assertThat(column(i)).isEqualTo(i == refused ? "Idea" : "Backlog");
        }
        assertThat(outbox.pending()).as("its caller was told, so nothing is held").isEmpty();
        restart();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(state(save).reason()).as("the reason, still readable").isNotBlank();
        assertThat(outbox.saved(save.id()).orElseThrow().refused())
                .as("with what it would have written")
                .singleElement()
                .satisfies(
                        kept ->
                                assertThat(kept.changes().issueStates())
                                        .containsEntry(id(refused), "Backlog"));
        assertThatThrownBy(() -> service.drop("alpha", save.id()))
                .as("nothing of it waits for a decision")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aFailureThatNamesNoIssueIsLookedUpForEachOfTheMoves() {
        // Harm: moves that stand told as failed with the one that does not, so all are made again.
        losesTheAnswer(0, 2);
        final CommandGroup save = movingAll("Backlog");
        final CommandOutcome outcome = runner.submit(save);

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        unsure -> {
                            assertThat(unsure.done()).as("found standing").hasSize(2);
                            assertThat(unsure.mayHaveWritten()).isTrue();
                        });
        assertThat(outbox.told(save.id()))
                .as("held, as nobody can tell yet")
                .extracting(CommandOutbox.Told::state)
                .containsExactly(
                        CommandOutbox.State.DONE,
                        CommandOutbox.State.HELD,
                        CommandOutbox.State.DONE);
    }

    @Test
    void oneFailedCallOverManyCommandsIsOneTryWithEachCommandsOutcome() {
        // Harm: a broken call told as three tries, as if the save had been sent three times.
        next.set(
                batches -> {
                    throw new org.fuin.porelo.issues.api.TrackerException(
                            new Failure.Unreachable("The line broke."));
                });
        final CommandGroup save = movingAll("Backlog");
        runner.submit(save);

        assertThat(outbox.tries(save.id()))
                .singleElement()
                .satisfies(
                        tried ->
                                assertThat(tried.outcomes().keySet())
                                        .containsExactlyInAnyOrderElementsOf(
                                                save.commands().stream()
                                                        .map(Command::id)
                                                        .toList()));
        assertThat(held())
                .singleElement()
                .satisfies(
                        told ->
                                assertThat(told.tries())
                                        .singleElement()
                                        .satisfies(
                                                tried -> {
                                                    assertThat(tried.outcomes())
                                                            .extracting(HeldOutcome::target)
                                                            .containsExactly(id(0), id(1), id(2));
                                                    assertThat(tried.outcomes())
                                                            .extracting(HeldOutcome::ending)
                                                            .containsOnly(SaveEnding.UNKNOWN);
                                                }));
    }

    @Test
    void aSaveTheTrackerLimitedPartWayIsSavingKeepsItsWaitOverARestartAndSendsOnlyTheRest() {
        // Harm: the rest of a save given up, sent before the tracker's wait ended, sent with the
        // part that stands, or told as not begun.
        next.set(
                batches -> {
                    final List<BatchResult> results =
                            new ArrayList<>(memory.execute(batches.subList(0, 1), WAIT));
                    batches.subList(1, batches.size())
                            .forEach(
                                    rest ->
                                            results.add(
                                                    new BatchResult.NotWritten(
                                                            rest.id(), null, LIMITED)));
                    return results;
                });
        final CommandGroup save = movingAll("Backlog");

        runner.submit(save);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVING);
        restart();
        assertThat(state(save).state())
                .as("after a restart")
                .isEqualTo(SaveState.StateWords.SAVING);
        runner.resumeDue();
        assertThat(writes).as("not sent before the wait").isEqualTo(1);

        clock.pass(WAIT);
        runner.resumeDue();

        assertThat(writes).as("sent once more").isEqualTo(2);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(state(save).items()).containsExactly(id(0), id(1), id(2));
        for (int i = 0; i < refs.size(); i++) {
            assertThat(column(i)).isEqualTo("Backlog");
        }
    }

    @Test
    void aClosingCommentTheLimitTurnedAwayStandsAfterTheResendInOrderEachOnce() {
        // Harm: the reason of a close lost beside another comment of the issue, or a comment that
        // stands written a second time with the rest.
        final CommandGroup first =
                new CommandGroup(
                        "first", List.of(new Command.Comment("first/0", id(0), "The saved note")));
        assertThat(runner.submit(first)).isInstanceOf(CommandOutcome.Done.class);
        next.set(
                batches ->
                        batches.stream()
                                .<BatchResult>map(
                                        batch ->
                                                new BatchResult.NotWritten(
                                                        batch.id(), null, LIMITED))
                                .toList());
        final CommandGroup close =
                moving(
                        new Writes(
                                Map.of(id(0), "Rejected"),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(id(0), new Writes.Reason("Rejected", "Not needed")),
                                Map.of()));

        runner.submit(close);
        assertThat(comments()).hasSize(1);
        clock.pass(WAIT);
        runner.resumeDue();
        runner.resumeDue();

        assertThat(state(close).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(column(0)).isEqualTo("Rejected");
        final List<String> comments = comments();
        assertThat(comments).hasSize(2);
        assertThat(comments.get(0)).contains("The saved note");
        assertThat(comments.get(1)).contains("Not needed");
    }

    @Test
    void aReasonAloneIsWrittenOnceAndSavedAgainWithoutAWrite() {
        // Harm: why an issue was closed never reaches the tracker, or stands there twice.
        assertThat(runner.submit(moving(new Writes(Map.of(id(0), "Rejected"), Map.of()))))
                .isInstanceOf(CommandOutcome.Done.class);
        final Writes reason =
                new Writes(
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(id(0), new Writes.Reason("Rejected", "A duplicate")),
                        Map.of());

        for (int sent = 0; sent < 2; sent++) {
            final CommandGroup save = moving(reason);
            assertThat(runner.submit(save)).isInstanceOf(CommandOutcome.Done.class);
            assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
            assertThat(comments())
                    .singleElement()
                    .satisfies(text -> assertThat(text).contains("A duplicate"));
        }
    }

    @Test
    void aReasonAloneTheTrackerCannotTakeIsRefusedWithWhyAndWritesNothing() {
        // Harm: the reason is dropped without a word, so nobody knows the tracker lacks it.
        runner.submit(moving(new Writes(Map.of(id(0), "Rejected"), Map.of())));
        next.set(
                batches ->
                        batches.stream()
                                .<BatchResult>map(
                                        batch ->
                                                new BatchResult.NotWritten(
                                                        batch.id(),
                                                        batch.commands().getFirst().id(),
                                                        new Failure.Invalid(
                                                                null, "The text is too long.")))
                                .toList());
        final CommandGroup save =
                moving(
                        new Writes(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(id(0), new Writes.Reason("Rejected", "A duplicate")),
                                Map.of()));

        final CommandOutcome outcome = runner.submit(save);

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        one ->
                                assertThat(one.cause())
                                        .hasMessageContaining("The text is too long."));
        assertThat(comments()).isEmpty();
        assertThat(outbox.pending()).isEmpty();
        assertThat(state(save).reason()).isNotBlank();
    }

    @Test
    void aHeldMoveTheBoardShowsLeavesAsNeedlessAndIsToldSo() {
        // Harm: a save with nothing left to write asks the person for a decision for ever, or
        // vanishes without a word.
        final CommandGroup save = moving(new Writes(Map.of(id(0), "Backlog"), Map.of()));
        outbox.enqueue(save);
        outbox.begin(save.commands().getFirst().id());
        outbox.refused(
                save.commands().getFirst().id(),
                new StoreException.Changed(List.of(id(0))),
                false,
                null);
        memory.asPerson(refs.get(0), entry -> entry.column = "Backlog");
        store.refresh();

        clock.pass(Duration.ofSeconds(1));
        final int left =
                HeldSettling.settle(
                        "alpha",
                        new OutboxHeldSaves(outbox, runner),
                        store.board(),
                        Optional.of(clock.instant()),
                        clock);

        assertThat(left).isEqualTo(1);
        assertThat(outbox.pending()).isEmpty();
        restart();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(state(save).note()).isEqualTo(HeldSavesService.NOT_NEEDED);
        assertThat(writes).as("nothing is written for it").isZero();
    }

    @Test
    void aSaveStoppedAfterItsWriteAndBeforeAnythingElseIsStillTold() throws Exception {
        // Harm: between a save's end and its record, or after a stop there, the planner says it
        // never took a save that stands.
        final CommandGroup save = moving(new Writes(Map.of(id(0), "Backlog"), Map.of()));
        final Path file = directory.resolve(CommandOutbox.FILE);
        final List<byte[]> files = new ArrayList<>();
        outbox.enqueue(save);
        final String command = save.commands().getFirst().id();
        outbox.begin(command);
        outbox.done(List.of(command), Map.of(), new CommandOutbox.Left(save.id(), "r9", Map.of()));
        files.add(Files.readAllBytes(file));

        assertThat(new String(files.getFirst(), java.nio.charset.StandardCharsets.UTF_8))
                .as("the write that ends it keeps it as ended")
                .contains("\"group\":\"" + save.id() + "\"", "\"revision\":\"r9\"");
        restart();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void theMovesASaveOfStagesStoppedOnAreToldAfterARestart() {
        // Harm: a save that stopped part way told as never taken once the planner was restarted.
        new OutboxHeldSaves(outbox, runner)
                .wroteOnCall(
                        "5c2c4a8e-0000-4000-8000-000000000001",
                        "r3",
                        List.of(id(0), "example-project#90"),
                        new org.fuin.porelo.planner.core.work.SaveFailure(
                                "Changed", id(1), List.of()));
        restart();

        final SaveState told = service.state("alpha", "5c2c4a8e-0000-4000-8000-000000000001");
        assertThat(told.state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(told.reason()).contains(id(1));
        assertThat(told.items())
                .as("what stands, a raised story included, in the order written")
                .containsExactly(id(0), "example-project#90");
    }

    /** One of every kind of refusal a store can throw. */
    private static List<StoreException> everyKind() {
        return List.of(
                new StoreException.NoSuchStory("ST1"),
                new StoreException.NoSuchIssue("example-project#1"),
                new StoreException.WorkflowMissing("example-project"),
                new StoreException.CredentialRefused("example-project"),
                new StoreException.NoForgeAccess(FORGE, "issues"),
                new StoreException.Unreachable("example-project", "No route."),
                new StoreException.RateLimited("example-project", "Too many calls.", WAIT),
                new StoreException.Unreadable("example-project", "Cut off."),
                new StoreException.ItemsDirectoryRefused("/home/person/items", "Not a folder."),
                new StoreException.Changed(List.of("example-project#1")),
                new StoreException.BasisIncomplete(List.of("example-project#1")),
                new StoreException.StaleRevision("r1"),
                new StoreException.NotSavable("example-project#1", "Not in this state."),
                new StoreException.InStory("example-project#1", "ST1", "story"),
                new StoreException.Busy("example-project"),
                new StoreException.Loading(
                        "example-project",
                        new org.fuin.porelo.planner.store.ReadProgress(
                                java.time.Instant.EPOCH,
                                0,
                                null,
                                null,
                                "example-project",
                                org.fuin.porelo.planner.store.ReadProgress.Kind.values()[0],
                                null)),
                new StoreException.VaultLocked(FORGE),
                new StoreException.PartlySaved("example-project", List.of(), "Cut off."),
                new StoreException.LabelsNotKept("example-project", "Not offered."),
                new StoreException.Fault(
                        "example-project", new IllegalStateException("A rule broke.")));
    }

    /** The kinds of a sealed refusal that can be thrown, those below another among them. */
    private static java.util.stream.Stream<Class<?>> kinds(final Class<?> sealed) {
        final Class<?>[] below = sealed.getPermittedSubclasses();
        final java.util.stream.Stream<Class<?>> own =
                java.lang.reflect.Modifier.isAbstract(sealed.getModifiers())
                        ? java.util.stream.Stream.empty()
                        : java.util.stream.Stream.of(sealed);
        return below == null
                ? own
                : java.util.stream.Stream.concat(
                        own, java.util.Arrays.stream(below).flatMap(SaveEndingsTest::kinds));
    }

    @Test
    void whateverRefusalStopsASaveTheNextStartStillOpensTheOutbox() {
        // Harm: one stage of a save stands, the next one meets the tracker's limit, and the next
        // start refuses the project's whole outbox, every waiting and held save in it.
        assertThat(everyKind())
                .as("every kind a store can throw")
                .extracting(Object::getClass)
                .containsExactlyInAnyOrderElementsOf(kinds(StoreException.class).toList());
        final org.assertj.core.api.SoftAssertions each = new org.assertj.core.api.SoftAssertions();
        final Path file = directory.resolve(CommandOutbox.FILE);
        int number = 0;
        for (final StoreException refusal : everyKind()) {
            final String kind = refusal.getClass().getSimpleName();
            final String save = "5c2c4a8e-0000-4000-8000-" + String.format("%012d", ++number);
            each.assertThat(CommandOutbox.Why.of(refusal).sound())
                    .as(kind + " as a command keeps it")
                    .isTrue();
            new OutboxHeldSaves(outbox, runner)
                    .wroteOnCall(
                            save,
                            "r3",
                            List.of(id(0)),
                            org.fuin.porelo.planner.core.work.SaveFailure.of(refusal));
            try {
                restart();
                final SaveState told = service.state("alpha", save);
                each.assertThat(told.state()).as(kind).isEqualTo(SaveState.StateWords.HELD);
                each.assertThat(told.reason()).as(kind).isNotBlank();
                each.assertThat(told.items()).as(kind).containsExactly(id(0));
                each.assertThat(told.ending())
                        .as(kind + " after a stage that stands is no refusal before any write")
                        .isNull();
            } catch (final WorkRefusal closed) {
                each.fail("%s closes the outbox: %s", kind, closed.getMessage());
                try {
                    Files.delete(file);
                } catch (final java.io.IOException undeleted) {
                    throw new java.io.UncheckedIOException(undeleted);
                }
                start();
            }
        }
        each.assertAll();
    }

    @Test
    void aChangeTheNextStartWouldRefuseIsNeverWritten() throws Exception {
        // Harm: one save kept in a shape the reader refuses takes every other save with it.
        final CommandGroup waiting = movingAll("Backlog");
        outbox.enqueue(waiting);
        final Path file = directory.resolve(CommandOutbox.FILE);
        final byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(
                        () ->
                                outbox.keepStopped(
                                        "5c2c4a8e-0000-4000-8000-000000000001",
                                        "r3",
                                        List.of(id(0)),
                                        new CommandOutbox.Why("Whatever", "", "")))
                .isInstanceOf(WorkRefusal.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        restart();
        assertThat(outbox.waiting()).containsExactly(waiting.id());
    }

    /** Takes the first move, refuses the second, and turns the third away by the limit. */
    private void refusesOneAndLimitsTheNext() {
        next.set(
                batches -> {
                    final List<BatchResult> results =
                            new ArrayList<>(memory.execute(batches.subList(0, 1), WAIT));
                    results.add(
                            new BatchResult.NotWritten(
                                    batches.get(1).id(),
                                    batches.get(1).commands().getFirst().id(),
                                    new Failure.Refused(null, "Not in this state.")));
                    results.add(new BatchResult.NotWritten(batches.get(2).id(), null, LIMITED));
                    return results;
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusalItsCallerWasToldLeavesTheHeldSavesOnceTheRestIsWritten(final boolean restarted) {
        // Harm: a move the person was told is refused stays among the held saves for good, offered
        // to be sent again.
        refusesOneAndLimitsTheNext();
        final CommandGroup save = movingAll("Backlog");
        assertThat(runner.submit(save)).isInstanceOf(CommandOutcome.Refused.class);
        if (restarted) {
            restart();
        }
        clock.pass(WAIT);
        runner.resumeDue();

        assertThat(column(2)).as("the rest is written").isEqualTo("Backlog");
        assertThat(outbox.pending()).as("nothing is held").isEmpty();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(state(save).reason()).isNotBlank();
        assertThat(state(save).items()).containsExactly(id(0), id(2));
        restart();
        assertThat(state(save).items()).as("after a restart").containsExactly(id(0), id(2));
    }

    @Test
    void aRefusalNobodyWasToldStaysHeldOnceTheRestIsWritten() {
        // Harm: a move that failed while nobody waited for its answer vanishes without a word.
        refusesOneAndLimitsTheNext();
        final CommandGroup save = movingAll("Backlog").from("window-1");
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());
        clock.pass(WAIT);
        runner.resumeDue();

        assertThat(column(2)).as("the rest is written").isEqualTo("Backlog");
        assertThat(outbox.pending()).as("still offered to the person").hasSize(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTasksQueuedSaveRefusedWithNothingWrittenIsReadByItsTaskAndNotHeldForThePerson(
            final boolean inPart) {
        // Harm: the person is asked to resend or drop a save of an agent's that wrote nothing and
        // that the agent corrects and sends anew by itself.
        if (inPart) {
            refusesOneAndLimitsTheNext();
        } else {
            next.set(
                    batches ->
                            batches.stream()
                                    .<BatchResult>map(
                                            batch ->
                                                    new BatchResult.NotWritten(
                                                            batch.id(),
                                                            batch.commands().getFirst().id(),
                                                            new Failure.Refused(
                                                                    null, "Not in this state.")))
                                    .toList());
        }
        final CommandGroup save = movingAll("Backlog").by("task:alpha:coder");
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());
        clock.pass(WAIT);
        runner.resumeDue();

        // What names the task on a part written is a save of its own, which waits for no person.
        assertThat(outbox.pending())
                .as("nothing asks the person")
                .flatExtracting(CommandOutbox.Group::commands)
                .extracting(CommandOutbox.Told::state)
                .doesNotContain(CommandOutbox.State.HELD, CommandOutbox.State.REFUSED);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(state(save).ending()).isEqualTo(SaveEnding.REFUSED);
        assertThat(state(save).reason()).isNotBlank();
    }

    @Test
    void aTasksQueuedSaveThatMayBeWrittenStaysWithThePerson() {
        // Harm: an agent's save that may stand leaves unseen, or is told to the agent as refused,
        // and is made twice.
        losesTheAnswerAndGoesAway();
        final CommandGroup save =
                moving(new Writes(Map.of(id(0), "Backlog"), Map.of())).by("task:alpha:coder");
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());
        away = false;

        assertThat(outbox.pending()).hasSize(1);
        assertThat(state(save).ending()).isEqualTo(SaveEnding.UNKNOWN);
    }

    @Test
    void aSaveStoppedOnItsCallThatMayStandInPartIsNotToldAsRefused() {
        // Harm: an agent is told that nothing of what stopped was written, sends it anew, and what
        // stands is made twice. The items a save stopped on its call names are those that stand.
        final String unsure = java.util.UUID.randomUUID().toString();
        final String stands = java.util.UUID.randomUUID().toString();
        final String sure = java.util.UUID.randomUUID().toString();
        outbox.keepStopped(
                unsure,
                "",
                List.of(id(0)),
                new CommandOutbox.Why("PartlySaved", "example-project", ""));
        outbox.keepStopped(stands, "", List.of(id(0)), new CommandOutbox.Why("Changed", id(1), ""));
        outbox.keepStopped(sure, "", List.of(), new CommandOutbox.Why("Changed", id(1), ""));

        assertThat(service.state("alpha", unsure).ending()).isNull();
        assertThat(service.state("alpha", unsure).reason()).contains("may have been written");
        assertThat(service.state("alpha", stands).ending()).isNull();
        assertThat(service.state("alpha", stands).items()).containsExactly(id(0));
        assertThat(service.state("alpha", sure).ending())
                .as("one of which nothing stands")
                .isEqualTo(SaveEnding.REFUSED);
    }

    /** The held saves as the person reads them. */
    private List<HeldSave> held() {
        final Board board = store.board();
        return HeldSaveLines.answers(
                "alpha", new OutboxHeldSaves(outbox, runner), board, store.boardReadAt(board));
    }

    @Test
    void aMoveWhoseAnswerWasLostIsToldAsPerhapsWrittenAndAlikeEverywhere() {
        // Harm: a move that may stand is told as not saved, so it is made again by hand or by the
        // agent that sent it.
        losesTheAnswerAndGoesAway();
        final CommandGroup save =
                moving(new Writes(Map.of(id(0), "Backlog"), Map.of())).from("window-1");
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());
        away = false;

        assertThat(state(save).ending()).isEqualTo(SaveEnding.UNKNOWN);
        assertThat(state(save).reason())
                .contains("may have been written", "reading the board again");
        assertThat(held())
                .singleElement()
                .satisfies(
                        told -> {
                            assertThat(told.ending()).isEqualTo(SaveEnding.UNKNOWN);
                            assertThat(told.reason()).isEqualTo(state(save).reason());
                            assertThat(told.commands().getFirst().ending())
                                    .isEqualTo(SaveEnding.UNKNOWN);
                        });
    }

    @Test
    void aHeldSaveMarksWhatIsWrittenAndWhatIsStillToBeSaved() {
        // Harm: the person saves again by hand what stands already.
        next.set(
                batches -> {
                    final List<BatchResult> results =
                            new ArrayList<>(memory.execute(batches.subList(0, 1), WAIT));
                    for (final Batch batch : batches.subList(1, batches.size())) {
                        results.add(
                                new BatchResult.NotWritten(
                                        batch.id(),
                                        batch.commands().getFirst().id(),
                                        new Failure.Refused(null, "Not in this state.")));
                    }
                    return results;
                });
        final CommandGroup save = movingAll("Backlog").from("window-1");
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());

        assertThat(held())
                .singleElement()
                .satisfies(
                        told -> {
                            assertThat(told.ending()).isEqualTo(SaveEnding.REFUSED);
                            assertThat(told.commands())
                                    .extracting(HeldCommand::ending)
                                    .containsExactly(
                                            SaveEnding.SAVED,
                                            SaveEnding.REFUSED,
                                            SaveEnding.REFUSED);
                            assertThat(told.changes())
                                    .extracting(HeldChange::target)
                                    .doesNotContain(id(0));
                        });
    }

    /** Runs the worker over the groups queued until none may be sent now, then ends it. */
    private void worked() throws InterruptedException {
        final CommandRunner working = runner;
        final Thread worker = Thread.ofPlatform().start(() -> working.work(() -> {}));
        final long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!working.queued().isEmpty() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertThat(working.queued()).as("the worker ran every group").isEmpty();
        assertThat(working.drain(Duration.ofSeconds(5))).isTrue();
        worker.join(5000);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anIssueMadeBeforeTheLimitIsNamedOnceTheRestIsWritten(final boolean restarted) {
        // Harm: a save that made an issue tells its repository instead of the issue, so nobody
        // finds what it made.
        next.set(
                batches -> {
                    final List<BatchResult> results =
                            new ArrayList<>(memory.execute(batches.subList(0, 1), WAIT));
                    batches.subList(1, batches.size())
                            .forEach(
                                    rest ->
                                            results.add(
                                                    new BatchResult.NotWritten(
                                                            rest.id(), null, LIMITED)));
                    return results;
                });
        final String group = "5c2c4a8e-0000-4000-8000-000000000003";
        final CommandGroup save =
                new CommandGroup(
                        group,
                        List.of(
                                new Command.CreateIssue(
                                        group + "/0",
                                        new NewIssue(
                                                "example-project",
                                                "The new issue",
                                                "It must be true.",
                                                null),
                                        Basis.none(),
                                        Recheck.none()),
                                new Command.Write(
                                        group + "/1",
                                        id(0),
                                        new Writes(Map.of(id(0), "Backlog"), Map.of()),
                                        Basis.of(store.board()),
                                        Recheck.none())));
        runner.submit(save);
        if (restarted) {
            restart();
        }
        clock.pass(WAIT);
        runner.resumeDue();

        final String made =
                memory.refs().stream()
                        .map(memory::copyOf)
                        .filter(entry -> entry.title.equals("The new issue"))
                        .map(entry -> "example-project#" + entry.number)
                        .findFirst()
                        .orElseThrow();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(state(save).items()).containsExactly(made, id(0));
    }

    @Test
    void twoFilesAttachedInARowBothStandAlsoAfterARestart() throws Exception {
        // Harm: the second of two files attached at once writes over the first one's entry, or is
        // refused as changed by it after its upload.
        final Board seen = store.board();
        final String second = "- ![b.png](https://files.example.org/a/2)";
        runner.queue(
                new CommandGroup(
                                "5c2c4a8e-0000-4000-8000-00000000000b",
                                List.of(
                                        attachment(
                                                "5c2c4a8e-0000-4000-8000-00000000000b/0",
                                                seen,
                                                new AttachmentEdit.Add(
                                                        "https://files.example.org/a/1",
                                                        ATTACHED))))
                        .from("window-1"));
        runner.queue(
                new CommandGroup(
                                "5c2c4a8e-0000-4000-8000-00000000000c",
                                List.of(
                                        attachment(
                                                "5c2c4a8e-0000-4000-8000-00000000000c/0",
                                                seen,
                                                new AttachmentEdit.Add(
                                                        "https://files.example.org/a/2", second))))
                        .from("window-1"));
        worked();

        assertThat(attached(ATTACHED)).as("the first").isEqualTo(1);
        assertThat(attached(second)).as("the second").isEqualTo(1);
        restart();
        assertThat(outbox.pending()).as("nobody is asked").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSecondMoveStandsOnTheFirstSaveOfItsWindowRefusedInPart(final boolean answered)
            throws Exception {
        // Harm: a person's second move of an issue refused as changed by the person's own first
        // move, because another move of that first save was refused.
        final Board seen = store.board();
        final CommandGroup first =
                CommandGroups.of(
                                new Writes(Map.of(id(0), "Backlog", id(1), "Backlog"), Map.of()),
                                Basis.of(seen),
                                Recheck.none(),
                                seen)
                        .from("window-1");
        final CommandGroup second =
                CommandGroups.of(
                                new Writes(Map.of(id(0), "Building"), Map.of()),
                                Basis.of(seen),
                                Recheck.none(),
                                seen)
                        .from("window-1");
        next.set(
                batches -> {
                    if (answered) {
                        runner.queue(second);
                    }
                    final List<BatchResult> results = new ArrayList<>();
                    for (final Batch batch : batches) {
                        results.addAll(
                                batch.commands().toString().contains(refs.get(1).toString())
                                        ? List.of(
                                                new BatchResult.NotWritten(
                                                        batch.id(),
                                                        batch.commands().getFirst().id(),
                                                        new Failure.Refused(
                                                                null, "Not in this state.")))
                                        : memory.execute(List.of(batch), WAIT));
                    }
                    return results;
                });
        if (answered) {
            assertThat(runner.submit(first)).isInstanceOf(CommandOutcome.Refused.class);
        } else {
            runner.queue(first);
            runner.queue(second);
        }
        worked();

        assertThat(column(1)).as("refused").isEqualTo("Idea");
        assertThat(column(0)).as("moved on by the second save").isEqualTo("Building");
        assertThat(state(second).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void aWaitNoClockCanHoldEndsAndTheSaveIsWritten() {
        // Harm: a wait too long to be counted leaves the save begun, never sent again until a
        // restart, or a save waits for years.
        final Failure endless =
                new Failure.RateLimited(Duration.ofSeconds(Long.MAX_VALUE), "Too many calls.");
        next.set(
                batches ->
                        batches.stream()
                                .<BatchResult>map(
                                        batch ->
                                                new BatchResult.NotWritten(
                                                        batch.id(), null, endless))
                                .toList());
        final CommandGroup save = movingAll("Backlog");
        runner.submit(save);

        clock.pass(Duration.ofDays(1));
        runner.resumeDue();

        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void anUnforeseenFailureIsKeptWithItsClassAndNoneOfItsWordsReachTheWindow() throws Exception {
        // Harm: a fault nobody can look into, or one that tells the window a path or a token.
        next.set(
                batches -> {
                    throw new IllegalStateException("/home/someone/secret-token");
                });
        final CommandGroup save = moving(new Writes(Map.of(id(0), "Backlog"), Map.of()));
        runner.submit(save);

        assertThat(outbox.told(save.id()).getFirst().thrown()).isEqualTo("IllegalStateException");
        assertThat(Files.readString(directory.resolve(CommandOutbox.FILE)))
                .doesNotContain("secret-token");
        assertThat(String.valueOf(state(save).reason())).doesNotContain("secret", "/home");
        assertThat(held().getFirst().commands().getFirst().failure())
                .as("the kind of the failure, so the person can tell which")
                .isEqualTo("IllegalStateException");
    }

    @Test
    void anUnforeseenFailureIsLoggedOnceWithTheSaveItsClassAndItsWords() {
        // Harm: a fault that stopped a save cannot be found in the log, or fills it.
        final Logger logger = (Logger) LoggerFactory.getLogger(CommandRunner.class);
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        next.set(
                batches -> {
                    throw new IllegalStateException("A rule broke.");
                });
        final CommandGroup save = movingAll("Backlog");
        try {
            runner.submit(save);
        } finally {
            logger.detachAppender(lines);
        }

        assertThat(lines.list)
                .filteredOn(line -> line.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(
                        line ->
                                assertThat(line.getFormattedMessage())
                                        .contains(
                                                save.id(),
                                                "IllegalStateException",
                                                "A rule broke.",
                                                "SaveEndingsTest"));
    }

    private static Issue blocked(final String id, final String version, final List<String> by) {
        return new Issue(
                id,
                "example-project",
                "Issue " + id,
                "Idea",
                null,
                by,
                null,
                null,
                "",
                org.fuin.porelo.planner.store.Worker.AGENT,
                org.fuin.porelo.planner.store.Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of(),
                Version.of(version),
                List.of());
    }

    private Board showing(final Issue... issues) {
        return new Board(new Revision("r2"), store.board().workflow(), List.of(), List.of(issues));
    }

    /** Holds a save that ended issue 1 and could not take it from the blockers of issue 2. */
    private CommandGroup blockersHeld() {
        final CommandGroup save =
                new CommandGroup(
                        "5c2c4a8e-0000-4000-8000-000000000002",
                        List.of(
                                new Command.Write(
                                        "5c2c4a8e-0000-4000-8000-000000000002/0",
                                        id(0),
                                        new Writes(Map.of(id(0), "Finished"), Map.of()),
                                        Basis.of(store.board()),
                                        Recheck.none()),
                                new Command.SetBlockers(
                                        "5c2c4a8e-0000-4000-8000-000000000002/1",
                                        id(1),
                                        List.of(),
                                        new Basis(Map.of(id(1), Version.of("v1"))),
                                        Recheck.none())));
        outbox.enqueue(save);
        outbox.begin("5c2c4a8e-0000-4000-8000-000000000002/0");
        outbox.done("5c2c4a8e-0000-4000-8000-000000000002/0");
        outbox.begin("5c2c4a8e-0000-4000-8000-000000000002/1");
        outbox.refused(
                "5c2c4a8e-0000-4000-8000-000000000002/1",
                new StoreException.Changed(List.of(id(1))),
                false,
                null);
        return save;
    }

    private int settled(final Board board) {
        clock.pass(Duration.ofSeconds(1));
        return HeldSettling.settle(
                "alpha",
                new OutboxHeldSaves(outbox, runner),
                board,
                Optional.of(clock.instant()),
                clock);
    }

    @Test
    void aHeldChangeOfBlockersThatALaterMoveMadeNeedlessLeavesAndTheNewerBlockerStays() {
        // Harm: a save the person can only drop, or one that takes a blocker set since away.
        final CommandGroup save = blockersHeld();

        assertThat(settled(showing(blocked(id(1), "v2", List.of(id(0), id(2))))))
                .as("the blocker it takes away still stands")
                .isZero();
        assertThat(settled(showing(blocked(id(1), "v3", List.of(id(2))))))
                .as("taken away by a later move, another set since")
                .isEqualTo(1);

        assertThat(outbox.pending()).isEmpty();
        assertThat(state(save).note()).isEqualTo(HeldSavesService.NOT_NEEDED);
        assertThat(writes).as("the newer blocker is not written over").isZero();
    }

    @Test
    void aHeldChangeOfBlockersTheBoardAlreadyShowsLeaves() {
        // Harm: a save with nothing left to write kept for a decision.
        blockersHeld();

        assertThat(settled(showing(blocked(id(1), "v1", List.of())))).isEqualTo(1);
        assertThat(outbox.pending()).isEmpty();
    }

    /** A create of an issue in a state, as the window's call hands it to the queue. */
    private CommandGroups.Written created() {
        return CommandGroups.one(
                runner,
                store,
                id ->
                        new Command.CreateIssue(
                                id,
                                new NewIssue(
                                        "example-project",
                                        "The new issue",
                                        "It must be true.",
                                        null,
                                        org.fuin.porelo.planner.store.Worker.AGENT,
                                        null,
                                        null,
                                        null,
                                        "Backlog",
                                        List.of(),
                                        null,
                                        Map.of()),
                                Basis.none(),
                                Recheck.none()));
    }

    @Test
    void anIssueTheTrackerMadeAndDidNotFinishIsAnsweredAsMadeAndNeverMadeTwice() {
        // Harm: an issue that stands answered as a failure, so the caller makes it again.
        next.set(
                batches -> {
                    final Batch batch = batches.getFirst();
                    final BatchResult.Written made =
                            (BatchResult.Written)
                                    memory.execute(
                                                    List.of(
                                                            new Batch(
                                                                    batch.id(),
                                                                    batch.commands()
                                                                            .subList(0, 1))),
                                                    WAIT)
                                            .getFirst();
                    final List<CommandResult> results = new ArrayList<>(made.commands());
                    for (int at = 1; at < batch.commands().size(); at++) {
                        results.add(
                                at == 1
                                        ? new CommandResult.Failed(
                                                batch.commands().get(at).id(), LIMITED)
                                        : new CommandResult.NotSent(batch.commands().get(at).id()));
                    }
                    final List<BatchResult> answer = new ArrayList<>();
                    answer.add(
                            new BatchResult.Written(
                                    batch.id(),
                                    results,
                                    made.created(),
                                    made.comments(),
                                    made.issues()));
                    batches.stream()
                            .skip(1)
                            .forEach(
                                    rest ->
                                            answer.add(
                                                    new BatchResult.NotWritten(
                                                            rest.id(), null, LIMITED)));
                    return answer;
                });

        final CommandGroups.Written written = created();

        assertThat(written.made().item()).startsWith("example-project#");
        assertThat(written.afterCreate(store)).as("a board to answer with").isNotNull();
        clock.pass(WAIT);
        runner.resumeDue();
        assertThat(memory.refs().stream().map(memory::copyOf))
                .as("the issues of that title at the tracker")
                .filteredOn(entry -> entry.title.equals("The new issue"))
                .hasSize(1);
        assertThat(outbox.pending()).as("what is missing of it is kept, not forgotten").hasSize(1);
    }

    private static final String SAVE = "5c2c4a8e-0000-4000-8000-00000000000a";

    /** Each kind of command a save of the window writes items with. */
    enum Kind {
        MOVE,
        CLOSE_WITH_REASON,
        TITLE,
        ATTACH,
        REMOVE_ATTACHMENT,
        BLOCKERS,
        COMMENT,
        CREATE_ISSUE,
        CREATE_IDEA
    }

    private static final String ATTACHED =
            "- a.mp4 (1.2 MB)\n\n  [a.mp4](https://files.example.org/a/1)";

    /** A change of the first issue's attachments, judged on the board given. */
    private Command.SetText attachment(
            final String id, final Board seen, final AttachmentEdit edit) {
        return new Command.SetText(
                id,
                id(0),
                org.fuin.porelo.planner.store.TextEdit.of(
                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE, edit),
                Basis.of(seen),
                Recheck.none());
    }

    private long attached(final String entry) {
        final String body = memory.copyOf(refs.get(0)).body;
        return (body.length() - body.replace(entry, "").length()) / entry.length();
    }

    private CommandGroup one(final Kind kind) {
        if (kind == Kind.REMOVE_ATTACHMENT) {
            // Two equal entries: a removal written twice would take both.
            memory.asPerson(
                    refs.get(0),
                    entry ->
                            entry.body =
                                    "Covers it.\n\n## Attachments\n\n"
                                            + ATTACHED
                                            + "\n"
                                            + ATTACHED
                                            + "\n");
            store.refresh();
        }
        final Basis seen = Basis.of(store.board());
        final String first = SAVE + "/0";
        final Command command =
                switch (kind) {
                    case MOVE ->
                            new Command.Write(
                                    first,
                                    id(0),
                                    new Writes(Map.of(id(0), "Backlog"), Map.of()),
                                    seen,
                                    Recheck.none());
                    case CLOSE_WITH_REASON ->
                            new Command.Write(
                                    first,
                                    id(0),
                                    new Writes(
                                            Map.of(id(0), "Rejected"),
                                            Map.of(),
                                            Map.of(),
                                            Map.of(),
                                            Map.of(id(0), new Writes.Reason("Rejected", "A twin")),
                                            Map.of()),
                                    seen,
                                    Recheck.none());
                    case TITLE ->
                            new Command.SetText(
                                    first,
                                    id(0),
                                    new org.fuin.porelo.planner.store.TextEdit(
                                            org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                            "A new title",
                                            Map.of(),
                                            java.util.Set.of()),
                                    seen,
                                    Recheck.none());
                    case ATTACH ->
                            attachment(
                                    first,
                                    store.board(),
                                    new AttachmentEdit.Add(
                                            "https://files.example.org/a/1", ATTACHED));
                    case REMOVE_ATTACHMENT ->
                            attachment(
                                    first,
                                    store.board(),
                                    new AttachmentEdit.Remove(
                                            "https://files.example.org/a/1", ATTACHED, 1));
                    case BLOCKERS ->
                            new Command.SetBlockers(
                                    first, id(0), List.of(id(1)), seen, Recheck.none());
                    case COMMENT -> new Command.Comment(first, id(0), "The saved note");
                    case CREATE_ISSUE -> newIssue(first);
                    case CREATE_IDEA ->
                            new Command.CreateIdea(
                                    first,
                                    new org.fuin.porelo.planner.store.NewIdea(
                                            "The new idea",
                                            "It helps.",
                                            "It is seen.",
                                            "Medium",
                                            List.of()),
                                    Basis.none(),
                                    Recheck.none());
                };
        return new CommandGroup(SAVE, List.of(command)).from("window-1");
    }

    private static Command.CreateIssue newIssue(final String id) {
        return new Command.CreateIssue(
                id,
                new NewIssue("example-project", "The new issue", "It must be true.", null),
                Basis.none(),
                Recheck.none());
    }

    /** How often what a command writes stands at the tracker. */
    private long stands(final Kind kind) {
        final MemoryTracker.Entry first = memory.copyOf(refs.get(0));
        return switch (kind) {
            case MOVE -> "Backlog".equals(first.column) ? 1 : 0;
            case CLOSE_WITH_REASON ->
                    "Rejected".equals(first.column)
                            ? comments().stream().filter(text -> text.contains("A twin")).count()
                            : 0;
            case TITLE -> first.title.equals("A new title") ? 1 : 0;
            case ATTACH -> attached(ATTACHED);
            case REMOVE_ATTACHMENT -> 2 - attached(ATTACHED);
            case BLOCKERS ->
                    store.refresh().issue(id(0)).orElseThrow().blockedBy().equals(List.of(id(1)))
                            ? 1
                            : 0;
            case COMMENT ->
                    comments().stream().filter(text -> text.contains("The saved note")).count();
            case CREATE_ISSUE -> titled("The new issue");
            case CREATE_IDEA -> titled("The new idea");
        };
    }

    private long titled(final String title) {
        return memory.refs().stream()
                .map(memory::copyOf)
                .filter(entry -> entry.title.equals(title))
                .count();
    }

    /** Has the planner judge its held saves on a fresh board once the wait passed. */
    private void judgedAgain() {
        clock.pass(runner.untoldWait().plusSeconds(1));
        final Board board = store.refresh();
        final Optional<java.time.Instant> read = Optional.of(clock.instant());
        final HeldSaves saves = new OutboxHeldSaves(outbox, runner);
        HeldSettling.settle("alpha", saves, board, read, clock);
        HeldSettling.resend(
                "alpha",
                saves,
                board,
                read,
                clock,
                (group, tried, judged) -> saves.resendUntold(group.id(), tried, judged));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "MOVE,true",
        "MOVE,false",
        "CLOSE_WITH_REASON,true",
        "CLOSE_WITH_REASON,false",
        "TITLE,true",
        "TITLE,false",
        "ATTACH,true",
        "REMOVE_ATTACHMENT,true",
        "REMOVE_ATTACHMENT,false",
        "BLOCKERS,true",
        "BLOCKERS,false",
        "COMMENT,true",
        "COMMENT,false",
        "CREATE_ISSUE,true",
        "CREATE_ISSUE,false",
        "CREATE_IDEA,true",
        "CREATE_IDEA,false"
    })
    void aSaveWhoseAnswerWasLostStandsOnceAndIsToldSaved(final Kind kind, final boolean written) {
        // Harm: a save whose answer was lost waits for a person for good, is lost, or is written a
        // second time.
        if (written) {
            losesTheAnswer(0);
        } else {
            losesTheAnswer();
        }
        final CommandGroup save = one(kind);
        runner.submit(save);
        assertThat(stands(kind)).as("before any look").isEqualTo(written ? 1 : 0);

        judgedAgain();
        judgedAgain();

        assertThat(stands(kind)).as("written once").isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).as("nobody is asked").isEmpty();
        restart();
        assertThat(state(save).state()).as("after a restart").isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void aLostAttachTheBoardShowsMissingIsLeftToThePerson() {
        // Harm: the person attaches the file anew as told, and the planner's own resend of the
        // first one writes it a second time.
        losesTheAnswer();
        final CommandGroup save = one(Kind.ATTACH);
        runner.submit(save);

        judgedAgain();
        judgedAgain();

        assertThat(stands(Kind.ATTACH)).as("never sent again on its own").isZero();
        final HeldSaves saves = new OutboxHeldSaves(outbox, runner);
        assertThat(
                        HeldSaveLines.answers(
                                "alpha", saves, store.board(), Optional.of(clock.instant())))
                .as("held for the person, no longer told as being looked up")
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.ending()).isEqualTo(SaveEnding.HELD);
                            assertThat(held.reason()).contains("cannot tell");
                        });
        final CommandOutbox.Group group = saves.groups().getFirst();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                saves.resendUntold(
                                        group.id(),
                                        group.tries().getLast().at(),
                                        UnknownOutcomes.Judgment.held(
                                                UnknownOutcomes.Cause.UNSURE)))
                .as("nor does the runner take it from another caller")
                .isInstanceOf(IllegalStateException.class);
        assertThat(stands(Kind.ATTACH)).isZero();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "COMMENT,true",
        "COMMENT,false",
        "CREATE_ISSUE,true",
        "CREATE_ISSUE,false"
    })
    void aStopBetweenTheSendAndTheAnswerLeavesTheSaveStandingOnce(
            final Kind kind, final boolean written) {
        // Harm: a planner that dies while its call is out loses the save, or makes it twice after
        // the restart.
        next.set(
                batches -> {
                    if (written) {
                        memory.execute(batches, WAIT);
                    }
                    throw new StopHere();
                });
        final CommandGroup save = one(kind);
        runner.submit(save);
        restart();
        runner.resume(outbox.waiting());

        judgedAgain();
        judgedAgain();

        assertThat(stands(kind)).as("written once").isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).isEmpty();
    }

    /** Stands for the end of the planner's process. */
    private static final class StopHere extends Error {
        private static final long serialVersionUID = 1L;
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Kind.class)
    void aStopBeforeTheSendOrAfterTheAnswerLeavesTheSaveStandingOnce(final Kind kind) {
        // Harm: a save taken but not sent is lost by a restart, or one answered is sent again.
        final CommandGroup save = one(kind);
        outbox.enqueue(save);
        restart();
        runner.resume(outbox.waiting());
        assertThat(stands(kind)).as("sent after the restart").isEqualTo(1);

        restart();
        runner.resume(outbox.waiting());
        judgedAgain();

        assertThat(stands(kind)).as("never sent again").isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void anAttachBegunBeforeAStopIsLeftToThePerson() {
        // Harm: whether it was sent is not known, so the planner's resend writes the file a second
        // time beside the one the person attached anew.
        final CommandGroup save = one(Kind.ATTACH);
        outbox.enqueue(save);
        outbox.begin(save.commands().getFirst().id());
        restart();
        runner.resume(outbox.waiting());
        judgedAgain();
        judgedAgain();

        assertThat(stands(Kind.ATTACH)).as("never sent on its own").isZero();
        assertThat(outbox.pending()).as("held for the person").hasSize(1);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = Kind.class,
            mode = org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE,
            names = "ATTACH")
    void aStopAfterTheBeginAndBeforeTheSendLeavesTheSaveStandingOnce(final Kind kind) {
        // Harm: a save marked begun and never sent waits for a person, or is lost.
        final CommandGroup save = one(kind);
        outbox.enqueue(save);
        outbox.begin(save.commands().getFirst().id());
        restart();
        runner.resume(outbox.waiting());
        judgedAgain();
        judgedAgain();

        assertThat(stands(kind)).isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).isEmpty();
    }

    @Test
    void aSaveOfSeveralCommandsWhoseAnswerWasLostIsSettledWithoutAPerson() {
        // Harm: one lost answer over a save of three items leaves all three to the person.
        losesTheAnswer(0, 1);
        final CommandGroup save =
                new CommandGroup(
                                SAVE,
                                List.of(
                                        newIssue(SAVE + "/0"),
                                        new Command.Comment(SAVE + "/1", id(0), "The saved note"),
                                        new Command.Write(
                                                SAVE + "/2",
                                                id(1),
                                                new Writes(Map.of(id(1), "Backlog"), Map.of()),
                                                new Basis(
                                                        Map.of(
                                                                id(1),
                                                                store.board()
                                                                        .issue(id(1))
                                                                        .orElseThrow()
                                                                        .version())),
                                                Recheck.none())))
                        .from("window-1");
        runner.submit(save);

        judgedAgain();
        judgedAgain();

        assertThat(stands(Kind.CREATE_ISSUE)).isEqualTo(1);
        assertThat(stands(Kind.COMMENT)).isEqualTo(1);
        assertThat(column(1)).isEqualTo("Backlog");
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theSameWordsWrittenLongBeforeAreNoPartOfALostComment(final boolean written) {
        // Harm: a comment lost on an issue that had the same words days ago is taken as written, or
        // held for a person though it can be told apart.
        memory.execute(
                List.of(
                        new Batch(
                                new org.fuin.porelo.issues.api.model.BatchId("earlier"),
                                List.of(
                                        new org.fuin.porelo.issues.api.command.Command.AddComment(
                                                new org.fuin.porelo.issues.api.model.CommandId(
                                                        "earlier/0"),
                                                refs.get(0),
                                                "The saved note")))),
                WAIT);
        clock.pass(Duration.ofDays(2));
        store.refresh();
        if (written) {
            losesTheAnswer(0);
        } else {
            losesTheAnswer();
        }
        final CommandGroup save = one(Kind.COMMENT);
        runner.submit(save);

        judgedAgain();
        judgedAgain();

        assertThat(stands(Kind.COMMENT)).as("the old one and this one").isEqualTo(2);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).isEmpty();
    }

    @Test
    void aSaveIsNeverJudgedBeforeItsCallCouldEnd() {
        // Harm: a call still under way at the adapter judged as not written, so the save is sent a
        // second time beside it.
        losesTheAnswer();
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        outbox.untoldWaits(UnknownOutcomes.wait(Duration.ofSeconds(90).multipliedBy(5)));
        runner.submit(save);

        clock.pass(Duration.ofSeconds(90).plus(UnknownOutcomes.LAG).plusSeconds(1));
        final Board board = store.refresh();
        final HeldSaves saves = new OutboxHeldSaves(outbox, runner);
        assertThat(
                        HeldSettling.resend(
                                "alpha",
                                saves,
                                board,
                                Optional.of(clock.instant()),
                                clock,
                                (group, tried, judged) ->
                                        saves.resendUntold(group.id(), tried, judged)))
                .as("the limits are raised five times")
                .isZero();
        assertThat(writes).isEqualTo(1);

        judgedAgain();
        assertThat(writes).isEqualTo(2);
        assertThat(stands(Kind.CREATE_ISSUE)).isEqualTo(1);
    }

    @Test
    void anIssueFoundWithoutItsPlaceGetsOnlyWhatIsMissing() {
        // Harm: an issue the lost call made without its place on the board is made a second time,
        // or stays off the board.
        next.set(
                batches -> {
                    final Batch batch = batches.getFirst();
                    memory.execute(
                            List.of(new Batch(batch.id(), batch.commands().subList(0, 1))), WAIT);
                    throw new org.fuin.porelo.issues.api.TrackerException(
                            new Failure.Unreachable("The line broke."));
                });
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        runner.submit(save);

        judgedAgain();
        judgedAgain();

        assertThat(titled("The new issue")).isEqualTo(1);
        final MemoryTracker.Entry made =
                memory.refs().stream()
                        .map(memory::copyOf)
                        .filter(entry -> entry.title.equals("The new issue"))
                        .findFirst()
                        .orElseThrow();
        assertThat(made.column).as("its place on the board").isNotNull();
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void theBeginOfACreateCutOffTwiceStaysTheFirstOnesAlsoAfterARestart() {
        // Harm: an issue made by the first of two tries the limit cut off passes for an older one
        // of a person's, and is made a second time.
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        final String create = save.commands().getFirst().id();
        outbox.enqueue(save);
        assertThat(outbox.since(create)).as("never sent").isNull();
        final java.time.Instant first = clock.instant();
        outbox.begin(create);
        assertThat(outbox.since(create)).as("its first try").isNull();
        for (int at = 0; at < 2; at++) {
            clock.pass(Duration.ofMinutes(1));
            outbox.waitFor(List.of(create), WAIT, java.util.Set.of(create));
            restart();
            assertThat(outbox.since(create)).as("waiting").isEqualTo(first);
            clock.pass(WAIT);
            outbox.begin(create);
            assertThat(outbox.since(create)).as("sent again").isEqualTo(first);
        }
    }

    @Test
    void anIssueOfALostCreateWhoseTextAPersonEditedIsNotMadeAgain() {
        // Harm: a person edits the new issue's text before the look, and the issue stands twice.
        losesTheAnswer(0);
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        runner.submit(save);
        final IssueRef made =
                memory.refs().stream()
                        .filter(ref -> memory.copyOf(ref).title.equals("The new issue"))
                        .findFirst()
                        .orElseThrow();
        memory.asPerson(made, entry -> entry.body = "The person's words.");

        judgedAgain();
        judgedAgain();

        assertThat(titled("The new issue")).isEqualTo(1);
        assertThat(outbox.pending()).as("the person decides").hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIssueCutOffByTheLimitAndMovedOnByAPersonIsFinishedOnceAndKeepsItsState(
            final boolean restarted) {
        // Harm: the rest of a create the tracker limited makes the issue a second time, or sets a
        // person's state back.
        next.set(
                batches -> {
                    final Batch batch = batches.getFirst();
                    final BatchResult.Written made =
                            (BatchResult.Written)
                                    memory.execute(
                                                    List.of(
                                                            new Batch(
                                                                    batch.id(),
                                                                    batch.commands()
                                                                            .subList(0, 3))),
                                                    WAIT)
                                            .getFirst();
                    final List<CommandResult> results = new ArrayList<>(made.commands());
                    for (int at = 3; at < batch.commands().size(); at++) {
                        results.add(
                                at == 3
                                        ? new CommandResult.Failed(
                                                batch.commands().get(at).id(), LIMITED)
                                        : new CommandResult.NotSent(batch.commands().get(at).id()));
                    }
                    return List.of(
                            new BatchResult.Written(
                                    batch.id(),
                                    results,
                                    made.created(),
                                    made.comments(),
                                    made.issues()));
                });
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        runner.submit(save);
        final IssueRef made =
                memory.refs().stream()
                        .filter(ref -> memory.copyOf(ref).title.equals("The new issue"))
                        .findFirst()
                        .orElseThrow();
        memory.asPerson(made, entry -> entry.column = "Building");
        if (restarted) {
            restart();
            runner.resume(outbox.waiting());
        }
        store.refresh();
        clock.pass(WAIT);
        // The person sends what is missing again; the planner never does so by itself.
        runner.resend(save.id());

        assertThat(titled("The new issue")).isEqualTo(1);
        assertThat(memory.copyOf(made).column).as("the person's state").isEqualTo("Building");
        assertThat(memory.copyOf(made).fields)
                .as("what the limit kept back")
                .containsKey(new org.fuin.porelo.issues.api.model.FieldName("Rank"));
        assertThat(outbox.pending()).isEmpty();
    }

    /** Takes the next write whole, and answers neither it nor a read until it is back. */
    private void losesTheAnswerAndGoesAway() {
        goesAwayAfter(Integer.MAX_VALUE);
    }

    /** Takes the first steps of each batch of the next write, then answers nothing. */
    private void goesAwayAfter(final int steps) {
        next.set(
                batches -> {
                    final List<BatchResult> results = new ArrayList<>();
                    for (final Batch batch : batches) {
                        final int taken = Math.min(steps, batch.commands().size());
                        if (taken > 0) {
                            memory.execute(
                                    List.of(
                                            new Batch(
                                                    batch.id(),
                                                    batch.commands().subList(0, taken))),
                                    WAIT);
                        }
                        results.add(
                                new BatchResult.Written(
                                        batch.id(),
                                        batch.commands().stream()
                                                .<CommandResult>map(
                                                        each ->
                                                                new CommandResult.Unknown(
                                                                        each.id(),
                                                                        new Failure.Unreachable(
                                                                                "No answer.")))
                                                .toList(),
                                        Map.of(),
                                        Map.of(),
                                        List.of()));
                    }
                    away = true;
                    return results;
                });
    }

    /**
     * Sends a save whose first steps the tracker takes before it goes away: neither the write nor
     * the look right after it is answered. It is back once this returns.
     */
    private void submitAsTheTrackerGoesAway(final CommandGroup save, final int steps) {
        goesAwayAfter(steps);
        runner.submit(save);
        away = false;
        assertThat(outbox.pending()).as("nobody can tell yet").hasSize(1);
    }

    /** The ended saves that moved the first issue, which the plan's events are written from. */
    private List<org.fuin.porelo.planner.store.EndedSave> movesOfTheFirst() {
        return outbox.since(0).saves().stream()
                .filter(each -> each.after().containsKey(id(0)))
                .toList();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "false,false",
        "false,true",
        "true,false",
        "true,true"
    })
    void aMoveThatLandedAsTheTrackerWentAwayIsToldSavedOnceItIsBack(
            final boolean retitled, final boolean restarted) {
        // Harm: a move that stands waits for a person for good, since the tracker answered neither
        // it nor the look right after it.
        final CommandGroup save = one(Kind.MOVE);
        submitAsTheTrackerGoesAway(save, Integer.MAX_VALUE);
        if (retitled) {
            memory.asPerson(refs.get(0), entry -> entry.title = "The person's title");
        }
        if (restarted) {
            restart();
        }

        judgedAgain();
        judgedAgain();

        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).as("nothing in the held saves").isEmpty();
        assertThat(held()).isEmpty();
        assertThat(writes).as("written once").isEqualTo(1);
        assertThat(movesOfTheFirst())
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.before()).containsEntry(id(0), "Idea");
                            assertThat(each.after()).containsEntry(id(0), "Backlog");
                        });
        if (retitled) {
            assertThat(memory.copyOf(refs.get(0)).title).isEqualTo("The person's title");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Building", "Finished", "Rejected"})
    void aMoveThatLandedAsTheTrackerWentAwayAndWasMovedOnByAPersonIsHeld(final String to) {
        // Harm: the planner takes back a person's move, or tells a state saved that stands no more.
        final CommandGroup save = one(Kind.MOVE);
        submitAsTheTrackerGoesAway(save, Integer.MAX_VALUE);
        memory.asPerson(refs.get(0), entry -> entry.column = to);

        judgedAgain();
        judgedAgain();

        assertThat(column(0)).as("the person's state").isEqualTo(to);
        assertThat(writes).as("nothing sent again").isEqualTo(1);
        assertThat(outbox.pending()).as("the person decides").hasSize(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "MOVE,true", "MOVE,false",
        "CLOSE_WITH_REASON,true", "CLOSE_WITH_REASON,false",
        "TITLE,true", "TITLE,false",
        "BLOCKERS,true", "BLOCKERS,false",
        "COMMENT,true", "COMMENT,false",
        "CREATE_ISSUE,true", "CREATE_ISSUE,false",
        "CREATE_IDEA,true", "CREATE_IDEA,false"
    })
    void aSaveSentAsTheTrackerWentAwayStandsOnceAndIsToldSaved(
            final Kind kind, final boolean written) {
        // Harm: a save of any kind waits for a person for good, or is written twice, since the
        // tracker answered neither it nor the look right after it.
        final CommandGroup save = one(kind);
        submitAsTheTrackerGoesAway(save, written ? Integer.MAX_VALUE : 0);

        judgedAgain();
        judgedAgain();

        assertThat(stands(kind)).as("written once").isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(outbox.pending()).as("nobody is asked").isEmpty();
    }

    @Test
    void aTitleAPersonChangedBesideTheSavesOwnLandedMoveIsNotWrittenOver() {
        // Harm: the save's own move hides that a person changed the title since, and the rest of
        // the save is written over it.
        final Basis seen = Basis.of(store.board());
        final CommandGroup save =
                new CommandGroup(
                                SAVE,
                                List.of(
                                        new Command.Write(
                                                SAVE + "/0",
                                                id(0),
                                                new Writes(Map.of(id(0), "Backlog"), Map.of()),
                                                seen,
                                                Recheck.none()),
                                        new Command.SetText(
                                                SAVE + "/1",
                                                id(0),
                                                new org.fuin.porelo.planner.store.TextEdit(
                                                        org.fuin.porelo.planner.store.TextEdit.Kind
                                                                .ISSUE,
                                                        "A new title",
                                                        Map.of(),
                                                        java.util.Set.of()),
                                                seen,
                                                Recheck.none())))
                        .from("window-1");
        submitAsTheTrackerGoesAway(save, 1);
        assertThat(column(0)).as("the save's own move").isEqualTo("Backlog");
        memory.asPerson(refs.get(0), entry -> entry.title = "The person's title");

        judgedAgain();
        judgedAgain();

        assertThat(memory.copyOf(refs.get(0)).title).isEqualTo("The person's title");
        assertThat(outbox.pending()).as("the person decides").hasSize(1);
    }

    /** Takes the next write whole, and answers its first issue as it stood before it. */
    private void answersInTheOldState(final boolean keptOld) {
        next.set(
                batches -> {
                    final MemoryTracker.Entry before = memory.copyOf(refs.get(0));
                    final org.fuin.porelo.issues.api.model.Issue old =
                            memory.read(new View.Issues(refs.get(0)))
                                    .issue(refs.get(0))
                                    .orElseThrow();
                    final List<BatchResult> results =
                            memory.execute(batches, WAIT).stream()
                                    .map(BatchResult.Written.class::cast)
                                    .<BatchResult>map(
                                            each ->
                                                    new BatchResult.Written(
                                                            each.batch(),
                                                            each.commands(),
                                                            each.created(),
                                                            each.comments(),
                                                            List.of(old)))
                                    .toList();
                    if (keptOld) {
                        memory.asPerson(refs.get(0), entry -> entry.column = before.column);
                    }
                    return results;
                });
    }

    @Test
    void aMoveTheAnswerShowsInTheOldStateIsReadByNameAndToldSaved() {
        // Harm: the board shows the old state beside a save told as saved.
        answersInTheOldState(false);
        final CommandGroup save = one(Kind.MOVE);

        assertThat(runner.submit(save)).isInstanceOf(CommandOutcome.Done.class);

        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(store.board().issue(id(0)).orElseThrow().state()).isEqualTo("Backlog");
    }

    @Test
    void aMoveTheTrackerTookAndDoesNotShowIsNeverToldSavedAndIsSentOnceMore() {
        // Harm: a move told as saved that the tracker never shows.
        answersInTheOldState(true);
        final CommandGroup save = one(Kind.MOVE);

        assertThat(runner.submit(save)).isNotInstanceOf(CommandOutcome.Done.class);
        assertThat(state(save).state()).isNotEqualTo(SaveState.StateWords.SAVED);

        judgedAgain();
        judgedAgain();

        assertThat(writes).as("sent once more").isEqualTo(2);
        assertThat(column(0)).isEqualTo("Backlog");
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void aMoveWrittenInPartBeforeTheTrackersLimitIsToldSavingAndItsRestIsSentOnce() {
        // Harm: a save of one move whose reason stands already told as not begun, so it is dropped
        // as one nothing was written of; or its reason posted a second time with the rest.
        next.set(
                batches -> {
                    final Batch batch = batches.getFirst();
                    final List<org.fuin.porelo.issues.api.command.Command> steps = batch.commands();
                    assertThat(steps).as("a move of several steps").hasSizeGreaterThan(1);
                    memory.execute(List.of(new Batch(batch.id(), steps.subList(0, 1))), WAIT);
                    final List<CommandResult> results = new ArrayList<>();
                    results.add(new CommandResult.Done(steps.get(0).id()));
                    results.add(new CommandResult.Failed(steps.get(1).id(), LIMITED));
                    steps.subList(2, steps.size())
                            .forEach(step -> results.add(new CommandResult.NotSent(step.id())));
                    return List.of(
                            new BatchResult.Written(
                                    batch.id(), results, Map.of(), Map.of(), List.of()));
                });
        final CommandGroup save = one(Kind.CLOSE_WITH_REASON);

        runner.submit(save);

        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVING);
        restart();
        assertThat(state(save).state())
                .as("after a restart")
                .isEqualTo(SaveState.StateWords.SAVING);
        clock.pass(WAIT);
        runner.resumeDue();
        assertThat(stands(Kind.CLOSE_WITH_REASON)).as("closed with its reason once").isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.SAVED);
    }

    @Test
    void aRejectionToldSavedStandsAndSentAgainWritesNothingTwice() {
        // Harm: a rejection told as saved that left the issue open or where it was; or one sent
        // again that posts its reason a second time.
        runner.submit(one(Kind.CLOSE_WITH_REASON));

        assertThat(memory.copyOf(refs.get(0)).open).isFalse();
        assertThat(column(0)).isEqualTo("Rejected");
        assertThat(store.board().issue(id(0)).orElseThrow().state()).isEqualTo("Rejected");

        // Somebody reopens it: the state is missing, the reason stands.
        memory.asPerson(refs.get(0), entry -> entry.column = "Backlog");
        store.refresh();
        final Command first = one(Kind.CLOSE_WITH_REASON).commands().getFirst();
        final CommandGroup again =
                new CommandGroup("7a000000-0000-4000-8000-00000000000b", List.of(first))
                        .from("window-1");

        assertThat(runner.submit(again)).isInstanceOf(CommandOutcome.Done.class);

        assertThat(stands(Kind.CLOSE_WITH_REASON))
                .as("the state, and the reason once")
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Backlog", "Finished"})
    void anIssueClosedUnderAnOpenStateTakesTheMoveThatSetsItRight(final String to) {
        // Harm: an issue somebody closed on the tracker stays at odds with its state, because the
        // move that sets it right is dropped as no change or leaves it as it was.
        memory.asPerson(
                refs.get(1),
                entry -> {
                    entry.column = "Backlog";
                    entry.open = false;
                });
        final Board board = store.refresh();
        assertThat(board.issue(id(1)).orElseThrow().warnings())
                .contains(org.fuin.porelo.planner.store.Warning.closedUnderOpenState());
        final org.fuin.porelo.planner.core.Moves.Planned planned =
                org.fuin.porelo.planner.core.Moves.check(
                        board,
                        List.of(
                                new org.fuin.porelo.planner.core.Moves.Move(
                                        false, id(1), to, null)));
        assertThat(planned.issues()).as("the move is offered").containsEntry(id(1), to);

        final CommandOutcome outcome =
                runner.submit(moving(new Writes(planned.issues(), planned.stories())));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(column(1)).isEqualTo(to);
        assertThat(memory.copyOf(refs.get(1)).open).isEqualTo(to.equals("Backlog"));
        assertThat(store.refresh().issue(id(1)).orElseThrow().warnings())
                .doesNotContain(org.fuin.porelo.planner.store.Warning.closedUnderOpenState());
    }

    @Test
    void whatTheTrackersSideLookedUpToTheEndIsNeverSentAgainByItself() {
        // Harm: a write the adapter could not rule out is sent a second time.
        next.set(
                batches ->
                        batches.stream()
                                .<BatchResult>map(
                                        batch ->
                                                new BatchResult.Written(
                                                        batch.id(),
                                                        batch.commands().stream()
                                                                .<CommandResult>map(
                                                                        each ->
                                                                                new CommandResult
                                                                                        .Unknown(
                                                                                        each.id(),
                                                                                        new Failure
                                                                                                .Unreachable(
                                                                                                "No answer."),
                                                                                        true,
                                                                                        List.of(
                                                                                                "example-project#77")))
                                                                .toList(),
                                                        Map.of(),
                                                        Map.of(),
                                                        List.of()))
                                .toList());
        final CommandGroup save = one(Kind.CREATE_ISSUE);
        runner.submit(save);

        judgedAgain();
        judgedAgain();

        assertThat(writes).isEqualTo(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(outbox.tries(save.id()).getFirst().matches())
                .as("named for the person")
                .containsExactly("example-project#77");
        assertThat(state(save).ending()).isEqualTo(SaveEnding.HELD);
        assertThat(held().getFirst().matches()).containsExactly("example-project#77");
    }

    /** A task's save that moves the first issue. */
    private CommandGroup byATask() {
        return new CommandGroup(SAVE, one(Kind.MOVE).commands()).by("task:walk357:coord");
    }

    /** The comments that name the task. */
    private List<String> named() {
        return comments().stream().filter(text -> text.contains("task:walk357:coord")).toList();
    }

    @Test
    void aCommentNamingATaskTheTrackerLimitedIsWrittenLaterAndOnce() {
        // Harm: a task's change that reads as the person's own, because the comment naming the
        // task met the tracker's limit and was given up.
        next.set(
                batches -> {
                    final List<BatchResult> results = memory.execute(batches, WAIT);
                    next.set(
                            comment -> {
                                throw new org.fuin.porelo.issues.api.TrackerException(LIMITED);
                            });
                    return results;
                });
        assertThat(runner.submit(byATask())).isInstanceOf(CommandOutcome.Done.class);
        runner.resume(outbox.waiting());
        assertThat(named()).as("limited").isEmpty();

        restart();
        clock.pass(WAIT.plusSeconds(1));
        runner.resumeDue();
        restart();
        runner.resume(outbox.waiting());

        assertThat(named()).hasSize(1);
        assertThat(named().getFirst()).contains("moved this from Idea to Backlog");
        assertThat(outbox.pending()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCommentNamingATaskCutOffByAStopStandsOnce(final boolean taken) {
        // Harm: a stop while the comment is written loses it, or the next start writes it twice.
        next.set(
                batches -> {
                    final List<BatchResult> results = memory.execute(batches, WAIT);
                    next.set(
                            comment -> {
                                if (taken) {
                                    memory.execute(comment, WAIT);
                                }
                                throw new StackOverflowError();
                            });
                    return results;
                });
        try {
            runner.submit(byATask());
            runner.resume(outbox.waiting());
        } catch (final StackOverflowError stopped) {
            // The planner dies here.
        }

        restart();
        runner.resume(outbox.waiting());
        judgedAgain();
        judgedAgain();

        assertThat(named()).hasSize(1);
        assertThat(outbox.pending()).isEmpty();
    }
}
