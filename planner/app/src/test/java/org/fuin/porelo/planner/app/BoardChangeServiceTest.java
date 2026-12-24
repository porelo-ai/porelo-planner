package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A board change of changed issues as a use case, over a fake store and without HTTP. */
class BoardChangeServiceTest {

    /** ST1 holds AB1 and AB2, ST2 holds AB3; AB2 waits on AB3. */
    private Board current =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1",
                                    "One",
                                    "Idea",
                                    "High",
                                    null,
                                    List.of("AB1", "AB2"),
                                    "",
                                    null),
                            new Story(
                                    "ST2", "Two", "Idea", "High", null, List.of("AB3"), "", null)),
                    List.of(
                            issue("AB1", List.of()),
                            issue("AB2", List.of("AB3")),
                            issue("AB3", List.of())),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")));

    private final List<String> written = new ArrayList<>();

    private final List<Fields> fieldsWritten = new ArrayList<>();

    /** Whether the project's lock was held at each write the store was asked for. */
    private final List<Boolean> locked = new ArrayList<>();

    private final WorkRecord records = new WorkRecord(Map.of(), true);

    /** What the store refuses a write of fields with, or null when it writes. */
    private @Nullable RuntimeException refusing;

    private final CountDownLatch polls = new CountDownLatch(1);

    private PlanningStore store;

    private Projects projects;

    @TempDir private Path state;

    private ChangesRegistry changes;

    private BoardChangeService service;

    private static Issue issue(final String id, final List<String> blockedBy) {
        return new Issue(
                id, "porelo-store", "Issue " + id, "Idea", null, blockedBy, null, null, "");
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
                        final RuntimeException refusal = refusing;
                        if (refusal != null) {
                            throw refusal;
                        }
                        written.add("fields " + issue + " " + fields.priority());
                        fieldsWritten.add(fields);
                        if (fields.priority() == null) {
                            return moved(current.issues());
                        }
                        return moved(
                                current.issues().stream()
                                        .map(
                                                each ->
                                                        each.id().equals(issue)
                                                                ? each.withPriority(
                                                                                fields.priority())
                                                                        .withVersion(
                                                                                Version.of(
                                                                                        "written",
                                                                                        issue))
                                                                : each)
                                        .toList());
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision revision,
                            final String issue,
                            final List<String> blockedBy) {
                        written.add("blockers " + issue + " " + blockedBy);
                        return moved(current.issues());
                    }
                };
        // The carried work rules, whose code reading reads in Reading.
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> WorkReader.read(FileRules.CARRIED)),
                        records);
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
        service = service(projects, CommandQueues.DIRECT);
    }

    private BoardChangeService service(final Projects served, final CommandQueues queues) {
        return new BoardChangeService(
                served.tracker(),
                changes,
                BoardService.of(
                        served.tracker(), changes, queues, Problems.ITEMS, CallBudget.DEFAULT),
                Problems.ITEMS,
                CallBudget.DEFAULT);
    }

    @AfterEach
    void close() {
        polls.countDown();
        changes.close();
    }

    /** The board after a write, holding the issues as the write left them. */
    private Board moved(final List<Issue> issues) {
        current =
                new Board(
                        new Revision("r2"),
                        current.workflow(),
                        current.stories(),
                        issues,
                        current.repositories());
        return current;
    }

    private static BoardChangeRequests.Update update(
            final String issue, final String priority, final @Nullable List<String> blockedBy) {
        return new BoardChangeRequests.Update(
                issue, null, null, null, null, null, null, priority, null, null, blockedBy);
    }

    private BatchSaved apply(final BoardChangeRequests.Update... updates) {
        return service.applyBoardChange(
                "alpha",
                board -> new BoardChangeRequests.Change(List.of(), List.of(updates), null),
                Caller.WINDOW);
    }

    @Test
    void anUpdateIsWrittenWithTheRecordFreeAnsweredAsSavedAndToldToEveryWindow() throws Exception {
        // Harm: a change stands behind every run's save, or the windows keep showing the
        // board before it.
        final Changes.Subscription window = changes.subscribe("alpha");

        final BatchSaved saved = apply(update("AB1", "Low", null));

        assertThat(saved.revision()).as("the revision after the change").isEqualTo("r2");
        assertThat(saved.results().getFirst().outcome())
                .as("the item")
                .isEqualTo(ItemResult.OutcomeWords.SAVED);
        assertThat(written).as("the one write").containsExactly("fields AB1 Low");
        assertThat(locked).as("no write holds the record's lock").containsExactly(false);
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the board after the change")
                .contains("r2");
    }

    @Test
    void aSizeAndAnEstimateAreClearedThroughTheOutbox() {
        // Harm: a size or an estimate set once can never be taken away again.
        moved(
                List.of(
                        new Issue(
                                "AB1",
                                "porelo-store",
                                "Issue AB1",
                                "Idea",
                                "M",
                                List.of(),
                                null,
                                null,
                                "",
                                Worker.MANUAL,
                                Risk.ORDINARY,
                                30.0,
                                null,
                                null,
                                List.of(),
                                List.of()),
                        issue("AB2", List.of("AB3")),
                        issue("AB3", List.of())));
        try (WorkRecord durable =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false)) {
            final Projects queued =
                    TestProjects.of(
                            Openers.ruled(() -> store, () -> WorkReader.read(FileRules.CARRIED)),
                            durable);
            queued.put("alpha", "git@example.org:a/porelo-store.git", null);
            service = service(queued, queued::queue);
            for (final Fields.Field field : List.of(Fields.Field.SIZE, Fields.Field.ESTIMATE)) {
                fieldsWritten.clear();
                final BatchSaved saved =
                        apply(
                                new BoardChangeRequests.Update(
                                        "AB1",
                                        null,
                                        null,
                                        field == Fields.Field.SIZE
                                                ? new BoardChangeRequests.Size(null)
                                                : null,
                                        field == Fields.Field.ESTIMATE
                                                ? new BoardChangeRequests.Estimate(null)
                                                : null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null));

                assertThat(saved.results().getFirst().outcome())
                        .as("the item without its %s", field)
                        .isEqualTo(ItemResult.OutcomeWords.SAVED);
                assertThat(fieldsWritten)
                        .as("%s named and without a value", field)
                        .containsExactly(new Fields(Set.of(field), null, null, null, null));
            }
        }
    }

    @Test
    void anItemTheCoresRuleRefusesWritesNothingOfIt() {
        // Harm: an item whose blockers close a circle has its priority written before its
        // blockers are refused, so half of it stands.
        final BatchSaved saved = apply(update("AB3", "Low", List.of("AB2")));

        assertThat(saved.results().getFirst().outcome())
                .as("the item")
                .isEqualTo(ItemResult.OutcomeWords.REFUSED);
        assertThat(saved.results().getFirst().refusal().title())
                .as("its refusal")
                .isEqualTo("EditNotAllowed");
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aWriteThatLosesToAnotherWriterIsRefusedAsItemChangedShowingTheItemNow() {
        // Harm: a write over a change saved since would undo it, or the window cannot show the
        // person what changed.
        refusing = new StoreException.Changed(List.of("AB1"));

        final BatchSaved saved = apply(update("AB1", "Low", null));

        final TrackerProblem refusal = saved.results().getFirst().refusal();
        assertThat(refusal.title()).as("the refusal").isEqualTo("ItemChanged");
        assertThat(refusal.parameters().items())
                .as("the item as the board holds it now")
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.id()).isEqualTo("AB1");
                            assertThat(item.gone()).isFalse();
                        });
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aTasksItemIntoAClosedStateIsPersonOnlyWhileItsOtherItemIsSaved() {
        // Harm: a task could finish an issue through a board change, or one such item would stop
        // the change's other items.
        final BatchSaved saved =
                service.applyBoardChange(
                        "alpha",
                        board ->
                                new BoardChangeRequests.Change(
                                        List.of(),
                                        List.of(
                                                new BoardChangeRequests.Update(
                                                        "AB1",
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        "Finished",
                                                        "Low",
                                                        null,
                                                        null,
                                                        null),
                                                update("AB2", "Low", null)),
                                        null),
                        new Caller("task:alpha:coord"));

        final TrackerProblem refusal = saved.results().get(0).refusal();
        assertThat(refusal.title()).as("the closing item's refusal").isEqualTo("PersonOnly");
        assertThat(refusal.status()).isEqualTo(403);
        assertThat(refusal.parameters().item()).isEqualTo("AB1");
        assertThat(refusal.parameters().to()).isEqualTo("Finished");
        assertThat(saved.results().get(1).outcome())
                .as("the other item")
                .isEqualTo(ItemResult.OutcomeWords.SAVED);
        assertThat(written).as("only the other item written").containsExactly("fields AB2 Low");
    }

    @Test
    void aTasksItemOutOfTheCodeReadingIsPersonOnlyWhileItsOtherItemIsSaved() {
        // Harm: an agent passes the code reading through a board change, or that one item stops
        // the change's other items.
        current =
                new Board(
                        current.revision(),
                        new Workflow(
                                List.of("Idea", "Ready", "Reading", "Review", "Finished"),
                                List.of(),
                                List.of("Finished")),
                        current.stories(),
                        current.issues().stream()
                                .map(
                                        issue ->
                                                issue.id().equals("AB1")
                                                        ? new Issue(
                                                                "AB1",
                                                                "porelo-store",
                                                                "Issue AB1",
                                                                "Reading",
                                                                null,
                                                                List.of(),
                                                                null,
                                                                null,
                                                                "")
                                                        : issue)
                                .toList(),
                        current.repositories());

        final BatchSaved saved =
                service.applyBoardChange(
                        "alpha",
                        board ->
                                new BoardChangeRequests.Change(
                                        List.of(),
                                        List.of(
                                                new BoardChangeRequests.Update(
                                                        "AB1", null, null, null, null, null,
                                                        "Review", "Low", null, null, null),
                                                update("AB2", "Low", null)),
                                        null),
                        new Caller("task:alpha:coord"));

        final TrackerProblem refusal = saved.results().get(0).refusal();
        assertThat(refusal.title()).as("the reading item's refusal").isEqualTo("PersonOnly");
        assertThat(refusal.status()).as("forbidden").isEqualTo(403);
        assertThat(refusal.parameters().item()).as("the item named").isEqualTo("AB1");
        assertThat(refusal.parameters().from()).as("the reading it stands in").isEqualTo("Reading");
        assertThat(saved.results().get(1).outcome())
                .as("the other item")
                .isEqualTo(ItemResult.OutcomeWords.SAVED);
        assertThat(written).as("only the other item written").containsExactly("fields AB2 Low");
        assertThat(current.issue("AB1").orElseThrow().state())
                .as("the board unchanged for it")
                .isEqualTo("Reading");
    }
}
