package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.fuin.porelo.planner.app.answers.EditSaved;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** The resend and the drop of a held save as use cases, over a fake outbox and without HTTP. */
class HeldSavesServiceTest {

    private static final String WINDOW = "11111111-1111-4111-8111-111111111111";

    private static final String QUEUED = "22222222-2222-4222-8222-222222222222";

    private static final String ELSEWHERE = "33333333-3333-4333-8333-333333333333";

    private static final String RUN = "44444444-4444-4444-8444-444444444444";

    private static final CommandOutbox.Source OWN = new CommandOutbox.Source("porelo-store", "");

    private Board current = board("r1");

    private final List<CommandOutbox.Group> kept = new ArrayList<>();

    private final List<String> resent = new ArrayList<>();

    private final List<String> dropped = new ArrayList<>();

    /** The groups kept written, by id. */
    private final Map<String, CommandOutbox.Saved> written = new java.util.HashMap<>();

    /** Whether the project's lock was held at each resend the outbox wrote. */
    private final List<Boolean> locked = new ArrayList<>();

    private final CountDownLatch polls = new CountDownLatch(1);

    private WorkRecord records;

    private Projects projects;

    private ChangesRegistry changes;

    private HeldSavesService service;

    private HeldSaves saves;

    private static Board board(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(new Story("ST1", "A story", "Backlog", "High", null, List.of(), "", null)),
                List.of());
    }

    private static CommandOutbox.Group group(
            final String id,
            final CommandOutbox.State state,
            final boolean earlier,
            final String story) {
        return new CommandOutbox.Group(
                OWN,
                id,
                List.of(
                        new CommandOutbox.Told(
                                id + "/0",
                                "write",
                                "ST1",
                                state,
                                state == CommandOutbox.State.QUEUED
                                        ? null
                                        : new SaveFailure("Changed", "porelo-store", List.of()),
                                List.of(),
                                OutboxStates.entry(
                                                id,
                                                new org.fuin.porelo.planner.store.Command.Write(
                                                        id + "/0",
                                                        "ST1",
                                                        new org.fuin.porelo.planner.store.Writes(
                                                                Map.of(),
                                                                Map.of("ST1", "Finished")),
                                                        org.fuin.porelo.planner.store.Basis.none(),
                                                        org.fuin.porelo.planner.store.Recheck
                                                                .none()),
                                                OWN.repository(),
                                                "",
                                                "")
                                        .changes())),
                earlier,
                story);
    }

    @BeforeEach
    void serve() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }
                };
        saves =
                new HeldSaves() {
                    @Override
                    public List<CommandOutbox.Group> groups() {
                        return List.copyOf(kept);
                    }

                    @Override
                    public CommandOutcome resend(final String group) {
                        locked.add(ProjectLock.held(projects, "alpha"));
                        resent.add(group);
                        kept.removeIf(each -> each.id().equals(group));
                        current = board("r2");
                        return new CommandOutcome.Done(current, Map.of());
                    }

                    @Override
                    public CommandOutcome resendUntold(
                            final String group,
                            final java.time.Instant tried,
                            final UnknownOutcomes.Judgment judged) {
                        return resend(group);
                    }

                    @Override
                    public void drop(final String group) {
                        dropped.add(group);
                        kept.removeIf(each -> each.id().equals(group));
                    }

                    @Override
                    public java.util.Optional<CommandOutbox.Saved> written(final String group) {
                        return java.util.Optional.ofNullable(written.get(group));
                    }

                    @Override
                    public RefusedEventResave runs() {
                        return new RefusedEventResave() {
                            @Override
                            public boolean resavable(final String story, final String group) {
                                return false;
                            }

                            @Override
                            public Board resave(final String story, final String group) {
                                throw new AssertionError("a halted run's save is never resent");
                            }
                        };
                    }
                };
        records = new WorkRecord(Map.of(), true, Duration.ofSeconds(3));
        projects = new Projects((project, repository, branch) -> store, records);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        // The polls wait behind a held task, so only the use case itself can tell the windows.
        final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        if (!polls.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "polls was not counted down within 30 s");
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        scheduler,
                        Duration.ofHours(1),
                        project -> saves);
        service = new HeldSavesService(projects, changes, project -> saves);
    }

    /** A run of ST1 whose save in flight writes ST1, or none when the mark is null. */
    private static Snapshot runWith(final Snapshot record, final @Nullable PendingSave mark) {
        return runWith(record, "ST1", mark);
    }

    /** A run of the story given whose save in flight is the mark, or none when it is null. */
    private static Snapshot runWith(
            final Snapshot record, final String story, final @Nullable PendingSave mark) {
        final Map<String, Run> runs =
                mark == null
                        ? Map.of()
                        : Map.of(
                                story,
                                new Run(
                                        "55555555-5555-4555-8555-555555555555",
                                        story,
                                        "Finished",
                                        "work",
                                        "",
                                        "",
                                        0,
                                        List.of(),
                                        List.of(),
                                        "",
                                        List.of(),
                                        Map.of(),
                                        false,
                                        false,
                                        mark));
        return new Snapshot(
                record.generation() + 1,
                runs,
                record.ideas(),
                record.results(),
                record.followed(),
                record.reports());
    }

    @AfterEach
    void close() {
        polls.countDown();
        changes.close();
    }

    @Test
    void aHeldSaveIsResentOnceUnderTheProjectsLockAndToldToEveryWindow() throws Exception {
        // Harm: a resend beside a run's save writes over it, or the windows keep showing the save
        // held and the board before it.
        kept.add(group(WINDOW, CommandOutbox.State.REFUSED, false, ""));
        final Changes.Subscription window = changes.subscribe("alpha");

        final EditSaved saved = service.resend("alpha", WINDOW);

        assertThat(saved.revision()).as("the revision after the resend").isEqualTo("r2");
        assertThat(resent).as("the one resend").containsExactly(WINDOW);
        assertThat(locked)
                .as("the resend is written under the project's lock")
                .containsExactly(true);
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the board after the resend")
                .contains("r2");
    }

    @Test
    void aHeldSaveBesideASaveInFlightOfItsItemWaitsForItAndIsThenResentOnce() throws Exception {
        // Harm: a held save resent beside a save in flight that writes the same item, so the two
        // writes race, or one that never goes out once that save ended.
        kept.add(group(WINDOW, CommandOutbox.State.REFUSED, false, ""));
        final WorkRun.Record record =
                records.open("alpha", "git@example.org:a/porelo-store.git", null);
        final PendingSave pending = new PendingSave(RUN, List.of("ST1"));
        final WorkRun.Mark mark = record.mark(RUN, s -> runWith(s, pending));

        final CompletableFuture<EditSaved> resending =
                CompletableFuture.supplyAsync(() -> service.resend("alpha", WINDOW));
        assertThatThrownBy(() -> resending.get(800, TimeUnit.MILLISECONDS))
                .as("the resend is not answered while the save flies")
                .isInstanceOf(TimeoutException.class);
        assertThat(resent).as("nothing resent while the save flies").isEmpty();
        record.outcome(mark, s -> runWith(s, null));

        assertThat(resending.get(5, TimeUnit.SECONDS).revision())
                .as("the revision after the resend")
                .isEqualTo("r2");
        assertThat(resent).as("resent once, after the save ended").containsExactly(WINDOW);
    }

    @Test
    void aHeldSaveThatPutsAnIssueIntoAStoryWaitsForASaveInFlightOnThatIssue() throws Exception {
        // Harm: a held change of a story's list sent beside a run's save of an issue it takes in,
        // so the two writes of that issue race.
        kept.add(taking("AA1"));

        waitsForASaveOf("AA1", () -> service.resend("alpha", WINDOW));
    }

    @Test
    void aSaveSentAgainByThePlannerWaitsForASaveInFlightOnAnIssueItPutsIntoAStory()
            throws Exception {
        // Harm: the planner's own resend of an untold save races the same way, with nobody there
        // to see it.
        final CommandOutbox.Group group = taking("AA1");
        kept.add(group);

        waitsForASaveOf(
                "AA1",
                () ->
                        changes.resentAlone(
                                "alpha",
                                saves,
                                group,
                                java.time.Instant.parse("2026-05-06T07:08:09Z"),
                                new UnknownOutcomes.Judgment(
                                        UnknownOutcomes.Verdict.NOT_WRITTEN,
                                        List.of(),
                                        UnknownOutcomes.Cause.NONE,
                                        List.of(),
                                        java.util.Map.of(),
                                        List.of())));
    }

    /** A held save that gives ST1 the one issue named. */
    private static CommandOutbox.Group taking(final String issue) {
        return new CommandOutbox.Group(
                OWN,
                WINDOW,
                List.of(
                        new CommandOutbox.Told(
                                WINDOW + "/0",
                                "storyIssues",
                                "ST1",
                                CommandOutbox.State.REFUSED,
                                new SaveFailure("Changed", "porelo-store", List.of()),
                                List.of(),
                                OutboxStates.ids(List.of(issue)))),
                false,
                "");
    }

    /** Sends the held save while another story's run saves the issue: once, after that save. */
    private void waitsForASaveOf(final String issue, final java.util.function.Supplier<?> sent)
            throws Exception {
        final WorkRun.Record record =
                records.open("alpha", "git@example.org:a/porelo-store.git", null);
        final PendingSave pending = new PendingSave(RUN, List.of(issue));
        final WorkRun.Mark mark = record.mark(RUN, s -> runWith(s, "ST9", pending));

        final CompletableFuture<?> resending = CompletableFuture.supplyAsync(sent);
        assertThatThrownBy(() -> resending.get(800, TimeUnit.MILLISECONDS))
                .as("the resend is not answered while the issue's save flies")
                .isInstanceOf(TimeoutException.class);
        assertThat(resent).as("nothing resent while the save flies").isEmpty();
        record.outcome(mark, s -> runWith(s, "ST9", null));

        resending.get(5, TimeUnit.SECONDS);
        assertThat(resent).as("resent once, after the save ended").containsExactly(WINDOW);
    }

    @Test
    void aSaveStillInFlightAfterTheWaitLeavesTheHeldSaveHeldAndAnswersBusy() {
        // Harm: a held save sent beside a save that outlasts the wait, or dropped for it.
        kept.add(group(WINDOW, CommandOutbox.State.REFUSED, false, ""));
        final WorkRun.Record record =
                records.open("alpha", "git@example.org:a/porelo-store.git", null);
        record.mark(RUN, s -> runWith(s, new PendingSave(RUN, List.of("ST1"))));

        assertThat(catchThrowable(() -> service.resend("alpha", WINDOW)))
                .as("the resend after the wait")
                .isInstanceOf(StoreException.Busy.class);
        assertThat(resent).as("nothing resent").isEmpty();
        assertThat(kept).as("the save stays held").hasSize(1);
    }

    @Test
    void aSaveNotHeldGoneKeptElsewhereOrARunsIsRefusedAndNothingIsResent() {
        // Harm: a save under way is sent twice, one of another branch writes into this board, or a
        // halted run's save is decided past its Stop or Start.
        kept.add(group(QUEUED, CommandOutbox.State.QUEUED, false, ""));
        kept.add(group(ELSEWHERE, CommandOutbox.State.REFUSED, true, ""));
        kept.add(group(RUN, CommandOutbox.State.REFUSED, false, "ST1"));
        refused(
                () -> service.resend("alpha", QUEUED),
                "SaveNotHeld",
                HttpStatus.CONFLICT,
                "The save is not held; it runs or was sent again.",
                Map.of("save", QUEUED));
        refused(
                () -> service.resend("alpha", WINDOW),
                "NoSuchSave",
                HttpStatus.NOT_FOUND,
                "The project holds no such save.",
                Map.of("project", "alpha", "save", WINDOW));
        refused(
                () -> service.resend("alpha", ELSEWHERE),
                "SaveFromElsewhere",
                HttpStatus.CONFLICT,
                "The save was kept from another repository or branch.",
                Map.of("save", ELSEWHERE, "repository", "porelo-store"));
        refused(
                () -> service.resend("alpha", RUN),
                "SaveOfRun",
                HttpStatus.CONFLICT,
                "The save is a halted run's; the run's Stop or Start decides it.",
                Map.of("save", RUN));
        assertThat(resent).as("nothing resent").isEmpty();
        assertThat(dropped).as("nothing dropped").isEmpty();
    }

    @Test
    void aHeldSaveIsDroppedWritingNothingAndToldToEveryWindow() throws Exception {
        // Harm: a drop writes to the store, or the windows keep showing the dropped save.
        kept.add(group(WINDOW, CommandOutbox.State.HELD, false, ""));
        final Changes.Subscription window = changes.subscribe("alpha");
        window.firstFrame();

        service.drop("alpha", WINDOW);

        assertThat(dropped).as("the one drop").containsExactly(WINDOW);
        assertThat(resent).as("nothing written").isEmpty();
        assertThat(window.next(Duration.ofSeconds(2)))
                .as("the window is told of the drop")
                .isPresent();
    }

    @Test
    void aSaveNotHeldIsNotDropped() {
        // Harm: a save under way is dropped from the outbox while its commands are written.
        kept.add(group(QUEUED, CommandOutbox.State.QUEUED, false, ""));

        refused(
                () -> service.drop("alpha", QUEUED),
                "SaveNotHeld",
                HttpStatus.CONFLICT,
                "The save is not held; it runs or was sent again.",
                Map.of("save", QUEUED));
        assertThat(dropped).as("nothing dropped").isEmpty();
    }

    @Test
    void aSaveTheOutboxDoesNotHoldIsNotDropped() {
        // Harm: a drop of a save that is gone is answered as done, so the window shows a save
        // dropped that another call wrote.
        refused(
                () -> service.drop("alpha", WINDOW),
                "NoSuchSave",
                HttpStatus.NOT_FOUND,
                "The project holds no such save.",
                Map.of("project", "alpha", "save", WINDOW));
        assertThat(dropped).as("nothing dropped").isEmpty();
    }

    private static CommandOutbox.Saved saved(final String id, final CommandOutbox.Note note) {
        return new CommandOutbox.Saved(
                id, "", java.time.Instant.EPOCH, "r2", List.of("ST1"), Map.of(), note);
    }

    @Test
    void aSaveThePlannerEndedOnItsOwnIsAnsweredSavedWithItsNote() {
        // Harm: the planner found a held save written, or sent it again by itself, and the window
        // shows it saved like any other, so the person never learns what the planner did.
        written.put(WINDOW, saved(WINDOW, CommandOutbox.Note.FOUND));
        written.put(QUEUED, saved(QUEUED, CommandOutbox.Note.RESENT));

        final org.fuin.porelo.planner.app.answers.SaveState found = service.state("alpha", WINDOW);
        final org.fuin.porelo.planner.app.answers.SaveState sent = service.state("alpha", QUEUED);

        assertThat(found.state())
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED);
        assertThat(found.note()).isEqualTo(HeldSavesService.FOUND_WRITTEN);
        assertThat(sent.note()).isEqualTo(HeldSavesService.SENT_AGAIN);
        assertThat(found.reason()).as("no reason beside a save written").isNull();
    }

    @Test
    void aSaveWrittenAsItWasSentIsAnsweredSavedWithNoNote() {
        // Harm: a save written at once is told as one the planner had to find or send again.
        written.put(WINDOW, saved(WINDOW, CommandOutbox.Note.NONE));

        final org.fuin.porelo.planner.app.answers.SaveState state = service.state("alpha", WINDOW);

        assertThat(state.state())
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED);
        assertThat(state.note()).isNull();
    }

    @Test
    void aHeldSaveCarriesNoNote() {
        // Harm: a held save is told as found written or sent again while it still waits for the
        // person.
        kept.add(group(WINDOW, CommandOutbox.State.HELD, false, ""));
        written.put(WINDOW, saved(WINDOW, CommandOutbox.Note.FOUND));

        final org.fuin.porelo.planner.app.answers.SaveState state = service.state("alpha", WINDOW);

        assertThat(state.state())
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.HELD);
        assertThat(state.reason()).isNotNull();
        assertThat(state.note()).isNull();
    }

    @Test
    void aSaveKeptWrittenBetweenItsTwoReadsIsAnsweredSaved() {
        // The worker ends the save after the first read of the written saves found none and
        // before the read of the save at work: it is kept written by then, never gone.
        final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        final HeldSaves ending =
                new HeldSaves() {
                    @Override
                    public List<CommandOutbox.Group> groups() {
                        return List.of();
                    }

                    @Override
                    public java.util.Optional<CommandOutbox.Saved> written(final String group) {
                        return reads.getAndIncrement() == 0
                                ? java.util.Optional.empty()
                                : java.util.Optional.of(
                                        new CommandOutbox.Saved(
                                                group,
                                                WINDOW,
                                                java.time.Instant.EPOCH,
                                                "r2",
                                                List.of("ST1"),
                                                Map.of("ST1", "v2")));
                    }

                    @Override
                    public CommandOutcome resend(final String group) {
                        throw new AssertionError("no resend");
                    }

                    @Override
                    public void drop(final String group) {
                        throw new AssertionError("no drop");
                    }

                    @Override
                    public RefusedEventResave runs() {
                        throw new AssertionError("no run");
                    }
                };
        final org.fuin.porelo.planner.app.answers.SaveState state =
                new HeldSavesService(projects, changes, project -> ending).state("alpha", QUEUED);
        assertThat(state.state())
                .as("a save the worker kept written between the reads")
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED);
        assertThat(state.revision()).as("its revision").isEqualTo("r2");
    }

    @Test
    void aSaveEndedWhoseRevisionTheWorkerHasYetToKeepIsStillSaving() {
        // Harm: an agent told that its save is saved, without the revision it left, works on with
        // a board from before it.
        final java.util.concurrent.atomic.AtomicReference<String> revision =
                new java.util.concurrent.atomic.AtomicReference<>("");
        final HeldSaves ending =
                new HeldSaves() {
                    @Override
                    public List<CommandOutbox.Group> groups() {
                        return List.of();
                    }

                    @Override
                    public java.util.Optional<CommandOutbox.Saved> written(final String group) {
                        return java.util.Optional.of(
                                new CommandOutbox.Saved(
                                        group,
                                        WINDOW,
                                        java.time.Instant.EPOCH,
                                        java.util.Objects.requireNonNull(revision.get()),
                                        List.of("ST1"),
                                        Map.of()));
                    }

                    @Override
                    public java.util.Optional<List<String>> working(final String group) {
                        return "".equals(revision.get())
                                ? java.util.Optional.of(List.of("ST1"))
                                : java.util.Optional.empty();
                    }

                    @Override
                    public CommandOutcome resend(final String group) {
                        throw new AssertionError("no resend");
                    }

                    @Override
                    public void drop(final String group) {
                        throw new AssertionError("no drop");
                    }

                    @Override
                    public RefusedEventResave runs() {
                        throw new AssertionError("no run");
                    }
                };
        final HeldSavesService asked = new HeldSavesService(projects, changes, project -> ending);

        assertThat(asked.state("alpha", QUEUED).state())
                .as("while the worker is on it")
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVING);
        revision.set("r2");
        assertThat(asked.state("alpha", QUEUED).state())
                .as("once the worker kept the revision")
                .isEqualTo(org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED);
    }

    /**
     * Checks that a call is refused by the core and that the refusal reaches the window with the
     * status, the words and the parameters the contract names for it.
     */
    private static void refused(
            final ThrowingCallable call,
            final String name,
            final HttpStatus status,
            final String words,
            final Map<String, Object> parameters) {
        assertThat(catchThrowable(call))
                .as("the call refused as " + name)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            final Refusal answered = Refusal.work(refused);
                            assertThat(answered.name()).as("the refusal").isEqualTo(name);
                            assertThat(answered.status())
                                    .as("the status of " + name)
                                    .isEqualTo(status);
                            assertThat(answered.getMessage())
                                    .as("the words of " + name)
                                    .isEqualTo(words);
                            assertThat(answered.parameters())
                                    .as("the parameters of " + name)
                                    .isEqualTo(parameters);
                        });
    }
}
