package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.fuin.porelo.planner.app.answers.ItemResult;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A batch write ends within its time: over a fake store each save of which takes 40 s on the clock
 * the budget reads, it starts no item once 90 s are spent and answers each item not started as
 * CallTimeSpent, never leaving one between two of its steps.
 */
class CallBudgetTest {

    private static final List<String> ISSUES = List.of("AB1", "AB2", "AB3", "AB4", "AB5");

    private Board current =
            new Board(
                    new Revision("r0"),
                    new Workflow(
                            List.of("Idea", "S1", "S2", "S3", "S4", "Ready", "Finished"),
                            List.of(),
                            List.of("Finished")),
                    List.of(),
                    ISSUES.stream()
                            .map(
                                    id ->
                                            new Issue(
                                                    id,
                                                    "porelo-store",
                                                    "Issue " + id,
                                                    "Idea",
                                                    null,
                                                    List.of(),
                                                    null,
                                                    null,
                                                    ""))
                            .toList(),
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")));

    /** What the store wrote, each save as the states it wrote by issue. */
    private final List<String> written = new ArrayList<>();

    /** The clock the budget reads; each write of the store moves it on. */
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    /** How long the next read of the board takes, as a wait before the save would. */
    private Duration nextRead = Duration.ZERO;

    private int revision;

    private final CountDownLatch polls = new CountDownLatch(1);

    private ChangesRegistry changes;

    private BoardService edits;

    private BoardChangeService service;

    @BeforeEach
    void serve() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        now = now.plus(nextRead);
                        nextRead = Duration.ZERO;
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public Board save(final Revision seen, final Writes writes) {
                        now = now.plusSeconds(40);
                        written.add("save " + new TreeMap<>(writes.issues()));
                        return changed(
                                issue -> {
                                    final String state = writes.issues().get(issue.id());
                                    return state == null ? issue : issue.withState(state);
                                });
                    }

                    @Override
                    public Board setFields(
                            final Revision seen, final String issue, final Fields fields) {
                        now = now.plusSeconds(40);
                        written.add("fields " + issue + " " + fields.priority());
                        return changed(
                                each ->
                                        each.id().equals(issue)
                                                ? each.withPriority(
                                                        java.util.Objects.requireNonNull(
                                                                fields.priority()))
                                                : each);
                    }
                };
        final Projects projects = new Projects((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        // The polls wait behind a held task, so only the call itself can tell the windows.
        final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        polls.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects, Duration.ofHours(1), scheduler);
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, () -> now);
        edits = new BoardService(projects, changes, CommandQueues.DIRECT, Problems.ITEMS, budget);
        service = new BoardChangeService(projects, changes, edits, Problems.ITEMS, budget);
    }

    @AfterEach
    void close() {
        polls.countDown();
        changes.close();
    }

    /** The board after a write, each issue as the write left it, with a version of its own. */
    private Board changed(final java.util.function.UnaryOperator<Issue> write) {
        revision++;
        current =
                new Board(
                        new Revision("r" + revision),
                        current.workflow(),
                        current.stories(),
                        current.issues().stream()
                                .map(
                                        issue -> {
                                            final Issue after = write.apply(issue);
                                            return after.equals(issue)
                                                    ? issue
                                                    : after.withVersion(
                                                            Version.of("r" + revision, issue.id()));
                                        })
                                .toList(),
                        current.work(),
                        current.repositories());
        return current;
    }

    private List<String> issuesIn(final String state) {
        return current.issues().stream()
                .filter(issue -> issue.state().equals(state))
                .map(Issue::id)
                .toList();
    }

    private static void callTimeSpent(final ItemResult result, final String item) {
        assertThat(result.item()).as("the item, in the order sent").isEqualTo(item);
        assertThat(result.outcome()).as(item).isEqualTo(ItemResult.OutcomeEnum.REFUSED);
        assertThat(result.refusal().title()).as(item + "'s refusal").isEqualTo("CallTimeSpent");
        assertThat(result.refusal().status()).as(item + "'s status").isEqualTo(503);
        assertThat(result.refusal().detail())
                .as(item + "'s words")
                .isEqualTo("Not started: the call's time was spent; send it again.");
        assertThat(result.refusal().parameters().item()).as(item + " named").isEqualTo(item);
    }

    private static void saved(final ItemResult result, final String item) {
        assertThat(result.item()).as("the item, in the order sent").isEqualTo(item);
        assertThat(result.outcome()).as(item).isEqualTo(ItemResult.OutcomeEnum.SAVED);
        assertThat(result.refusal()).as(item + "'s refusal").isNull();
    }

    @Test
    void aChangeOfFiveItemsSavesThreeWithinItsTimeAndAnswersTheRestAsCallTimeSpent() {
        // Harm: a change that runs past the agent's client's limit holds the work record's lock
        // behind a client that gave up, and the next call waits unseen.
        final BatchSaved answer =
                service.applyBoardChange(
                        "alpha",
                        board ->
                                new BoardChangeRequests.Change(
                                        List.of(),
                                        ISSUES.stream()
                                                .map(
                                                        id ->
                                                                new BoardChangeRequests.Update(
                                                                        id, null, null, null, null,
                                                                        null, null, "Low", null,
                                                                        null, null))
                                                .toList(),
                                        null),
                        Caller.WINDOW);

        assertThat(answer.results()).as("every item, once").hasSize(5);
        saved(answer.results().get(0), "AB1");
        saved(answer.results().get(1), "AB2");
        saved(answer.results().get(2), "AB3");
        callTimeSpent(answer.results().get(3), "AB4");
        callTimeSpent(answer.results().get(4), "AB5");
        assertThat(written)
                .as("the items started before the time was spent")
                .containsExactly("fields AB1 Low", "fields AB2 Low", "fields AB3 Low");
        assertThat(current.issues().stream().filter(issue -> "Low".equals(issue.priority())))
                .as("the board shows exactly the three saved")
                .extracting(Issue::id)
                .containsExactly("AB1", "AB2", "AB3");
    }

    @Test
    void aBatchOfMovesThroughStagesStopsBetweenItemsNeverBetweenSteps() {
        // Harm: a move left between its stages stands in a state nobody asked for, or the batch
        // runs past the agent's client's limit.
        final BatchSaved answer =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new MoveIssues.Ask("AB1", "Ready", null, List.of("S1")),
                                new MoveIssues.Ask("AB2", "Ready", null, List.of("S2")),
                                new MoveIssues.Ask("AB3", "Ready", null, List.of("S3")),
                                new MoveIssues.Ask("AB4", "Ready", null, List.of("S4")),
                                new MoveIssues.Ask("AB5", "Ready", null)),
                        Caller.WINDOW);

        assertThat(answer.results()).as("every move, once").hasSize(5);
        saved(answer.results().get(0), "AB1");
        saved(answer.results().get(1), "AB2");
        saved(answer.results().get(2), "AB3");
        callTimeSpent(answer.results().get(3), "AB4");
        callTimeSpent(answer.results().get(4), "AB5");
        assertThat(written)
                .as("each started move's stage, then its target, though the time was spent")
                .containsExactly(
                        "save {AB1=S1}",
                        "save {AB2=S2}",
                        "save {AB3=S3}",
                        "save {AB1=Ready, AB2=Ready, AB3=Ready}");
        assertThat(issuesIn("Ready")).as("the moved").containsExactly("AB1", "AB2", "AB3");
        assertThat(issuesIn("Idea")).as("the moves not started").containsExactly("AB4", "AB5");
    }

    @Test
    void aBatchOfMovesWhoseTimeWasSpentBeforeItsSaveWritesNothing() {
        // Harm: a batch that waited past its time still writes after its caller gave up.
        nextRead = Duration.ofSeconds(100);

        final BatchSaved answer =
                edits.moveIssues(
                        "alpha",
                        ISSUES.stream().map(id -> new MoveIssues.Ask(id, "Ready", null)).toList(),
                        Caller.WINDOW);

        assertThat(answer.results()).as("every move, once").hasSize(5);
        for (int at = 0; at < ISSUES.size(); at++) {
            callTimeSpent(answer.results().get(at), ISSUES.get(at));
        }
        assertThat(written).as("nothing written").isEmpty();
        assertThat(issuesIn("Idea")).as("no issue moved").isEqualTo(ISSUES);
    }
}
