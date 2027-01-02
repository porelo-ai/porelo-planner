package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.fuin.porelo.contracts.planner.PlanStock;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.FakeTaskLookup;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The work of a released plan's issue that another issue blocks: it waits inside the plan's run and
 * starts by itself, from the plan's one stock, once its blocker stands in review.
 */
@org.junit.jupiter.api.Timeout(60)
class BlockedPlanTest {

    private static final String PROJECT = "project";

    /** An issue of no story, named as a tracker names it. */
    private static final String ALONE = "delta#4";

    private static final String HOST = "host-1";

    private static final List<String> WORKING = List.of("Building", "Reading", "Reworking");

    @TempDir private Path state;

    private final Porelo porelo = new Porelo();
    private final Store store = new Store();
    private WorkRecord records;
    private Projects projects;
    private ChangesRegistry changes;
    private WorkService service;
    private OfferStarter starter;

    @BeforeEach
    void serve() {
        records = new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> RULES),
                        records,
                        new RunnerQueues(),
                        Installation.READY,
                        HOST);
        projects.put(PROJECT, "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new WorkService(projects, changes, new TaskHelds(), RunStops.unavailable(), porelo);
        starter = starter(Duration.ofHours(1));
    }

    /** A starter that asks the person for a key once an offer waited so long for one. */
    private OfferStarter starter(final Duration keyWait) {
        return new OfferStarter(
                projects,
                service,
                porelo,
                new FakeTaskLookup(),
                service.stockEnds(),
                StartsHolds.Held.None::new,
                keyWait,
                Duration.ofMillis(300),
                // Each pass of these tests is the test's own.
                Duration.ofHours(1),
                () -> true,
                (project, since) -> List.copyOf(porelo.records));
    }

    @AfterEach
    void close() {
        starter.close();
        changes.close();
        projects.forgetAll();
        records.close();
    }

    // Harm: a blocked issue takes its whole story out of the plan, so nothing of it ever starts.
    @Test
    void
            anIssueOfAnotherRepositoryBlockedInItsOwnStoryStartsInTheSameRunOnceItsBlockerStandsInReview() {
        store.blocked("AA3", "AA1");
        final String plan = released("AA1", "AA3");
        final String run = run("ST1").id();
        assertThat(wanted(plan)).as("the keys of both, certified once").isEqualTo(2);
        porelo.keys.put("planner/" + plan, 9);

        look();
        assertThat(porelo.started).as("the blocker alone").containsExactly("AA1");
        assertThat(run("ST1").heldBack()).as("the other waits").containsExactly("AA3");

        builds("ST1");
        look();
        reads("ST1");
        assertThat(store.state("AA1")).isEqualTo("Review");
        look();

        assertThat(porelo.started).containsExactly("AA1", "AA1", "AA3");
        assertThat(run("ST1").id()).as("the same run").isEqualTo(run);
        assertThat(run("ST1").plan()).as("the same plan").isEqualTo(plan);
        assertThat(porelo.keys).as("one key each").containsEntry("planner/" + plan, 6);
        assertThat(store.blockers("AA3")).as("the link is gone").isEmpty();
        assertThat(run("ST1").waitedFor())
                .as("the run still knows what it waited for")
                .containsEntry("AA3", List.of("AA1"));
    }

    // Harm: the issue's own text says to wait for its blocker, whose link is gone once it is done,
    // so the agent looks for the blocker's work, finds none on the main branch and ends with none.
    @Test
    void theOrderOfAFreedIssueAndOfItsReworkNameItsBlockerAsDoneAndWhereItsWorkIs() {
        store.blocked("AA3", "AA1");
        final String plan = released("AA1", "AA3");
        porelo.keys.put("planner/" + plan, 9);
        look();
        builds("ST1");
        look();
        reads("ST1");
        look();

        final String done =
                "- AA1, a blocker of AA3, is done: it stands in Review. Its work is in the"
                        + " repository alpha, commit 0123456789abcdef0123456789abcdef01234567 on"
                        + " work/built.";
        assertThat(store.blockers("AA3")).as("the link is gone").isEmpty();
        assertThat(order("AA3", "Building")).contains(done).doesNotContain("Issue AA1");

        ends("ST1", "AA3", "Built.", true);
        look();
        assertThat(order("AA3", "Reading")).as("a reading's order").doesNotContain("a blocker of");
        ends("ST1", "AA3", "Findings:\n1. blocking | - | - | Preserve data", false);

        assertThat(order("AA3", "Reworking")).contains(done);
    }

    // Harm: an issue whose blocker a person built by hand is ordered with a made-up place.
    @Test
    void theOrderNamesABlockerBuiltByHandAsDoneAlone() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        reviewed("AA1", "BB2");
        look();

        assertThat(order("BB2", "Building"))
                .contains("- AA1, a blocker of BB2, is done: it stands in Review.\n")
                .doesNotContain("Its work is in");
    }

    /** The order of the last task offered for an issue in a working state. */
    private String order(final String issue, final String state) {
        final String story = issue.startsWith("BB") ? "ST2" : "ST1";
        return run(story).offers().stream()
                .filter(offer -> offer.binding().state().equals(state))
                .filter(offer -> offer.binding().issues().contains(issue))
                .reduce((left, right) -> right)
                .orElseThrow()
                .arguments()
                .prompt();
    }

    // Harm: the answer to a refused start is taken and nobody is asked any more, yet no task ever
    // starts until the planner itself is started anew.
    @Test
    void aRefusedStartThatIsAnsweredToBeTriedAgainIsSentToPoreloAgain() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 9);
        porelo.refuses = true;
        look();
        look();
        assertThat(porelo.refused).as("asked once, then the person's").containsExactly("AA1");
        assertThat(asks("AA1")).isTrue();

        triedAgain(plan, "AA1");
        look();
        assertThat(porelo.refused).as("sent again").containsExactly("AA1", "AA1");
        assertThat(asks("AA1")).as("refused again, it asks again").isTrue();

        porelo.refuses = false;
        look();
        assertThat(porelo.started).as("nobody answered yet").isEmpty();
        triedAgain(plan, "AA1");
        look();
        assertThat(porelo.started).as("its task").containsExactly("AA1");
    }

    private boolean asks(final String issue) {
        return Objects.requireNonNull(run("ST1").issues().get(issue)).needsYou();
    }

    /** The person's answer to a refused start of the plan. */
    private void triedAgain(final String plan, final String issue) {
        new NeedsYouAnswers(
                        projects, changes, new PlanCallers((project, task) -> null), any -> null)
                .answer(
                        PROJECT,
                        plan,
                        issue,
                        new org.fuin.porelo.planner.core.DeputyAnswers.Asked(
                                org.fuin.porelo.planner.core.DeputyAnswer.RETRY_START,
                                "The provider answers again.",
                                store.board().issue(issue).orElseThrow().version().value(),
                                projects.work(PROJECT)
                                        .snapshot()
                                        .deputy()
                                        .getOrDefault(
                                                org.fuin.porelo.planner.core.work.DeputyItem.key(
                                                        plan, issue),
                                                org.fuin.porelo.planner.core.work.DeputyItem.NONE)
                                        .mark()),
                        Caller.WINDOW);
    }

    // Harm: an issue waits for its blocker's review and is built in a second task, though one agent
    // could go on from one to the other; or its own blocker in the task holds its start, its
    // reading or its restart back.
    @Test
    void anIssueBlockedByAnotherOfItsStoryAndRepositoryIsBuiltInTheSameTask() {
        store.blocked("AA2", "AA1");
        final String plan = released("AA2", "AA1");
        assertThat(wanted(plan)).as("one key for the one task").isEqualTo(1);
        assertThat(run("ST1").heldBack()).as("none waits").isEmpty();
        close();
        serve();
        porelo.keys.put("planner/" + plan, 9);

        look();
        assertThat(porelo.started).as("the blocker first").containsExactly("AA1", "AA2");
        assertThat(porelo.keys).as("one task").containsEntry("planner/" + plan, 8);
        assertThat(store.blockers("AA2")).as("the link stands").containsExactly("AA1");

        builds("ST1");
        look();
        assertThat(store.state("AA1")).isEqualTo("Reading");
        assertThat(store.state("AA2")).isEqualTo("Reading");
        assertThat(porelo.started)
                .as("each is read by itself, neither held by the other")
                .containsExactly("AA1", "AA2", "AA1", "AA2");

        ends("ST1", "AA2", "Findings: none", false);
        assertThat(store.state("AA2")).isEqualTo("Review");
        assertThat(store.blockers("AA2")).as("the link stands").containsExactly("AA1");
        reads("ST1");
        assertThat(store.state("AA1")).isEqualTo("Review");
        assertThat(store.blockers("AA2")).as("the link is gone").isEmpty();
        assertThat(state(plan)).as("the plan is done").isEqualTo(PlanState.ENDED);
    }

    // Harm: a story whose every issue is blocked is refused for good, or asks the person at night.
    @Test
    void aStoryWhoseEveryIssueIsBlockedWaitsAndAsksNobody() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        assertThat(wanted(plan)).isEqualTo(2);

        look();
        assertThat(porelo.started).containsExactly("AA1");
        assertThat(run("ST2").offers()).as("nothing offered yet").isEmpty();
        final ProjectWorkReply waiting = service.getProjectWork(PROJECT);
        assertThat(waiting.needsYou()).as("nobody is asked").isEmpty();
        assertThat(state(plan)).as("waiting is not built").isEqualTo(PlanState.RUNNING);
        assertThat(plans(plan).plan().placements())
                .filteredOn(placed -> placed.group().endsWith("BB2"))
                .as("the plan shows it waiting for its blocker")
                .singleElement()
                .satisfies(
                        placed -> {
                            assertThat(placed.startsNow()).isFalse();
                            assertThat(placed.reason().code()).isEqualTo("BLOCKED_BY");
                        });

        builds("ST1");
        reads("ST1");
        look();

        assertThat(porelo.started).containsExactly("AA1", "AA1", "BB2");
        assertThat(run("ST2").plan()).isEqualTo(plan);
    }

    // Harm: work builds on a blocker whose reading may still send it back.
    @Test
    void theEndOfABlockersBuildingFreesNothingInARunningPlan() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();

        builds("ST1");
        look();

        assertThat(store.state("AA1")).isEqualTo("Reading");
        assertThat(store.blockers("BB2")).as("its link stands").containsExactly("AA1");
        assertThat(porelo.started).as("the build and its reading").containsExactly("AA1", "AA1");
        assertThat(run("ST2").heldBack()).containsExactly("BB2");
        begins("ST1", "AA1");
        assertThat(run("ST1").offers())
                .as("the reading runs")
                .anySatisfy(offer -> assertThat(offer.status()).isEqualTo("STARTED"));
        assertThat(placed(plan, "BB2"))
                .as("the plan keeps no lane for it while its blocker is read")
                .isEqualTo("BLOCKED_BY");
    }

    // Harm: the plan's assistant is told that work waits at the gate which landed long ago, and
    // sends the person there; after an update of the planner it is told so for as long as nothing
    // else happens.
    @Test
    void theAnsweredPlanSaysNobodyWaitsAtAGateOnceTheWorkLandedAndAfterARestartToo()
            throws Exception {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();
        ends("ST1", "AA1", "Built.", false);
        assertThat(answered(plan)).as("its push waits").containsEntry("ST1:AA1", "WAITS_AT_GATE");
        final List<org.fuin.porelo.planner.core.plan.Placement> waiting =
                plans(plan).plan().placements();

        lands("ST1", "AA1");

        assertThat(store.state("AA1")).as("its reading comes next").isEqualTo("Reading");
        assertThat(answered(plan))
                .as("landed, and what waits for it")
                .containsKeys("ST1:AA1", "ST2:BB2")
                .doesNotContainValue("WAITS_AT_GATE");

        // What a planner before this one left in the plan's journal.
        placedAs(plan, waiting);
        assertThat(answered(plan)).as("as left").containsEntry("ST1:AA1", "WAITS_AT_GATE");
        close();
        serve();
        projects.work(PROJECT).allPlans().forEach(each -> each.polled(store.board()));

        assertThat(answered(plan))
                .as("placed anew with the first read of the board")
                .containsKeys("ST1:AA1", "ST2:BB2")
                .doesNotContainValue("WAITS_AT_GATE");
    }

    // Harm: an older run of the story answers for the plan's, so both answers to a reading nobody
    // could read are refused and the issue and its plan stand still for good.
    @Test
    void aReadingNobodyCouldReadGoesToReviewThoughTheStoryHasAnOlderRun() throws Exception {
        final String plan = unreadableBesideAnOlderRun();

        assertThat(chosen("REVIEW_ANYWAY")).as("the answer is taken").isEqualTo(200);

        assertThat(store.state("AA1")).as("where the issue goes").isEqualTo("Review");
        assertThat(state(plan)).as("the plan is done").isEqualTo(PlanState.ENDED);
    }

    // Harm: as above, for the other answer.
    @Test
    void aReadingNobodyCouldReadIsReadAgainThoughTheStoryHasAnOlderRun() throws Exception {
        unreadableBesideAnOlderRun();

        assertThat(chosen("ONE_MORE_ROUND")).as("the answer is taken").isEqualTo(200);
        look();

        assertThat(porelo.started).as("a second reading").containsExactly("AA1", "AA1", "AA1");
        ends("ST1", "AA1", "Findings: none", false);
        assertThat(store.state("AA1")).as("read").isEqualTo("Review");
    }

    // Harm: the issue's answer tells of an older run that read more, so the window takes both
    // answers away and the issue stands still.
    @Test
    void theIssuesAnswerTellsOfTheReadingThatWaitsThoughAnOlderRunReadMore() throws Exception {
        ordered();
        builds("ST1");
        ends("ST1", "AA1", "Nothing to say.", false);
        assertThat(chosen(1, "ONE_MORE_ROUND")).as("the older run reads again").isEqualTo(200);
        ends("ST1", "AA1", "Nothing to say again.", false);
        projects.work(PROJECT).stop("ST1");
        store.moves("AA1", "Backlog");

        final String plan = unreadable();

        assertThat(told("rounds").asInt()).as("the round that waits").isEqualTo(1);
        assertThat(told("readingStopped").asBoolean()).as("it waits for an answer").isTrue();
        assertThat(chosen(1, "REVIEW_ANYWAY")).as("the answer is taken").isEqualTo(200);
        assertThat(state(plan)).as("the plan is done").isEqualTo(PlanState.ENDED);
        assertThat(told("rounds").asInt()).as("else the run that read most").isEqualTo(2);
    }

    /** A member of the work of AA1 as the issue's answer tells it over HTTP. */
    private com.fasterxml.jackson.databind.JsonNode told(final String member) throws Exception {
        final String answer =
                http().perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .get("/projects/" + PROJECT + "/issues/AA1/work")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(answer)
                .path("work")
                .path(member);
    }

    /** Starts the story from the board, in a run of no plan. */
    private void ordered() {
        projects.work(PROJECT)
                .order(
                        "ST1",
                        "Building",
                        new org.fuin.porelo.planner.core.WorkOrder.Decision(
                                "UNATTENDED", Basis.of(store.board()), null, "", 2, null));
    }

    /** A plan whose reading of AA1 nobody could read, in a story once started and stopped. */
    private String unreadableBesideAnOlderRun() {
        ordered();
        projects.work(PROJECT).stop("ST1");
        return unreadable();
    }

    /** A plan whose first reading of AA1 nobody could read. */
    private String unreadable() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 9);
        look();
        builds("ST1");
        look();
        ends("ST1", "AA1", "I found nothing worth a word.", false);
        final NextStep.Progress read =
                Objects.requireNonNull(
                        Objects.requireNonNull(
                                        projects.work(PROJECT)
                                                .snapshot()
                                                .runs()
                                                .get(
                                                        org.fuin.porelo.planner.core.work.RunKeys
                                                                .key("ST1", plan)))
                                .issues()
                                .get("AA1"));
        assertThat(read.reason()).as("why it asks").isEqualTo("INVALID_FINDINGS");
        assertThat(read.rounds().stopped()).as("it waits for an answer").isTrue();
        return plan;
    }

    /** The status a choice on the first reading of AA1 is answered with over HTTP. */
    private int chosen(final String choice) throws Exception {
        return chosen(1, choice);
    }

    private org.springframework.test.web.servlet.MockMvc http() {
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        RunOperations.over(projects, changes))
                .setMessageConverters(AnswerMvc.converters())
                .setControllerAdvice(new Problems(projects.tracker()))
                .addFilters(new AccessFilter(PlannerRun.random()))
                .build();
    }

    /** The status a choice on that reading of AA1 is answered with over HTTP. */
    private int chosen(final int round, final String choice) throws Exception {
        return http().perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                                        "/projects/" + PROJECT + "/issues/AA1/reading")
                                .contentType("application/json")
                                .content(
                                        "{\"story\":\"ST1\",\"round\":"
                                                + round
                                                + ",\"choice\":\""
                                                + choice
                                                + "\",\"comment\":\"\",\"seen\":"
                                                + Seens.of(store.board())
                                                + "}")
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    // Harm: the second reading a plan starts by itself waits for a key nobody knows it lacks.
    @Test
    void aSecondReadingWithoutAKeyLeftSaysSo() {
        starter.close();
        starter = starter(Duration.ZERO);
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 2);
        look();
        builds("ST1");
        look();
        ends("ST1", "AA1", "Findings:\n1. blocking | a.txt | 3 | Broken.\n\nFindings: none", false);

        look();

        assertThat(porelo.started).as("the build and one reading").containsExactly("AA1", "AA1");
        assertThat(run("ST1").issues().get("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(run("ST1").issues().get("AA1").reason())
                .as("what it lacks")
                .isEqualTo("NO_CERTIFIED_KEY");
        assertThat(service.getProjectWork(PROJECT).planStocks())
                .as("the plan asks for keys")
                .extracting(PlanStock::plan, PlanStock::needsYou)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(plan, true));

        porelo.keys.put("planner/" + plan, 1);
        look();
        assertThat(porelo.started).as("with a key it is read").containsExactly("AA1", "AA1", "AA1");
    }

    // Harm: a restart forgets the issue that waits, or starts it twice.
    @Test
    void aRestartBeforeTheBlockersReviewStillStartsTheWaitingIssueOnce() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();
        builds("ST1");
        close();
        serve();

        reads("ST1");
        look();
        close();
        serve();
        look();

        assertThat(porelo.started).containsOnlyOnce("BB2");
        assertThat(run("ST2").plan()).isEqualTo(plan);
    }

    // Harm: an issue that waits for another plan's issue is refused, or starts while that is built.
    @Test
    void aBlockerOfAnotherPlanHoldsTheIssueUntilItsReviewToo() {
        store.blocked("BB2", "AA1");
        final String first = released("AA1");
        final String second = released("BB2");
        porelo.keys.put("planner/" + first, 9);
        porelo.keys.put("planner/" + second, 9);
        look();
        builds("ST1");
        look();
        assertThat(porelo.started).doesNotContain("BB2");

        reads("ST1");
        look();

        assertThat(porelo.started).containsOnlyOnce("BB2");
        assertThat(porelo.keys).containsEntry("planner/" + second, 8);
    }

    // Harm: work starts on a blocker sent back from its review, since its link is gone by then.
    @Test
    void aBlockerSentBackFromReviewBeforeTheIssueStartedHoldsItAgain() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        look();
        builds("ST1");
        look();
        reads("ST1");
        // The stock is empty, so the freed issue is offered and not started.
        look();
        assertThat(run("ST2").heldBack()).as("offered").isEmpty();
        assertThat(store.blockers("BB2")).isEmpty();

        store.moves("AA1", "Reworking");
        porelo.keys.put("planner/" + plan, 9);
        look();
        look();
        assertThat(porelo.started).as("held again").doesNotContain("BB2");
        assertThat(run("ST2").heldBack()).containsExactly("BB2");

        store.moves("AA1", "Review");
        look();
        assertThat(porelo.started).containsOnlyOnce("BB2");
    }

    // Harm: work starts on a blocker sent back from its review, since nobody looked at the waiting
    // issue while the blocker stood there and the link went with its review.
    @Test
    void aBlockerSentBackBeforeAnyRoundSawTheIssueFreeHoldsItAgain() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");

        reviewed("AA1", "BB2");
        close();
        serve();
        store.moves("AA1", "Reworking");
        porelo.keys.put("planner/" + plan, 9);
        look();
        look();
        assertThat(porelo.started).as("held").doesNotContain("BB2");
        assertThat(run("ST2").heldBack()).containsExactly("BB2");

        store.moves("AA1", "Review");
        look();
        assertThat(porelo.started).containsOnlyOnce("BB2");
    }

    // Harm: one of two blockers is sent back while the other is worked, and once that one is done
    // the issue starts on work that is being changed.
    @Test
    void oneOfTwoBlockersSentBackWhileTheOtherIsWorkedHoldsTheIssueAgain() {
        store.blocked("BB2", "AA1", ALONE);
        final String plan = released("AA1", ALONE, "BB2");

        reviewed("AA1", "BB2");
        look();
        store.moves("AA1", "Reworking");
        look();
        reviewed(ALONE, "BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();
        look();
        assertThat(porelo.started).as("held").doesNotContain("BB2");

        store.moves("AA1", "Review");
        look();
        assertThat(porelo.started).containsOnlyOnce("BB2");
    }

    // Harm: an issue that was free once never starts, as a blocker named later and taken off again
    // counts as sent back for good.
    @Test
    void aBlockerNamedLaterAndTakenOffAgainHoldsNothing() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        reviewed("AA1", "BB2");
        look();
        assertThat(run("ST2").heldBack()).as("offered").isEmpty();
        store.moves("AA1", "Reworking");
        look();
        assertThat(run("ST2").heldBack()).containsExactly("BB2");

        store.blocked("BB2", ALONE);
        look();
        store.moves("AA1", "Review");
        look();
        store.blocked("BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();
        look();

        assertThat(store.state(ALONE)).as("never done").isEqualTo("Backlog");
        assertThat(porelo.started).containsOnlyOnce("BB2");
    }

    // Harm: a blocker sent back while the waiting issue's task is being started takes the offer of
    // that task away: the task is nobody's, and the issue starts a second time.
    @Test
    void aBlockerSentBackWhileTheIssueIsBeingStartedLeavesItsTaskItsOffer() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        reviewed("AA1", "BB2");
        porelo.during.put(
                "BB2",
                () -> {
                    store.moves("AA1", "Reworking");
                    projects.work(PROJECT).freed();
                });
        porelo.keys.put("planner/" + plan, 9);

        look();
        assertThat(run("ST2").heldBack()).as("it starts, so it waits for nothing").isEmpty();
        assertThat(run("ST2").offers())
                .as("its one offer stands")
                .singleElement()
                .satisfies(offer -> assertThat(offer.status()).isIn("OFFERED", "STARTED"));
        store.moves("AA1", "Review");
        look();

        assertThat(porelo.started).containsOnlyOnce("BB2");
    }

    // Harm: an issue and its own sub-issue that waits for it hold each other in the plan, so
    // neither ever starts and nobody is told.
    @Test
    void aSubIssueThatWaitsForItsOwnIssueIsWorkedInTheIssuesTask() {
        store.under("AA1", "AA1.1", "alpha");
        store.blocked("AA1.1", "AA1");
        final String plan = released("AA1", "AA1.1");
        porelo.keys.put("planner/" + plan, 9);

        look();
        assertThat(run("ST1").offers()).as("one task").hasSize(1);
        assertThat(porelo.started).as("the issue first").containsExactly("AA1", "AA1.1");
        assertThat(run("ST1").heldBack()).as("none waits").isEmpty();
    }

    // Harm: an issue stays in its building state for a sub-issue that waits for an issue that waits
    // for it, so none of the three goes on and nobody is told.
    @Test
    void aSubIssueThatWaitsForItsOwnIssueThroughAnotherStartsAfterBoth() {
        store.under("AA1", "AA1.1", "alpha");
        store.blocked("BB2", "AA1");
        store.blocked("AA1.1", "BB2");
        final String plan = released("AA1", "BB2", "AA1.1");
        porelo.keys.put("planner/" + plan, 9);
        look();
        assertThat(porelo.started).as("the issue first").containsExactly("AA1");

        builds("ST1");
        look();
        reads("ST1");
        look();
        look();

        assertThat(porelo.started).containsExactly("AA1", "AA1", "BB2");
    }

    // Harm: an issue stays held for a blocker the person took off it.
    @Test
    void anIssueWhoseBlockerThePersonTookAwayStartsAtOnce() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        look();
        begins("ST1", "AA1");

        store.blocked("BB2");
        look();
        look();

        assertThat(porelo.started).containsExactlyInAnyOrder("AA1", "BB2");
    }

    // Harm: an issue of no story never starts, since no story names it once it waits.
    @Test
    void aBlockedIssueOfNoStoryStartsOnceItsBlockerStandsInReview() {
        store.blocked(ALONE, "AA1");
        final String plan = released("AA1", ALONE);
        porelo.keys.put("planner/" + plan, 9);
        look();
        assertThat(porelo.started).containsExactly("AA1");
        builds("ST1");
        reads("ST1");

        look();

        assertThat(porelo.started).containsExactly("AA1", "AA1", ALONE);
        assertThat(run(ALONE).plan()).isEqualTo(plan);
    }

    // Harm: the person is asked for keys of work that a plan they ended never starts.
    @Test
    void aFreedIssueOfAnEndedPlanIsNotOffered() {
        store.blocked("BB2", "AA1");
        final String plan = released("AA1", "BB2");
        final Plan now = Objects.requireNonNull(plans(plan).plan());
        plans(plan).end(now.revision(), PROJECT);

        store.moves("AA1", "Review");
        look();

        assertThat(run("ST2").offers()).isEmpty();
        assertThat(service.getProjectWork(PROJECT).needsYou()).isEmpty();
        assertThat(porelo.started).isEmpty();
    }

    // Harm: a wait opened again since the board was read takes the whole story out of the plan.
    @Test
    void aWaitOnlyTheTrackerKnowsOfAtTheReleaseHoldsItsIssueInTheRun() {
        store.waits.put("AA2", new Wait("example/other#7", false, null));
        final String plan = released("AA1", "AA2");
        porelo.keys.put("planner/" + plan, 9);

        look();
        assertThat(porelo.started).containsExactly("AA1");
        assertThat(run("ST1").heldBack()).containsExactly("AA2");
        assertThat(placed(plan, "AA2"))
                .as("the plan says it waits, though its board knows no wait")
                .isEqualTo("BLOCKED_BY");

        store.waits.clear();
        look();
        assertThat(run("ST1").heldBack()).as("free, so offered").isEmpty();
        assertThat(plans(plan).plan().placements())
                .filteredOn(placed -> placed.group().endsWith("AA2"))
                .as("the repository's one lane still works the other")
                .singleElement()
                .satisfies(placed -> assertThat(placed.reason().code()).isEqualTo("LANE_BUSY"));

        builds("ST1");
        look();
        assertThat(porelo.started).containsOnlyOnce("AA2");
    }

    // Harm: a person's own issue is taken for one that only waits, and an agent works it later.
    @Test
    void aBlockedIssueAPersonWorksIsLeftOutOfItsStorysOrderAndNotHeldBack() {
        store.blocked("AA2", "AA1");
        store.worker("AA2", Worker.MANUAL);

        final List<PlanReleases.Ordered> orders = ordered("AA1", "AA2").orders();

        assertThat(orders)
                .as("the story runs with the agent's issue")
                .singleElement()
                .satisfies(o -> assertThat(o.refused()).isNull());
        assertThat(run("ST1").heldBack()).as("the person's issue waits for nothing").isEmpty();
        assertThat(run("ST1").offers())
                .as("and is offered to no agent")
                .allSatisfy(offer -> assertThat(offer.arguments().issues()).doesNotContain("AA2"));
    }

    /** Puts a plan's stored file, made up by hand, in place of the one the planner wrote. */
    private void older(final String plan, final String stored) throws Exception {
        final Path file =
                state.resolve("porelo-planner")
                        .resolve(PROJECT)
                        .resolve("plans")
                        .resolve(plan)
                        .resolve("plan.json");
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        final var written =
                (tools.jackson.databind.node.ObjectNode)
                        json.readTree(java.nio.file.Files.readAllBytes(file));
        final var old =
                (tools.jackson.databind.node.ObjectNode)
                        json.readTree(PlanFileCodecTest.stored(stored));
        // Only which plan it is, how far it went and when: its form is the stored file's.
        old.set("taken", written.get("taken"));
        old.set("oldest", written.get("oldest"));
        final var from = (tools.jackson.databind.node.ObjectNode) written.get("plan");
        final var to = (tools.jackson.databind.node.ObjectNode) old.get("plan");
        for (final String name : List.of("id", "revision", "started", "saves")) {
            to.set(name, from.get(name));
        }
        ((tools.jackson.databind.node.ObjectNode) to.get("bounds"))
                .set("end", from.get("bounds").get("end"));
        java.nio.file.Files.write(file, json.writeValueAsBytes(old));
    }

    // Harm: after an update the running plan is gone and its issues never start, or its assistant
    // goes past the limits the person set.
    @Test
    void aRunningPlanAnOlderPlannerStoredGoesOnWithinThePersonsLimits() throws Exception {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 9);
        close();
        older(plan, "version-1-before-the-persons-limits.json");

        serve();
        look();

        assertThat(state(plan)).as("it goes on").isEqualTo(PlanState.RUNNING);
        assertThat(porelo.started).as("its issues").containsExactlyInAnyOrder("AA1", "BB2");
        for (final org.fuin.porelo.planner.core.plan.AssistantChange more :
                List.of(
                        new org.fuin.porelo.planner.core.plan.AssistantChange.WipLimit(3L),
                        new org.fuin.porelo.planner.core.plan.AssistantChange.SubAgents(
                                "alpha", 2))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () ->
                                    plans(plan)
                                            .changeInputs(
                                                    new Plans.InputCall(
                                                            more,
                                                            "It took longer.",
                                                            plans(plan).plan().revision()),
                                                    work ->
                                                            new org.fuin.porelo.planner.core
                                                                    .TaskRole(
                                                                    "assistant-1",
                                                                    new org.fuin.porelo.planner.core
                                                                            .Role(
                                                                            "assistant",
                                                                            org.fuin.porelo.planner
                                                                                    .core.Role.End
                                                                                    .HANDS_BACK_RESULT,
                                                                            org.fuin.porelo.planner
                                                                                    .core.Role
                                                                                    .Workspace.NONE,
                                                                            false,
                                                                            true,
                                                                            List.of(
                                                                                    org.fuin.porelo
                                                                                            .planner
                                                                                            .core
                                                                                            .Role
                                                                                            .Right
                                                                                            .REPORT,
                                                                                    org.fuin.porelo
                                                                                            .planner
                                                                                            .core
                                                                                            .Role
                                                                                            .Right
                                                                                            .PLAN)),
                                                                    null,
                                                                    plan),
                                                    org.fuin.porelo.planner.core.DeputyAnswers.Hold
                                                            .GOES_ON,
                                                    store.board(),
                                                    PROJECT))
                    .as("the assistant asks for more: " + more)
                    .isInstanceOfSatisfying(
                            org.fuin.porelo.planner.core.WorkRefusal.class,
                            refused -> assertThat(refused.name()).isEqualTo("BoundReached"));
        }
    }

    // Harm: a plan that cannot be read fills the log every few seconds, or holds up every other.
    @Test
    void aPlanThatCannotBeReadIsToldOnceAStartAndTheOtherPlanGoesOn() throws Exception {
        final String unread = released("AA1");
        final String other = released("BB2");
        final String joined = released(ALONE);
        porelo.keys.put("planner/" + other, 9);
        close();
        older(unread, "version-1-with-its-scope-by-story.json");
        older(joined, "version-1-with-its-scope-by-story.json");
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger("org.fuin.porelo.planner");
        log.addAppender(lines);
        try {
            serve();
            leftOver(unread, joined);
            Objects.requireNonNull(projects.work(PROJECT).splits()).saves(new NothingToMake());
            for (int pass = 0; pass < 3; pass++) {
                look();
                // The run of ST1 names the plan not read.
                service.getStoryWork(PROJECT, "ST1");
                service.getProjectWork(PROJECT);
                projects.work(PROJECT).clearEndedMarks();
                projects.work(PROJECT).looked(null);
                projects.work(PROJECT).allPlans().forEach(Plans::saved);
                projects.work(PROJECT).draftAnalysesAccepted();
            }
            // A change of a run of the plan not read, whose events wait in the work record.
            begins("ST1", "AA1");
            begins("ST2", "BB2");
        } finally {
            log.detachAppender(lines);
        }

        assertThat(porelo.started).as("the other plan's task").contains("BB2");
        assertThat(lines.list)
                .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filteredOn(
                        line ->
                                line.contains(unread)
                                        || line.contains(joined)
                                        || line.contains("older form"))
                .as("one line for each plan not read")
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).contains("version 1").contains("older form"))
                .anySatisfy(line -> assertThat(line).contains(unread))
                .anySatisfy(line -> assertThat(line).contains(joined));
    }

    /** The saves of a split whose issues all stand already. */
    private static final class NothingToMake implements org.fuin.porelo.planner.core.SplitSaves {
        @Override
        public Fate make(final String group, final NewIssue issue) {
            throw new AssertionError("the split's issue stands");
        }

        @Override
        public Fate found(
                final String group, final NewIssue issue, final java.util.Set<String> others) {
            throw new AssertionError("the split's issue stands");
        }

        @Override
        public Fate placed(final String group, final String issue, final boolean first) {
            throw new AssertionError("the split's issue is placed");
        }
    }

    /**
     * What a stop left of plans now unread: the note of a release of one, a join of a new issue and
     * a split of a story of another.
     */
    private void leftOver(final String released, final String joined) {
        final java.util.function.Supplier<String> drawn =
                () -> java.util.UUID.randomUUID().toString();
        records.open(PROJECT, "https://example.org/store.git", null)
                .locked(
                        session -> {
                            final org.fuin.porelo.planner.core.work.Snapshot now = session.read();
                            session.write(
                                    now.withMarkings(
                                            now.generation() + 1,
                                            Map.of(
                                                    released,
                                                    new org.fuin.porelo.planner.core.work.Marking(
                                                            List.of(drawn.get()), List.of("AA1")),
                                                    joined,
                                                    new org.fuin.porelo.planner.core.work.Marking(
                                                            List.of(drawn.get()),
                                                            List.of("BB2"),
                                                            new org.fuin.porelo.planner.core.work
                                                                    .Marking.Joining(
                                                                    "ST2", List.of("BB2"))))));
                            final org.fuin.porelo.planner.core.work.Snapshot noted = session.read();
                            final String split = drawn.get();
                            session.write(
                                    noted.withSplits(
                                            noted.generation() + 1,
                                            Map.of(
                                                    split,
                                                    new org.fuin.porelo.planner.core.work
                                                            .StorySplit(
                                                            split,
                                                            joined,
                                                            "ST2",
                                                            "assistant",
                                                            "key-1",
                                                            "Too large.",
                                                            1,
                                                            "digest",
                                                            List.of(
                                                                    new org.fuin.porelo.planner.core
                                                                            .work.StorySplit.Part(
                                                                            drawn.get(),
                                                                            "",
                                                                            "",
                                                                            "alpha",
                                                                            30,
                                                                            "BB2",
                                                                            null,
                                                                            true)),
                                                            null,
                                                            false))));
                            return true;
                        });
    }

    /**
     * One round of the place watch, what unstarted offers took given back and what is free offered,
     * then one pass of the starter.
     */
    private void look() {
        projects.work(PROJECT).giveBack();
        projects.work(PROJECT).freed();
        starter.pass(PROJECT);
    }

    /** Moves a blocker into review, which takes its link off the issue, as each save is told. */
    private void reviewed(final String blocker, final String waiting) {
        store.moves(blocker, "Review");
        store.blocked(
                waiting,
                store.blockers(waiting).stream()
                        .filter(id -> !id.equals(blocker))
                        .toArray(String[]::new));
        projects.work(PROJECT).looked(null);
    }

    /** The code of the reason the plan places an issue with. */
    private String placed(final String plan, final String issue) {
        return Objects.requireNonNull(plans(plan).plan()).placements().stream()
                .filter(placed -> placed.group().endsWith(issue))
                .findFirst()
                .orElseThrow()
                .reason()
                .code();
    }

    /** The reason of each group as the plan is answered over HTTP with its placements. */
    private Map<String, String> answered(final String plan) throws Exception {
        final org.springframework.mock.web.MockHttpServletResponse answer =
                org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                                new PlanController(new PlanService(projects, changes)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build()
                        .perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .get(
                                                "/projects/"
                                                        + PROJECT
                                                        + "/plans/"
                                                        + plan
                                                        + "?placements=true")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
        final Map<String, String> reasons = new HashMap<>();
        tools.jackson.databind.json.JsonMapper.builder()
                .build()
                .readTree(answer.getContentAsString())
                .path("placements")
                .forEach(
                        placed ->
                                reasons.put(
                                        placed.path("group").asString(),
                                        placed.path("reason").path("code").asString()));
        return reasons;
    }

    /** Writes placements into the plan's journal as they once stood. */
    private void placedAs(
            final String plan, final List<org.fuin.porelo.planner.core.plan.Placement> placements) {
        final PlanFileCodec codec = new PlanFileCodec();
        org.fuin.porelo.planner.core.plan.PlanWrites.placements(
                        plans(plan).plan(),
                        new org.fuin.porelo.planner.core.plan.PlanPlacements.Schedule(
                                placements, Map.of(), Map.of(), Map.of()),
                        0,
                        java.time.Instant.now())
                .forEach(
                        event ->
                                records.open(PROJECT, "https://example.org/store.git", null)
                                        .commitPlan(
                                                plan,
                                                revision ->
                                                        codec.line(event.withRevision(revision))));
    }

    /** Reports that the work the issue's ended task handed in landed. */
    private void lands(final String story, final String issue) {
        final Offer built =
                run(story).offers().stream()
                        .filter(offer -> offer.status().equals("ENDED"))
                        .filter(offer -> offer.binding().issues().contains(issue))
                        .findFirst()
                        .orElseThrow();
        service.taskEvent(
                PROJECT,
                Objects.requireNonNull(built.task()),
                new Report(
                        built.id(),
                        Event.LANDED,
                        Objects.requireNonNull(built.containerId()),
                        Objects.requireNonNull(built.machine()),
                        null,
                        List.of(
                                new NextStep.Landing(
                                        "work/built",
                                        "refs/landed/task/work/built",
                                        "origin/landed/task/work/built",
                                        "0123456789abcdef0123456789abcdef01234567"))));
    }

    /** Ends the building of the story's started task, its work landed. */
    private void builds(final String story) {
        ends(story, "AA1", "Built.", true);
    }

    /** Starts the reading of the story's built issue, and ends it with no finding. */
    private void reads(final String story) {
        starter.pass(PROJECT);
        ends(story, "AA1", "Findings: none", false);
    }

    private Run run(final String story) {
        return Objects.requireNonNull(projects.work(PROJECT).work(story));
    }

    private long wanted(final String plan) {
        return Objects.requireNonNull(service.getProjectWork(PROJECT).planStocks()).stream()
                .filter(stock -> stock.plan().equals(plan))
                .findFirst()
                .orElseThrow()
                .keysWanted();
    }

    private PlanState state(final String plan) {
        return Objects.requireNonNull(plans(plan).plan()).state();
    }

    private Plans plans(final String id) {
        return Objects.requireNonNull(projects.work(PROJECT).plans(id));
    }

    /** Drafts the issues and releases the draft, every order taken; answers the plan's id. */
    private String released(final String... issues) {
        final PlanReleases.Released released = ordered(issues);
        assertThat(released.orders())
                .as("every order was taken")
                .allSatisfy(order -> assertThat(order.refused()).isNull());
        return released.plan().id();
    }

    private PlanReleases.Released ordered(final String... issues) {
        final PlanReleases releases = projects.work(PROJECT).releases();
        final List<Scope.Entry> entries = new ArrayList<>();
        for (final String issue : issues) {
            entries.add(
                    new Scope.Entry(
                            issue,
                            store.board().stories().stream()
                                    .filter(
                                            story ->
                                                    story.issues().contains(issue)
                                                            || story.issues()
                                                                    .contains(parent(issue)))
                                    .map(Story::id)
                                    .findFirst()
                                    .orElse(null)));
        }
        final PlanReleases.Draft draft = releases.create(new Scope(entries), PROJECT);
        assertThat(draft.checks()).as("the draft may be released").isEmpty();
        return releases.release(
                plans(draft.plan().id()),
                draft.plan().revision(),
                new PlanDrafts.Given(draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                PROJECT);
    }

    /** The issue a sub-issue belongs to, or the issue itself. */
    private String parent(final String issue) {
        return Objects.requireNonNullElse(store.board().issue(issue).orElseThrow().parent(), issue);
    }

    /** Reports the start of the task of an issue's offer. */
    private void begins(final String story, final String issue) {
        final Offer at =
                run(story).offers().stream()
                        .filter(offer -> offer.status().equals("OFFERED"))
                        .filter(offer -> offer.binding().issues().contains(issue))
                        .findFirst()
                        .orElseThrow();
        service.taskEvent(
                PROJECT,
                "task-" + at.id(),
                new Report(at.id(), Event.STARTED, "box-1", "workstation", null));
    }

    /**
     * Reports the end of the task at work on an issue, its work landed where it built something.
     */
    private void ends(
            final String story, final String issue, final String answer, final boolean landed) {
        final Offer at =
                run(story).offers().stream()
                        .filter(
                                offer ->
                                        offer.status().equals("OFFERED")
                                                || offer.status().equals("STARTED"))
                        .filter(offer -> offer.binding().issues().contains(issue))
                        .findFirst()
                        .orElseThrow();
        final String task = at.task() == null ? "task-" + at.id() : at.task();
        if (at.task() == null) {
            service.taskEvent(
                    PROJECT,
                    task,
                    new Report(at.id(), Event.STARTED, "box-1", "workstation", null));
        }
        final NextStep.Landing built =
                new NextStep.Landing(
                        "work/built",
                        "refs/landed/task/work/built",
                        "origin/landed/task/work/built",
                        "0123456789abcdef0123456789abcdef01234567");
        service.taskEvent(
                PROJECT,
                task,
                new Report(
                        at.id(),
                        Event.ENDED,
                        Objects.requireNonNullElse(at.containerId(), "box-1"),
                        Objects.requireNonNullElse(at.machine(), "workstation"),
                        new Ended(
                                java.time.Instant.EPOCH.toString(),
                                true,
                                "",
                                answer,
                                0,
                                landed ? List.of(built) : List.of(),
                                null)));
    }

    /** Starts a task only for a key left in the stock the start names, and remembers its issues. */
    private static final class Porelo implements PoreloStarts, KeyStocks {
        final Map<String, Integer> keys = new HashMap<>();
        final List<String> started = new ArrayList<>();

        /** Whether it refuses each start, and the issues of those it refused. */
        volatile boolean refuses;

        final List<String> refused = new ArrayList<>();

        /** What happens while the task of an issue is being started, by the issue. */
        final Map<String, Runnable> during = new HashMap<>();

        final List<TaskRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public synchronized Outcome start(final PoreloStarts.Offer offer) {
            if (refuses) {
                refused.addAll(offer.offered().task().issues());
                return new Outcome.Refused(
                        new Refusal.Other("ProviderUnreachable", List.of(), "No answer."));
            }
            final String purpose = java.util.Objects.requireNonNull(offer.certifiedAhead());
            final int left = keys.getOrDefault(purpose, 0);
            if (left == 0) {
                return new Outcome.Refused(new Refusal.NoCertifiedKey(PROJECT, purpose));
            }
            keys.put(purpose, left - 1);
            started.addAll(offer.offered().task().issues());
            offer.offered().task().issues().stream()
                    .map(during::get)
                    .filter(Objects::nonNull)
                    .forEach(Runnable::run);
            final String task = "task-" + started.size();
            records.add(
                    new TaskRecord(
                                    task,
                                    task,
                                    PROJECT,
                                    offer.offered().task().repository(),
                                    List.of(),
                                    java.time.Instant.now(),
                                    null,
                                    null,
                                    List.of(),
                                    null,
                                    null,
                                    null,
                                    offer.offered().offer(),
                                    null)
                            .withTokens(new TaskTokens(1L, 1, 0)));
            return new Outcome.Started(task);
        }

        @Override
        public synchronized StockLeft left(final String project, final String purpose) {
            return new StockLeft.Count(keys.getOrDefault(purpose, 0));
        }

        @Override
        public synchronized EndStock end(final String project, final String purpose) {
            keys.remove(purpose);
            return new EndStock.Done();
        }
    }

    private static WorkRule rule(
            final List<String> from, final @Nullable String then, final @Nullable String blocked) {
        return new WorkRule(
                from,
                "Review",
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("UNATTENDED"),
                "Work on {story}: {issues}; {tasks}",
                Map.of("codex", "model-a"),
                Roles.forRule(blocked, null));
    }

    private static final Work RULES =
            new Work(
                    Map.of(
                            "Building",
                            rule(List.of("Backlog"), "Reading", null),
                            "Reading",
                            rule(List.of("Building", "Reworking"), null, "Reworking"),
                            "Reworking",
                            rule(List.of("Reading"), "Reading", null)),
                    List.of());

    /**
     * A story of three issues in two repositories, one of one issue, and an issue of no story, with
     * the links between them as a test sets them.
     */
    private static final class Store implements PlanningStore {
        /** What an issue waits on as the tracker answers it now, which the board does not hold. */
        final Map<String, Wait> waits = new ConcurrentHashMap<>();

        private Board board =
                new Board(
                        new Revision("board@1"),
                        new Workflow(
                                        List.of(
                                                "Backlog",
                                                "Building",
                                                "Reading",
                                                "Reworking",
                                                "Review",
                                                "Done"),
                                        List.of(),
                                        List.of("Done"),
                                        WORKING)
                                .marked(WORKING, "Review"),
                        List.of(story("ST1", "AA1", "AA2", "AA3"), story("ST2", "BB2")),
                        List.of(
                                issue("AA1", "alpha"),
                                issue("AA2", "alpha"),
                                issue("AA3", "beta"),
                                issue("BB2", "beta"),
                                issue(ALONE, "delta")),
                        ProjectRepository.named(List.of("project", "alpha", "beta", "delta")),
                        List.of(),
                        true);

        private static Story story(final String id, final String... issues) {
            return new Story(id, "Story " + id, "Backlog", "High", null, List.of(issues), "", null);
        }

        private static Issue issue(final String id, final String repository) {
            // A tracker's board, on which an issue of no story is worked under its mention.
            return new Issue(
                            id,
                            repository,
                            "Issue " + id,
                            "Backlog",
                            null,
                            List.of(),
                            null,
                            null,
                            "",
                            Worker.AGENT,
                            Risk.ORDINARY,
                            30.0,
                            null)
                    .withNames(
                            new org.fuin.porelo.planner.store.ItemNames(
                                    id, id, "example-org/" + id));
        }

        String state(final String id) {
            return board().issue(id).orElseThrow().state();
        }

        List<String> blockers(final String id) {
            return board().issue(id).orElseThrow().blockedBy();
        }

        synchronized void blocked(final String id, final String... by) {
            final Issue was = board.issue(id).orElseThrow();
            replace(with(was, List.of(by), was.worker(), was.parent()));
        }

        /** Adds a sub-issue of an issue, in the repository given. */
        synchronized void under(final String parent, final String id, final String repository) {
            final List<Issue> issues = new ArrayList<>(board.issues());
            issues.add(with(issue(id, repository), List.of(), Worker.AGENT, parent));
            board =
                    new Board(
                            new Revision(board.revision().value() + "+"),
                            board.workflow(),
                            board.stories(),
                            issues,
                            board.repositories(),
                            List.of(),
                            true);
        }

        synchronized void worker(final String id, final Worker worker) {
            final Issue was = board.issue(id).orElseThrow();
            replace(with(was, was.blockedBy(), worker, was.parent()));
        }

        void moves(final String id, final String state) {
            save(null, new Writes(Map.of(id, state), Map.of()));
        }

        private void replace(final Issue issue) {
            board =
                    new Board(
                            new Revision(board.revision().value() + "+"),
                            board.workflow(),
                            board.stories(),
                            board.issues().stream()
                                    .map(i -> i.id().equals(issue.id()) ? issue : i)
                                    .toList(),
                            board.repositories(),
                            List.of(),
                            true);
        }

        private static Issue with(
                final Issue i,
                final List<String> by,
                final Worker worker,
                final @Nullable String parent) {
            return new Issue(
                            i.id(),
                            i.repository(),
                            i.title(),
                            i.state(),
                            i.size(),
                            by,
                            parent,
                            i.link(),
                            i.text(),
                            worker,
                            i.risk(),
                            i.estimate(),
                            i.minutes(),
                            i.priority(),
                            i.warnings(),
                            i.waitsOn(),
                            i.version(),
                            i.labels(),
                            i.stateSince(),
                            i.created(),
                            i.plan())
                    .withNames(i.names());
        }

        @Override
        public Map<String, List<Wait>> waitsNow(final Collection<String> issues) {
            final Map<String, List<Wait>> now = new HashMap<>();
            for (final String id : issues) {
                final Wait wait = waits.get(id);
                now.put(id, wait == null ? List.of() : List.of(wait));
            }
            return now;
        }

        @Override
        public boolean keepsPlanMarks() {
            return true;
        }

        @Override
        public synchronized Board board() {
            return board;
        }

        @Override
        public Optional<Revision> held() {
            return Optional.of(board().revision());
        }

        @Override
        public Board refresh() {
            return board();
        }

        @Override
        public synchronized Board save(final @Nullable Revision revision, final Writes writes) {
            board = PlanDraftHttpTest.written(board, writes);
            return board;
        }

        @Override
        public synchronized Board setBlockedBy(
                final Basis basis,
                final String issue,
                final List<String> blockedBy,
                final Recheck recheck) {
            blocked(issue, blockedBy.toArray(new String[0]));
            return board;
        }
    }
}
