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
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.app.answers.SaveState;
import org.fuin.porelo.planner.core.WorkRefusal;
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

    private static final CommandRunner.Around NO_LOCK = (left, write) -> write.run();

    private static final Duration WAIT = Duration.ofMinutes(2);

    private static final Failure LIMITED = new Failure.RateLimited(WAIT, "Too many calls.");

    private final MemoryTracker memory =
            new MemoryTracker(STATES, new ScopeRef(FORGE + "/example-org/example-project"));

    private final List<IssueRef> refs = new ArrayList<>();

    /** What the tracker does of the next write instead of taking it whole, once. */
    private final AtomicReference<@Nullable Function<List<Batch>, List<BatchResult>>> next =
            new AtomicReference<>();

    /** How many writes the tracker was sent. */
    private int writes;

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
                        "7",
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
                                instance -> null,
                                Duration.ofSeconds(2))
                        .labelling(Runnable::run)
                        .open(project, () -> project);
        store.board();
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        final Projects projects = new Projects((name, repository, branch) -> store, records);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new HeldSavesService(
                        projects,
                        changes,
                        name -> new OutboxHeldSaves(outbox, runner, HeldSaves.NO_RUNS));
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
        return CommandGroups.of(written, Basis.of(board), Recheck.none(), board, Map.of());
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
    void aSaveTheTrackerTakesEndsSavedWithWhatItWroteAlsoAfterARestart() {
        // Harm: a save that stands told as unknown after a restart, so it is made again.
        final CommandGroup save = movingAll("Backlog");

        assertThat(runner.submit(save)).isInstanceOf(CommandOutcome.Done.class);
        for (int start = 0; start < 2; start++) {
            final SaveState ended = state(save);
            assertThat(ended.state()).isEqualTo(SaveState.StateEnum.SAVED);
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
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.HELD);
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
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVING);
        restart();
        assertThat(state(save).state()).as("after a restart").isEqualTo(SaveState.StateEnum.SAVING);
        runner.resumeDue(NO_LOCK);
        assertThat(writes).as("not sent before the wait").isEqualTo(1);

        clock.pass(WAIT);
        runner.resumeDue(NO_LOCK);

        assertThat(writes).as("sent once more").isEqualTo(2);
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
        runner.resumeDue(NO_LOCK);
        runner.resumeDue(NO_LOCK);

        assertThat(state(close).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
            assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
                        new OutboxHeldSaves(outbox, runner, HeldSaves.NO_RUNS),
                        store.board(),
                        Optional.of(clock.instant()),
                        clock);

        assertThat(left).isEqualTo(1);
        assertThat(outbox.pending()).isEmpty();
        restart();
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
    }

    @Test
    void theMovesASaveOfStagesStoppedOnAreToldAfterARestart() {
        // Harm: a save that stopped part way told as never taken once the planner was restarted.
        new OutboxHeldSaves(outbox, runner, HeldSaves.NO_RUNS)
                .wroteOnCall(
                        "5c2c4a8e-0000-4000-8000-000000000001",
                        "r3",
                        List.of(id(0), "example-project#90"),
                        new org.fuin.porelo.planner.core.work.SaveFailure(
                                "Changed", id(1), List.of()));
        restart();

        final SaveState told = service.state("alpha", "5c2c4a8e-0000-4000-8000-000000000001");
        assertThat(told.state()).isEqualTo(SaveState.StateEnum.HELD);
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
            new OutboxHeldSaves(outbox, runner, HeldSaves.NO_RUNS)
                    .wroteOnCall(
                            save,
                            "r3",
                            List.of(id(0)),
                            org.fuin.porelo.planner.core.work.SaveFailure.of(refusal));
            try {
                restart();
                final SaveState told = service.state("alpha", save);
                each.assertThat(told.state()).as(kind).isEqualTo(SaveState.StateEnum.HELD);
                each.assertThat(told.reason()).as(kind).isNotBlank();
                each.assertThat(told.items()).as(kind).containsExactly(id(0));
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
        runner.resumeDue(NO_LOCK);

        assertThat(column(2)).as("the rest is written").isEqualTo("Backlog");
        assertThat(outbox.pending()).as("nothing is held").isEmpty();
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.HELD);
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
        runner.resume(outbox.waiting(), NO_LOCK);
        clock.pass(WAIT);
        runner.resumeDue(NO_LOCK);

        assertThat(column(2)).as("the rest is written").isEqualTo("Backlog");
        assertThat(outbox.pending()).as("still offered to the person").hasSize(1);
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.HELD);
    }

    /** Runs the worker over the groups queued until none may be sent now, then ends it. */
    private void worked() throws InterruptedException {
        final CommandRunner working = runner;
        final Thread worker = Thread.ofPlatform().start(() -> working.work(NO_LOCK));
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
        runner.resumeDue(NO_LOCK);

        final String made =
                memory.refs().stream()
                        .map(memory::copyOf)
                        .filter(entry -> entry.title.equals("The new issue"))
                        .map(entry -> "example-project#" + entry.number)
                        .findFirst()
                        .orElseThrow();
        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
        assertThat(state(save).items()).containsExactly(made, id(0));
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
                                seen,
                                Map.of())
                        .from("window-1");
        final CommandGroup second =
                CommandGroups.of(
                                new Writes(Map.of(id(0), "Building"), Map.of()),
                                Basis.of(seen),
                                Recheck.none(),
                                seen,
                                Map.of())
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
        assertThat(state(second).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
        runner.resumeDue(NO_LOCK);

        assertThat(state(save).state()).isEqualTo(SaveState.StateEnum.SAVED);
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
                new OutboxHeldSaves(outbox, runner, HeldSaves.NO_RUNS),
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
        runner.resumeDue(NO_LOCK);
        assertThat(memory.refs().stream().map(memory::copyOf))
                .as("the issues of that title at the tracker")
                .filteredOn(entry -> entry.title.equals("The new issue"))
                .hasSize(1);
        assertThat(outbox.pending()).as("what is missing of it is kept, not forgotten").hasSize(1);
    }
}
