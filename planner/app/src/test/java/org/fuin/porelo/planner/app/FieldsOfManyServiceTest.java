package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.fuin.porelo.contracts.planner.BatchSaved;
import org.fuin.porelo.contracts.planner.ItemResult;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.FieldsOfMany;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fields of many items set in one command group as a use case, over a fake store and without
 * HTTP.
 */
class FieldsOfManyServiceTest {

    private Board current = boardOf("r1", "S");

    private final List<String> written = new ArrayList<>();

    /** Whether the project's lock was held at each write the store was asked for. */
    private final List<Boolean> locked = new ArrayList<>();

    private final WorkRecord records = new WorkRecord(Map.of(), true);

    /** How many writes lose to a change another writer made between the judging and the save. */
    private int changedWrites;

    /**
     * The size another writer gives the issue right before the first write, which is refused as
     * changed; null: none.
     */
    private @Nullable String sizedUnderneath;

    private final CountDownLatch polls = new CountDownLatch(1);

    private PlanningStore store;

    private Projects projects;

    @TempDir private Path state;

    private ChangesRegistry changes;

    private FieldsOfManyService service;

    private static Board boardOf(final String revision, final @Nullable String size) {
        return new Board(
                new Revision(revision),
                new Workflow(
                        List.of("Idea", "Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story(
                                "ST1",
                                "A story",
                                "Backlog",
                                "High",
                                null,
                                List.of("AB1"),
                                "",
                                null)),
                List.of(
                        new Issue(
                                "AB1",
                                "porelo-store",
                                "An issue",
                                "Backlog",
                                size,
                                List.of(),
                                null,
                                null,
                                "")));
    }

