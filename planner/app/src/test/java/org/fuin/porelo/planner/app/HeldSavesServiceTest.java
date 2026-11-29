package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.fuin.porelo.planner.app.answers.EditSaved;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

    /** Whether the project's lock was held at each resend the outbox wrote. */
    private final List<Boolean> locked = new ArrayList<>();

    private final CountDownLatch polls = new CountDownLatch(1);

    private Projects projects;

    private ChangesRegistry changes;

    private HeldSavesService service;

    private static Board board(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(new Story("ST1", "A story", "Backlog", "High", null, List.of(), "", null)),
                List.of(),
                new Work(Map.of(), List.of()));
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
                                        : new WorkRun.SaveFailure(
                                                "Changed", "porelo-store", List.of()),
                                List.of())),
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
        final HeldSaves saves =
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
                    public void drop(final String group) {
                        dropped.add(group);
                        kept.removeIf(each -> each.id().equals(group));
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
        projects = new Projects((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        // The polls wait behind a held task, so only the use case itself can tell the windows.
        final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        polls.await();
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
    void aSaveNotHeldGoneKeptElsewhereOrARunsIsRefusedAndNothingIsResent() {
        // Harm: a save under way is sent twice, one of another branch writes into this board, or a
        // halted run's save is decided past its Stop or Start.
        kept.add(group(QUEUED, CommandOutbox.State.QUEUED, false, ""));
        kept.add(group(ELSEWHERE, CommandOutbox.State.REFUSED, true, ""));
        kept.add(group(RUN, CommandOutbox.State.REFUSED, false, "ST1"));
        final Map<String, String> refusals =
                Map.of(
                        QUEUED, "SaveNotHeld",
                        WINDOW, "NoSuchSave",
                        ELSEWHERE, "SaveFromElsewhere",
                        RUN, "SaveOfRun");
        refusals.forEach(
                (save, name) ->
                        assertThat(catchThrowable(() -> service.resend("alpha", save)))
                                .as("the resend of " + save)
                                .isInstanceOfSatisfying(
                                        WorkRefusal.class,
                                        refused ->
                                                assertThat(refused.name())
                                                        .as("the refusal")
                                                        .isEqualTo(name)));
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

        assertThat(catchThrowable(() -> service.drop("alpha", QUEUED)))
                .as("the drop of a save under way")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("SaveNotHeld"));
        assertThat(dropped).as("nothing dropped").isEmpty();
    }
}
