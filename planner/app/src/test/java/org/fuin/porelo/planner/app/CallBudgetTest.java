package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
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

    /**
     * The monotonic clock the budget reads, in nanoseconds; each write of the store moves it on.
     */
    private long nanos = 1_000_000_000L;

    /** How long the next read of the board takes, as a wait before the save would. */
    private Duration nextRead = Duration.ZERO;

    /** How long each write of the store takes. */
    private Duration perWrite = Duration.ofSeconds(40);

    /** How long the store's first write takes instead, or null when it takes as long as each. */
    private @org.jspecify.annotations.Nullable Duration firstWrite;

    private Projects projects;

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
                        nanos += nextRead.toNanos();
                        nextRead = Duration.ZERO;
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public Board save(final Revision seen, final Writes writes) {
                        wrote();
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
                        wrote();
                        written.add("fields " + issue + " " + fields.priority());
                        return changed(
                                each ->
                                        each.id().equals(issue)
                                                ? each.withPriority(
                                                        java.util.Objects.requireNonNull(
                                                                fields.priority()))
                                                : each);
                    }

                    @Override
                    public org.fuin.porelo.planner.store.NewIssue.Added createIssue(
                            final Revision seen,
                            final org.fuin.porelo.planner.store.NewIssue issue) {
                        wrote();
                        written.add("issue " + issue.title());
                        final String id = "AB" + (current.issues().size() + 1);
                        final List<Issue> issues = new ArrayList<>(current.issues());
                        issues.add(
                                new Issue(
                                        id,
                                        "porelo-store",
                                        issue.title(),
                                        "Idea",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        ""));
                        current =
                                new Board(
                                        current.revision(),
                                        current.workflow(),
                                        current.stories(),
                                        issues,
                                        current.work(),
                                        current.repositories());
                        return new org.fuin.porelo.planner.store.NewIssue.Added(
                                id, changed(each -> each));
                    }
                };
        projects = new Projects((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        // The polls wait behind a held task, so only the call itself can tell the windows.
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
        changes = new ChangesRegistry(projects, Duration.ofHours(1), scheduler);
        serve(LimitFactors.DEFAULT);
    }

    /** Builds the services on a budget of the factors given, read on the test's clock. */
    private void serve(final LimitFactors factors) {
        final CallBudget budget = new CallBudget(factors, () -> nanos);
        edits = BoardService.of(projects, changes, CommandQueues.DIRECT, Problems.ITEMS, budget);
        service = new BoardChangeService(projects, changes, edits, Problems.ITEMS, budget);
    }

    /** Moves the clock on by one write of the store. */
    private void wrote() {
        final Duration first = firstWrite;
        nanos += (first == null ? perWrite : first).toNanos();
        firstWrite = null;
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
    void aBatchOfMovesThatPassedItsFirstSaveFinishesEveryMoveAsJudged() {
        // Harm: a batch judged as one is cut after its judgment, leaving moves between their
        // stages or the rest of the batch unsaved though it was judged to stand together.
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
        for (int at = 0; at < ISSUES.size(); at++) {
            saved(answer.results().get(at), ISSUES.get(at));
        }
        assertThat(written)
                .as("every stage, then every target, though the time ran out on the way")
                .containsExactly(
                        "save {AB1=S1}",
                        "save {AB2=S2}",
                        "save {AB3=S3}",
                        "save {AB4=S4}",
                        "save {AB1=Ready, AB2=Ready, AB3=Ready, AB4=Ready, AB5=Ready}");
        assertThat(issuesIn("Ready")).as("every move saved").isEqualTo(ISSUES);
    }

    private BatchSaved change(
            final List<BoardChangeRequests.NewItem> creates,
            final List<BoardChangeRequests.Update> updates) {
        return service.applyBoardChange(
                "alpha",
                board -> new BoardChangeRequests.Change(creates, updates, null),
                Caller.WINDOW);
    }

    private static BoardChangeRequests.NewItem create(final String key) {
        return new BoardChangeRequests.NewItem(
                key,
                "porelo-store",
                "New " + key,
                Map.of(
                        org.fuin.porelo.planner.store.TextEdit.Part.WHAT_MUST_BE_TRUE,
                        "It is there."),
                null,
                null,
                null,
                null,
                null,
                null,
                List.of());
    }

    /** An update of an issue's priority and then its state, two steps of one item. */
    private static BoardChangeRequests.Update prioritizedAndMoved(final String issue) {
        return new BoardChangeRequests.Update(
                issue, null, null, null, null, null, "Ready", "Low", null, null, null);
    }

    @Test
    void aMoveNotStartedWithinTheCallsTimeIsAnsweredAsCallTimeSpent() {
        // Harm: updates that only move go on past the call's time, behind a client that gave up.
        final BatchSaved answer =
                change(
                        List.of(),
                        ISSUES.stream()
                                .map(
                                        id ->
                                                new BoardChangeRequests.Update(
                                                        id, null, null, null, null, null, "Ready",
                                                        null, null, null, null))
                                .toList());

        saved(answer.results().get(0), "AB1");
        callTimeSpent(answer.results().get(3), "AB4");
        callTimeSpent(answer.results().get(4), "AB5");
        assertThat(issuesIn("Ready")).as("the moves made").containsExactly("AB1", "AB2", "AB3");
    }

    @Test
    void anUpdateNotStartedWhenTheTimeRanOutAfterACreateIsCallTimeSpentAndTheCreateStandsWhole() {
        // Harm: an item of several steps is begun after the time is spent and its client, gone,
        // never learns which of its steps stand.
        firstWrite = Duration.ofSeconds(100);

        final BatchSaved answer =
                change(List.of(create("k1")), List.of(prioritizedAndMoved("AB1")));

        assertThat(answer.results()).as("the create, then the update").hasSize(2);
        assertThat(answer.results().get(0).key()).as("the create").isEqualTo("k1");
        saved(answer.results().get(0), "AB6");
        callTimeSpent(answer.results().get(1), "AB1");
        assertThat(written).as("the create alone").containsExactly("issue New k1");
        assertThat(current.issue("AB1").orElseThrow())
                .as("the update's issue as it stood")
                .satisfies(
                        issue -> {
                            assertThat(issue.state()).isEqualTo("Idea");
                            assertThat(issue.priority()).isNotEqualTo("Low");
                        });
    }

    @Test
    void anUpdateStartedBeforeTheTimeRanOutFinishesAllItsSteps() {
        // Harm: an item stopped between its steps stands half written.
        firstWrite = Duration.ofSeconds(100);

        final BatchSaved answer =
                change(List.of(), List.of(prioritizedAndMoved("AB1"), prioritizedAndMoved("AB2")));

        saved(answer.results().get(0), "AB1");
        assertThat(answer.results().get(0).state()).as("its state step too").isEqualTo("Ready");
        callTimeSpent(answer.results().get(1), "AB2");
        assertThat(written)
                .as("both steps of the started item, none of the other")
                .containsExactly("fields AB1 Low", "save {AB1=Ready}");
    }

    @Test
    void aCreateNotStartedIsCallTimeSpentWithAnEmptyItemAndItsKey() {
        // Harm: a caller cannot tell which new issue to send again.
        firstWrite = Duration.ofSeconds(100);

        final BatchSaved answer = change(List.of(create("k1"), create("k2")), List.of());

        saved(answer.results().get(0), "AB6");
        final ItemResult second = answer.results().get(1);
        assertThat(second.key()).as("the key sent").isEqualTo("k2");
        assertThat(second.item()).as("no id, since no issue was made").isNull();
        assertThat(second.outcome()).isEqualTo(ItemResult.OutcomeEnum.REFUSED);
        assertThat(second.refusal().title()).isEqualTo("CallTimeSpent");
        assertThat(second.refusal().parameters().item())
                .as("the refusal's item, empty for a new issue")
                .isEmpty();
        assertThat(written).as("the first create alone").containsExactly("issue New k1");
    }

    @Test
    void theTimeScalesWithTheServicesLimitFactor() {
        // Harm: a slow network or machine, given a larger factor, has its batches cut short.
        serve(LimitFactors.parse("services=2"));
        perWrite = Duration.ofSeconds(45);

        final BatchSaved answer =
                change(
                        List.of(),
                        ISSUES.stream()
                                .map(
                                        id ->
                                                new BoardChangeRequests.Update(
                                                        id, null, null, null, null, null, null,
                                                        "Low", null, null, null))
                                .toList());

        // Started at 0, 45, 90 and 135 s, within 180 s; the fifth would start at 180 s.
        saved(answer.results().get(0), "AB1");
        saved(answer.results().get(1), "AB2");
        saved(answer.results().get(2), "AB3");
        saved(answer.results().get(3), "AB4");
        callTimeSpent(answer.results().get(4), "AB5");
    }

    @Test
    void aBatchOfMovesWhoseTimeWasSpentBeforeItsSaveWritesNothing() {
        // Harm: a batch that waited past its time still writes after its caller gave up; the
        // batch is judged as one, so it is either saved whole or not started.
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