    @BeforeEach
    void serve() {
        store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public Board setFields(
                            final Revision revision, final String issue, final Fields fields) {
                        locked.add(records.held("alpha"));
                        if (changedWrites > 0) {
                            // Another writer changed the issue between the judging and the save.
                            changedWrites--;
                            current = boardOf("r2", "XL");
                            throw new StoreException.Changed(List.of(issue));
                        }
                        final String other = sizedUnderneath;
                        if (other != null) {
                            sizedUnderneath = null;
                            current = boardOf("r2", other);
                            throw new StoreException.Changed(List.of(issue));
                        }
                        written.add(issue + " size " + fields.size());
                        current = boardOf("r3", fields.size());
                        return current;
                    }
                };
        projects = TestProjects.of((project, repository, branch) -> store, records);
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
        changes = new ChangesRegistry(projects.tracker(), Duration.ofHours(1), scheduler);
        service =
                new FieldsOfManyService(
                        projects.tracker(), changes, CommandQueues.DIRECT, Problems.ITEMS);
    }

    @AfterEach
    void close() {
        polls.countDown();
        changes.close();
    }

    private static FieldsOfMany.IssueAsk size(final String issue, final @Nullable String size) {
        return new FieldsOfMany.IssueAsk(
                issue, new Fields(Set.of(Fields.Field.SIZE), size, null, null, null), null);
    }

    @Test
    void theFieldsAreWrittenOnceWithTheRecordFreeAndToldToEveryWindow() throws Exception {
        // Harm: the save stands behind every run's save, or the windows keep showing the old sizes.
        final Changes.Subscription window = changes.subscribe("alpha");

        final BatchSaved saved =
                service.setFieldsOfMany("alpha", List.of(size("AB1", "M")), List.of());

        assertThat(saved.revision()).as("the revision after the save").isEqualTo("r3");
        assertThat(saved.results().getFirst().outcome())
                .as("the item")
                .isEqualTo(ItemResult.OutcomeWords.SAVED);
        assertThat(written).as("the one write").containsExactly("AB1 size M");
        assertThat(locked).as("no write holds the record's lock").containsExactly(false);
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r3");
    }

    @Test
    void aSizeIsClearedThroughTheOutbox() {
        // Harm: a size set once can never be taken away again.
        try (WorkRecord durable =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false)) {
            final Projects queued =
                    TestProjects.of((project, repository, branch) -> store, durable);
            queued.put("alpha", "git@example.org:a/porelo-store.git", null);
            final FieldsOfManyService queueing =
                    new FieldsOfManyService(
                            queued.tracker(), changes, queued::queue, Problems.ITEMS);

            final BatchSaved saved =
                    queueing.setFieldsOfMany("alpha", List.of(size("AB1", null)), List.of());

            assertThat(saved.results().getFirst().outcome())
                    .as("the item")
                    .isEqualTo(ItemResult.OutcomeWords.SAVED);
            assertThat(written).as("the one write").containsExactly("AB1 size null");
        }
    }

    @Test
    void aSaveThatLosesToAnotherWriterIsJudgedAgainOnceAndThenRefused() {
        // Harm: a save planned on a board another writer changed would undo what was saved since,
        // or one lost once would fail a call that a second judgment would have saved.
        changedWrites = 1;
        assertThat(
                        service.setFieldsOfMany("alpha", List.of(size("AB1", "M")), List.of())
                                .revision())
                .as("judged again on the board the change left")
                .isEqualTo("r3");

        written.clear();
        changedWrites = 2;
        assertThat(
                        catchThrowable(
                                () ->
                                        service.setFieldsOfMany(
                                                "alpha", List.of(size("AB1", "L")), List.of())))
                .as("a save that loses twice")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aSaveThatLosesToAWriterOfTheSameSizeIsJudgedOnTheBoardThatWriterLeft() {
        // Harm: the second judging is made on the board read before the other writer's change, so
        // a call that change fulfilled already is refused as changed instead of answered unchanged.
        sizedUnderneath = "M";

        final BatchSaved saved =
                service.setFieldsOfMany("alpha", List.of(size("AB1", "M")), List.of());

        assertThat(saved.results().getFirst().outcome())
                .as("the second judging sees the size the other writer set")
                .isEqualTo(ItemResult.OutcomeWords.UNCHANGED);
        assertThat(saved.revision()).as("the board the other writer left").isEqualTo("r2");
        assertThat(written).as("nothing written over the other writer's change").isEmpty();
        assertThat(locked).as("the one write that lost, and no second").hasSize(1);
    }

    @Test
    void anItemTheRulesRefuseIsAnsweredAsItsCallAloneWouldAndWritesNothing() {
        // Harm: an item refused stops the others, or is answered other than its own call answers.
        final BatchSaved saved =
                service.setFieldsOfMany("alpha", List.of(size("AB9", "M")), List.of());

        assertThat(saved.results().getFirst().outcome())
                .as("the unknown issue")
                .isEqualTo(ItemResult.OutcomeWords.REFUSED);
        assertThat(saved.results().getFirst().refusal().title())
                .as("its refusal")
                .isEqualTo("NoSuchIssue");
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aStoreThatSetsNoFieldsOfManyIsRefusedAsNotOffered() {
        // Harm: a store without the write answers a server fault the window cannot explain.
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.setFieldsOfMany(
                                        "alpha",
                                        List.of(),
                                        List.of(new FieldsOfMany.StoryAsk("ST1", "Low"))));
        assertThat(refused).as("the refusal").isInstanceOf(WorkRefusal.class);
        assertThat(((WorkRefusal) refused).name()).as("its name").isEqualTo("NotOffered");
    }

    /** A queue that writes directly and records each group given up, busy when told so. */
    private static final class ForgettingQueues implements CommandQueues {

        private final List<String> submitted = new ArrayList<>();

        private final List<String> forgotten = new ArrayList<>();

        private boolean busy;

        @Override
        public org.fuin.porelo.planner.store.CommandQueue queue(
                final String project, final PlanningStore store) {
            final org.fuin.porelo.planner.store.CommandQueue direct =
                    CommandQueues.DIRECT.queue(project, store);
            return new org.fuin.porelo.planner.store.CommandQueue() {
                @Override
                public org.fuin.porelo.planner.store.CommandOutcome submit(
                        final org.fuin.porelo.planner.store.CommandGroup group) {
                    submitted.add(group.id());
                    return direct.submit(group);
                }

                @Override
                public void forget(final String group) {
                    if (busy) {
                        throw new StoreException.Busy("porelo-store");
                    }
                    forgotten.add(group);
                }
            };
        }
    }

    @Test
    void aFieldWriteWrittenByItsSecondTryGivesUpTheGroupOfItsFirst() throws Exception {
        // Harm: the first try, refused as changed, stays held beside the write that stands, so the
        // person is asked to resend a save the call answered SAVED.
        final ForgettingQueues queues = new ForgettingQueues();
        final FieldsOfManyService forgetting =
                new FieldsOfManyService(projects.tracker(), changes, queues, Problems.ITEMS);
        changedWrites = 1;

        final BatchSaved saved =
                forgetting.setFieldsOfMany("alpha", List.of(size("AB1", "M")), List.of());

        assertThat(saved.results().getFirst().outcome()).isEqualTo(ItemResult.OutcomeWords.SAVED);
        assertThat(queues.submitted).as("two tries, two groups").hasSize(2);
        assertThat(queues.forgotten)
                .as("the first try's group given up, the second's kept as written")
                .containsExactly(queues.submitted.getFirst());
    }

    @Test
    void aFieldWriteRefusedOnBothTriesGivesUpOnlyTheFirst() throws Exception {
        // Harm: no held save left of a write that did not stand, or two of one call.
        final ForgettingQueues queues = new ForgettingQueues();
        final FieldsOfManyService forgetting =
                new FieldsOfManyService(projects.tracker(), changes, queues, Problems.ITEMS);
        changedWrites = 2;

        final Throwable refused =
                catchThrowable(
                        () ->
                                forgetting.setFieldsOfMany(
                                        "alpha", List.of(size("AB1", "M")), List.of()));

        assertThat(refused).isInstanceOf(StoreException.Changed.class);
        assertThat(queues.forgotten)
                .as("only the first try given up, the second's refusal kept")
                .containsExactly(queues.submitted.getFirst());
    }

    @Test
    void aQueueBusyWhenTheFirstTryIsGivenUpAnswersBusyAndKeepsItsRefusal() throws Exception {
        // Harm: the refusal lost while the runner drains, or the second try sent beside a first
        // that is still held.
        final ForgettingQueues queues = new ForgettingQueues();
        queues.busy = true;
        final FieldsOfManyService forgetting =
                new FieldsOfManyService(projects.tracker(), changes, queues, Problems.ITEMS);
        changedWrites = 1;

        final Throwable busy =
                catchThrowable(
                        () ->
                                forgetting.setFieldsOfMany(
                                        "alpha", List.of(size("AB1", "M")), List.of()));

        assertThat(busy).isInstanceOf(StoreException.Busy.class);
        assertThat(queues.submitted).as("no second try").hasSize(1);
        assertThat(written).as("nothing written").isEmpty();
    }
}
