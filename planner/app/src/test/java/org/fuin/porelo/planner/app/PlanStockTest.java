package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.fuin.porelo.contracts.planner.PlanStock;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.contracts.planner.StoryWorkProposalRequest;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.FakeTaskLookup;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The one stock of certified keys of a released plan: the tasks of all its stories and issues of no
 * story draw from it, over a Porelo that starts a task only for a key of the stock named.
 */
@org.junit.jupiter.api.Timeout(60)
class PlanStockTest {

    private static final String PROJECT = "project";

    /** An issue of no story, named as a tracker names it. */
    private static final String ALONE = "delta#4";

    private static final List<String> WORKING = List.of("Building", "Reading", "Reworking");

    private final Porelo porelo = new Porelo();
    private final WorkRecord records = new WorkRecord(Map.of(), true);
    private final Store store = new Store();
    private final FakeTaskLookup lookup = new FakeTaskLookup();

    /** What is known of the installation, set by the test. */
    private volatile Installation.Fact installation = Installation.Fact.ready();

    /** Porelo's task records as the planner reads them, set by the test. */
    private PlanListService.Records tasks = (project, since) -> List.copyOf(porelo.records);

    private Projects projects;
    private ChangesRegistry changes;
    private WorkService service;
    private OfferStarter starter;

    @BeforeEach
    void serve() {
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> RULES),
                        records,
                        new RunnerQueues(),
                        PlanVelocities.NONE,
                        () -> installation);
        projects.put(PROJECT, "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new WorkService(projects, changes, new TaskHelds(), RunStops.unavailable(), porelo);
        starter = starts();
    }

    private OfferStarter starts() {
        return new OfferStarter(
                projects,
                service,
                porelo,
                lookup,
                service.stockEnds(),
                StartsHolds.Held.None::new,
                Duration.ofHours(1),
                Duration.ofMillis(300),
                // Each pass of these tests is the test's own.
                Duration.ofHours(1),
                () -> true,
                (project, since) -> tasks.since(project, since));
    }

    @AfterEach
    void close() {
        starter.close();
        changes.close();
        projects.forgetAll();
    }

    // Harm: a released plan waits for a release of each of its stories, so it never runs by itself.
    @Test
    void everyStoryAndIssueOfAReleasedPlanStartsFromThePlansOneStock() {
        final String plan = released("AA1", "BB2", "CC3", ALONE);
        starter.pass(PROJECT);
        assertThat(porelo.started).as("nothing starts without a key").isEmpty();
        final ProjectWorkReply before = service.getProjectWork(PROJECT);
        assertThat(before.planStocks())
                .as("the keys are counted once, for the plan")
                .singleElement()
                .satisfies(
                        stock -> {
                            assertThat(stock.plan()).isEqualTo(plan);
                            assertThat(stock.keysWanted()).isEqualTo(4);
                            assertThat(stock.keysLeft()).isZero();
                        });
        assertThat(before.runs())
                .as("each run names the plan and no keys of its own")
                .hasSize(4)
                .allSatisfy(
                        run -> {
                            assertThat(run.plan()).isEqualTo(plan);
                            assertThat(run.keysLeft()).isNull();
                        });

        porelo.keys.put("planner/" + plan, 4);
        starter.pass(PROJECT);

        assertThat(porelo.started)
                .as("the three stories and the issue of no story, one key each")
                .containsExactlyInAnyOrder("alpha", "beta", "gamma", "delta");
        assertThat(porelo.keys).as("all four drawn").containsEntry("planner/" + plan, 0);
    }

    // Harm: a plan released for the night stands still after its first tasks, since nobody is there
    // to certify keys for the readings and the rework.
    @Test
    void aReadingAReworkAndASecondReadingDrawFromTheKeysCertifiedAtTheRelease() {
        final String plan = released("AA1", "BB2");
        // What the release proposes: two first tasks, and for each issue one and twice its two
        // rounds.
        porelo.keys.put("planner/" + plan, 12);
        starter.pass(PROJECT);
        ends("Built.", true);
        starter.pass(PROJECT);
        ends("Findings:\n1. blocking | - | - | Preserve data", false);
        starter.pass(PROJECT);
        ends("Built.", true);
        starter.pass(PROJECT);

        assertThat(porelo.started)
                .as("the two builds, then the first's reading, rework and second reading")
                .containsExactlyInAnyOrder("alpha", "beta", "alpha", "alpha", "alpha");
        assertThat(porelo.keys).as("one key each").containsEntry("planner/" + plan, 7);
        assertThat(service.getProjectWork(PROJECT).needsYou()).as("nobody is asked").isEmpty();
    }

    // Harm: one story that is stopped takes the keys of every other story of its plan.
    @Test
    void aStoppedStoryLeavesThePlansStockToTheOthersAndThePlansEndEndsItOnce() {
        final String plan = released("AA1", "BB2");
        service.stopStoryWork(
                PROJECT,
                "ST1",
                new org.fuin.porelo.planner.core.ShownRun(null, null, null),
                given -> java.util.Set.of());
        starter.pass(PROJECT);
        assertThat(porelo.ended).as("the plan goes on").doesNotContain("planner/" + plan);

        porelo.keys.put("planner/" + plan, 2);
        starter.pass(PROJECT);
        assertThat(porelo.started).as("the other story").containsExactly("beta");

        end(plan);
        starter.pass(PROJECT);
        starter.pass(PROJECT);

        assertThat(porelo.ended)
                .as("the plan's stock ends with the plan, once")
                .containsOnlyOnce("planner/" + plan);
    }

    // Harm: a plan starts tasks with the keys the person released for another plan.
    @Test
    void twoPlansAtOnceDrawEachFromItsOwnStock() {
        final String one = released("AA1");
        final String two = released("BB2");
        porelo.keys.put("planner/" + one, 5);

        starter.pass(PROJECT);

        assertThat(porelo.started).as("the plan with keys alone").containsExactly("alpha");
        assertThat(porelo.keys).containsEntry("planner/" + one, 4);
        assertThat(service.getProjectWork(PROJECT).planStocks())
                .as("each plan's own numbers")
                .anySatisfy(
                        stock -> {
                            assertThat(stock.plan()).isEqualTo(two);
                            assertThat(stock.keysWanted()).isEqualTo(1);
                            assertThat(stock.keysLeft()).isZero();
                        });
    }

    // Harm: the person releases a plan for fewer repositories than its stories need, or for a
    // count of tasks that does not add up to the keys its stock wants.
    @Test
    void aPlansStockNamesEachRepositoryOfAllItsStoriesOnceWithWhatAddsUpToItsKeysWanted() {
        final String plan = released("AA1", "BB2", "CC3", ALONE);
        porelo.keys.put("planner/" + plan, 1);
        porelo.releases.put(
                "planner/" + plan,
                new ArrayList<>(List.of(new KeyStocks.Release(java.util.Set.of("alpha"), false))));

        final org.fuin.porelo.contracts.planner.PlanStock stock =
                service.getProjectWork(PROJECT).planStocks().getFirst();

        assertThat(stock.releaseRepositories())
                .as("each repository of the plan once by Porelo's key, in the order of the names")
                .extracting(
                        org.fuin.porelo.contracts.planner.ReleaseRepository::repository,
                        org.fuin.porelo.contracts.planner.ReleaseRepository::wanted,
                        org.fuin.porelo.contracts.planner.ReleaseRepository::left)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", 1L, 1L),
                        org.assertj.core.groups.Tuple.tuple("key-b", 1L, 0L),
                        org.assertj.core.groups.Tuple.tuple("delta", 1L, 0L),
                        org.assertj.core.groups.Tuple.tuple("gamma", 1L, 0L));
        assertThat(
                        stock.releaseRepositories().stream()
                                .mapToLong(
                                        org.fuin.porelo.contracts.planner.ReleaseRepository::wanted)
                                .sum())
                .as("the tasks wanted add up to the stock's keys wanted")
                .isEqualTo(stock.keysWanted());
        assertThat(stock.wholeProject()).as("no task reads every repository").isFalse();
    }

    // Harm: a story whose released tasks all started is told as one never released, so the person
    // is
    // asked for a first release instead of for more; the record keeps the end over a restart, as
    // WorkRecordTest reads it back.
    @Test
    void theEndOfTheReleaseARunSawStandsInItsAnswer() {
        order("ST2");
        final String run = projects.work(PROJECT).work("ST2").id();
        assertThat(runOf("ST2").lastReleaseEnd()).as("none seen before a Start").isNull();
        porelo.keys.put("planner/" + run, 1);
        porelo.ends.put("planner/" + run, java.time.Instant.parse("2026-12-21T18:00:00Z"));
        starter.pass(PROJECT);
        assertThat(porelo.started).as("its task started").containsExactly("beta");

        assertThat(runOf("ST2").lastReleaseEnd())
                .as("the end it saw when it sent the Start")
                .isEqualTo("2026-12-21T18:00:00Z");
        assertThat(projects.work(PROJECT).work("ST2").lastReleaseEnd())
                .as("kept with the run in the work record")
                .isEqualTo("2026-12-21T18:00:00Z");
    }

    // Harm: keys released for another repository run out unused, and the story reads as never
    // released.
    @Test
    void theEndOfAReleaseNoStartDrewFromStandsInTheRunsAnswerToo() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.releases.put(
                "planner/" + plan,
                new ArrayList<>(List.of(new KeyStocks.Release(java.util.Set.of("beta"), false))));
        porelo.ends.put("planner/" + plan, java.time.Instant.parse("2026-12-21T18:00:00Z"));
        starter.pass(PROJECT);
        porelo.keys.put("planner/" + plan, 0);
        porelo.releases.remove("planner/" + plan);
        porelo.ends.remove("planner/" + plan);
        starter.pass(PROJECT);

        assertThat(porelo.started).as("no key fitted the story's task").isEmpty();
        assertThat(runOf("ST1").lastReleaseEnd())
                .as("the end of the key read while it waited")
                .isEqualTo("2026-12-21T18:00:00Z");
    }

    private org.fuin.porelo.contracts.planner.ProjectWorkRun runOf(final String story) {
        return service.getProjectWork(PROJECT).runs().stream()
                .filter(run -> run.story().equals(story))
                .findFirst()
                .orElseThrow();
    }

    // Harm: while the planner holds no board, the person reads that a plan's release names no
    // repository at all, where it is only not known yet.
    @Test
    void aPlansStockNamesNoRepositoriesWhileNoBoardIsHeldRatherThanNone() {
        final String plan = released("AA1", "BB2");
        store.holdsNone = true;

        final org.fuin.porelo.contracts.planner.PlanStock stock =
                service.getProjectWork(PROJECT).planStocks().getFirst();

        assertThat(stock.plan()).isEqualTo(plan);
        assertThat(stock.releaseRepositories()).as("not known, never none").isNull();
        assertThat(stock.wholeProject()).as("nor whether a task reads them all").isNull();
    }

    // Harm: a story of a plan whose repository no key is released for takes its issues, is
    // refused and gives them back at each pass, or holds back the plan's other stories.
    @Test
    void aStoryNotReleasedWaitsTakingNothingWhileTheOtherGoesOnAndStartsOnceReleased() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        porelo.releases.put(
                "planner/" + plan,
                new ArrayList<>(
                        List.of(
                                new KeyStocks.Release(java.util.Set.of("alpha"), false),
                                new KeyStocks.Release(java.util.Set.of("alpha"), false))));

        starter.pass(PROJECT);
        // The plan places its next group once the record names the task just started.
        begins("AA1");
        starter.pass(PROJECT);
        starter.pass(PROJECT);

        assertThat(porelo.started).as("the story released starts alone").containsExactly("alpha");
        assertThat(porelo.asked)
                .as("no Start is sent for the other")
                .extracting(offer -> offer.offered().task().repository())
                .containsExactly("alpha");
        assertThat(store.board().issue("BB2").orElseThrow().state())
                .as("its issue stays where it stands, with no take and no give-back")
                .isEqualTo("Backlog");

        porelo.releases.put(
                "planner/" + plan,
                new ArrayList<>(List.of(new KeyStocks.Release(java.util.Set.of("beta"), false))));
        starter.pass(PROJECT);

        assertThat(porelo.started)
                .as("once a key fits it starts at the next pass, without a press")
                .containsExactly("alpha", "beta");
    }

    // Harm: the person is asked to release a repository for a plan they ended, which starts
    // nothing.
    @Test
    void anEndedPlanAsksForNoRelease() {
        final String plan = released("AA1");
        final WorkRun work = projects.work(PROJECT);
        work.keyMissing(
                org.fuin.porelo.planner.core.work.RunKeys.of(work.work("ST1")),
                work.work("ST1").offers().getFirst().id(),
                WorkRun.NOT_RELEASED);
        assertThat(service.getProjectWork(PROJECT).planStocks())
                .as("a release is asked for the plan")
                .extracting(PlanStock::needsYou)
                .containsExactly(true);
        assertThat(service.itemsAskingPerson(PROJECT)).as("and counted").isEqualTo(1);

        end(plan);

        assertThat(service.getProjectWork(PROJECT).needsYou()).as("nobody is asked").isEmpty();
        assertThat(service.itemsAskingPerson(PROJECT)).as("nor counted").isZero();
    }

    // Harm: eight issues of one plan without a released task are eight rows, each with its own
    // press, where the person releases the plan once.
    @Test
    void theIssuesOfOnePlanWaitingForAKeyAreOneItemAndTwoPlansAreTwo() {
        for (int each = 1; each <= 3; each++) {
            store.add("ST1", "AA" + (4 + each), "alpha");
            store.add("ST2", "BB" + (4 + each), "beta");
        }
        final PlanReleases releases = projects.work(PROJECT).releases();
        final PlanReleases.Draft draft =
                releases.create(
                        scope("AA1", "AA5", "AA6", "AA7", "BB2", "BB5", "BB6", "BB7"), PROJECT);
        final String plan = draft.plan().id();
        assertThat(
                        releases.release(
                                        plans(plan),
                                        draft.plan().revision(),
                                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                                draft.plan().bounds().end(),
                                                draft.plan().bounds().tokens()),
                                        PROJECT)
                                .orders())
                .as("one order for each of its two stories")
                .hasSize(2)
                .allSatisfy(order -> assertThat(order.refused()).isNull());
        final WorkRun work = projects.work(PROJECT);
        for (final String story : List.of("ST1", "ST2")) {
            for (final var offer : work.work(story).offers()) {
                work.keyMissing(
                        org.fuin.porelo.planner.core.work.RunKeys.of(work.work(story)),
                        offer.id(),
                        WorkRun.NO_CERTIFIED_KEY);
            }
        }

        final ProjectWorkReply answer = service.getProjectWork(PROJECT);

        assertThat(answer.needsYou())
                .as("no issue of the plan is an item of its own")
                .noneMatch(need -> need.reason().equals(WorkRun.NO_CERTIFIED_KEY));
        assertThat(answer.planStocks())
                .as("the plan asks once")
                .extracting(PlanStock::plan, PlanStock::needsYou)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(plan, true));
        assertThat(service.itemsAskingPerson(PROJECT)).as("counted once").isEqualTo(1);
        assertThat(planListed(plan)).as("the plan list counts it once").isEqualTo(1);

        final String other = released("CC3");
        work.keyMissing(
                org.fuin.porelo.planner.core.work.RunKeys.of(work.work("ST3")),
                work.work("ST3").offers().getFirst().id(),
                WorkRun.NO_CERTIFIED_KEY);

        assertThat(service.itemsAskingPerson(PROJECT)).as("two plans, two items").isEqualTo(2);
        assertThat(service.getProjectWork(PROJECT).planStocks())
                .as("each plan asks once")
                .extracting(PlanStock::plan)
                .containsExactlyInAnyOrder(plan, other);
    }

    // Harm: an issue added to a released plan's story in a repository the release does not name
    // is found missing only when its task is refused.
    @Test
    void anIssueAddedToAStoryInANewRepositoryIsNamedBeforeItsFirstTaskIsOffered() {
        final String plan = released("AA1");
        store.add("ST1", "EE5", "epsilon");

        assertThat(service.getProjectWork(PROJECT).planStocks().getFirst().releaseRepositories())
                .as("the plan's stock names the new repository, with nothing offered there yet")
                .extracting(
                        org.fuin.porelo.contracts.planner.ReleaseRepository::repository,
                        org.fuin.porelo.contracts.planner.ReleaseRepository::wanted)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", 1L),
                        org.assertj.core.groups.Tuple.tuple("epsilon", 0L));

        order("ST2");
        store.add("ST2", "FF6", "zeta");
        final org.fuin.porelo.contracts.planner.ProjectWorkRun own =
                service.getProjectWork(PROJECT).runs().stream()
                        .filter(run -> run.story().equals("ST2"))
                        .findFirst()
                        .orElseThrow();
        assertThat(own.releaseRepositories())
                .as("so does the run of a Start from the board")
                .extracting(org.fuin.porelo.contracts.planner.ReleaseRepository::repository)
                .containsExactly("key-b", "zeta");
        assertThat(own.wholeProject()).isFalse();
        assertThat(own.issue()).as("a Start of the story names no issue").isNull();
    }

    // Harm: the person reads that a whole story is released where the Start named one issue, or
    // the other way round.
    @Test
    void aStartThatNamesOneIssueAnswersItInTheProposalAndTheRun() {
        assertThat(
                        service.proposeStoryWork(
                                        PROJECT,
                                        "ST2",
                                        new StoryWorkProposalRequest("Building", List.of("BB2")))
                                .issue())
                .as("the proposal of one issue")
                .isEqualTo("BB2");
        assertThat(
                        service.proposeStoryWork(
                                        PROJECT,
                                        "ST2",
                                        new StoryWorkProposalRequest("Building", null))
                                .issue())
                .as("the proposal of the story")
                .isNull();
        assertThat(
                        service.proposeStoryWork(
                                        PROJECT,
                                        "ST2",
                                        new StoryWorkProposalRequest("Building", null))
                                .releaseRepositories())
                .as("the proposal names the repository of its first task, wanted once")
                .extracting(
                        org.fuin.porelo.contracts.planner.ReleaseRepository::repository,
                        org.fuin.porelo.contracts.planner.ReleaseRepository::wanted,
                        org.fuin.porelo.contracts.planner.ReleaseRepository::left)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("key-b", 1L, null));

        order("ST2", "Building", List.of("BB2"));

        assertThat(
                        service.getProjectWork(PROJECT).runs().stream()
                                .filter(run -> run.story().equals("ST2"))
                                .findFirst()
                                .orElseThrow()
                                .issue())
                .as("the run of that Start")
                .isEqualTo("BB2");
    }

    // Harm: a start from the board spends the keys of a plan, or waits for a plan's release.
    @Test
    void aStartFromTheBoardKeepsItsOwnStockBesideARunningPlan() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 5);
        order("ST2");
        final String run = projects.work(PROJECT).work("ST2").id();
        porelo.keys.put("planner/" + run, 1);

        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(porelo.keys)
                .containsEntry("planner/" + plan, 4)
                .containsEntry("planner/" + run, 0);
    }

    // Harm: a planner stopped between the release and its orders starts the plan's stories from
    // stocks nobody filled.
    @Test
    void storiesOrderedAfterAStopDrawFromThePlansStockToo() {
        final PlanReleases releases = projects.work(PROJECT).releases();
        final PlanReleases.Draft draft = releases.create(scope("AA1", "BB2"), PROJECT);
        final String plan = draft.plan().id();
        final Map<String, String> marks = new HashMap<>();
        List.of("AA1", "BB2").forEach(issue -> marks.put(issue, projects.host() + "/" + plan));
        store.save(store.board().revision(), Writes.plans(marks));
        // The release's own write stands, and the planner stopped before any order.
        plans(plan)
                .release(
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        store.board(),
                        PROJECT,
                        java.util.Map::of);
        porelo.keys.put("planner/" + plan, 2);

        assertThat(releases.resume(PROJECT)).as("each story left is ordered").hasSize(2);
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(porelo.keys).containsEntry("planner/" + plan, 0);
    }

    // Harm: a plan whose orders a stop cut off on a machine without the gate stands still for ever,
    // though the function came back, and the person never reads why.
    @Test
    void storiesLeftForAMissingFunctionAreOrderedAndStartedByThePassThatFindsItOffered() {
        service.handingOver(starter);
        final PlanReleases releases = projects.work(PROJECT).releases();
        final PlanReleases.Draft draft = releases.create(scope("AA1", "BB2"), PROJECT);
        final String plan = draft.plan().id();
        final Map<String, String> marks = new HashMap<>();
        List.of("AA1", "BB2").forEach(issue -> marks.put(issue, projects.host() + "/" + plan));
        store.save(store.board().revision(), Writes.plans(marks));
        plans(plan)
                .release(
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        store.board(),
                        PROJECT,
                        java.util.Map::of);
        porelo.keys.put("planner/" + plan, 2);
        final java.util.Set<String> offered =
                new java.util.HashSet<>(
                        org.fuin.porelo.planner.core.porelo.NeededFunctions.EVERY_RUN);
        offered.add("Messaging");
        offered.remove("Gate");
        projects.work(PROJECT).functions(() -> java.util.Set.copyOf(offered));
        assertThat(releases.resume(PROJECT)).as("the open orders nothing").isEmpty();

        assertThat(starter.pass(PROJECT))
                .as("the look comes back by itself")
                .isEqualTo(org.fuin.porelo.planner.core.porelo.OfferStarts.Next.AGAIN);

        assertThat(service.getProjectWork(PROJECT).planHeld())
                .as("the plan says why, though it has no offer")
                .singleElement()
                .satisfies(
                        reason -> {
                            assertThat(reason.code()).isEqualTo("FUNCTION_NOT_OFFERED");
                            assertThat(reason.text()).contains("Gate");
                            assertThat(reason.holds()).isEmpty();
                        });
        assertThat(porelo.started).as("nothing starts").isEmpty();

        offered.add("Gate");
        installation = Installation.Fact.unreadable("no answer");

        assertThat(starter.pass(PROJECT))
                .as("orders that fail for now are looked at again")
                .isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(porelo.started).as("still nothing").isEmpty();

        installation = Installation.Fact.ready();
        starter.pass(PROJECT);

        assertThat(porelo.started)
                .as("each story once, without a press")
                .containsExactlyInAnyOrder("alpha", "beta");
        assertThat(service.getProjectWork(PROJECT).planHeld()).as("and no reason left").isNull();
    }

    // Harm: a story whose plan the person ended can never be released again, or its next plan's
    // task starts from the ended plan's stock or from none.
    @Test
    void aSecondReleaseOfAStoryWhosePlanEndedStartsFromTheSecondPlansStock() {
        final String first = released("AA1");
        end(first);
        // The pass clears the ended plan's marks on its issues not built.
        starter.pass(PROJECT);
        assertThat(store.board().issue("AA1").orElseThrow().plan())
                .as("the ended plan's mark cleared")
                .isNullOrEmpty();

        final String second = released("AA1");
        porelo.keys.put("planner/" + first, 5);
        porelo.keys.put("planner/" + second, 2);
        starter.pass(PROJECT);

        assertThat(porelo.started).as("the second plan's task").containsExactly("alpha");
        assertThat(porelo.keys)
                .as("one key drawn, of the second plan's stock")
                .containsEntry("planner/" + second, 1)
                .containsEntry("planner/" + first, 5);
        assertThat(projects.work(PROJECT).snapshot().runs())
                .as("the second plan's run of the story")
                .containsKey("ST1@" + second);
    }

    // Harm: a plan the person ended goes on starting tasks, or asks for keys that start nothing.
    @Test
    void nothingOfAnEndedPlanStartsOrAsksForAKey() {
        final String plan = released("AA1");
        starter.pass(PROJECT);
        end(plan);
        final String run = projects.work(PROJECT).work("ST1").id();
        porelo.keys.put("planner/" + plan, 5);
        porelo.keys.put("planner/" + run, 5);

        starter.pass(PROJECT);

        assertThat(porelo.started).as("no task of the ended plan").isEmpty();
        final ProjectWorkReply answer = service.getProjectWork(PROJECT);
        assertThat(answer.planStocks()).as("no running plan").isNull();
        assertThat(answer.needsYou()).as("nobody is asked").isEmpty();
        assertThat(answer.runs())
                .allSatisfy(
                        each -> {
                            assertThat(each.plan()).isNull();
                            assertThat(each.keysWanted()).isZero();
                            assertThat(each.keysLeft()).isNull();
                        });
    }

    // Harm: an issue taken for a start that its plan's end kept from being sent stands in its
    // working state for good, with nobody at work.
    @Test
    void anIssueTakenRightBeforeItsPlanEndedGoesBack() {
        final String plan = released("AA1");
        final WorkRun work = projects.work(PROJECT);
        final String offer = work.work("ST1").offers().getFirst().id();
        assertThat(work.take(offer)).isInstanceOf(OfferTakes.Take.Taken.class);
        assertThat(store.board().issue("AA1").orElseThrow().state()).isEqualTo("Building");
        end(plan);

        starter.pass(PROJECT);
        work.giveBack();

        assertThat(porelo.started).isEmpty();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("free for a start from the board")
                .isEqualTo("Backlog");
    }

    // Harm: a task Porelo made just before the plan's end works on unseen, its work never taken.
    @Test
    void aStartSentRightBeforeItsPlanEndedIsStillFollowedToItsTask() {
        final String plan = released("AA1");
        final WorkRun work = projects.work(PROJECT);
        final String offer = work.work("ST1").offers().getFirst().id();
        work.take(offer);
        work.startSent(offer, null);
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));
        end(plan);

        starter.pass(PROJECT);

        assertThat(lookup.script().calls()).as("Porelo is asked for the task").isNotEmpty();
        assertThat(porelo.started).as("and no second one is started").isEmpty();
        assertThat(work.work("ST1").offers().getFirst().claim().owedBack())
                .as("the issue stays with its task")
                .isFalse();
    }

    // Harm: a plan's keys stay valid after it ended, since a new order took over its last run.
    @Test
    void theStockOfAnEndedPlanWhoseLastRunWasReplacedIsEndedToo() {
        final String plan = released("AA1");
        starter.pass(PROJECT);
        end(plan);
        order("ST1");
        assertThat(projects.work(PROJECT).work("ST1").plan()).as("in no plan now").isNull();

        starter.pass(PROJECT);

        assertThat(porelo.ended).contains("planner/" + plan);
    }

    // Harm: a plan that ends while one start is under way goes on starting the tasks behind it.
    @Test
    void aPlanThatEndsDuringAPassStartsNothingMore() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        porelo.atStart = () -> end(plan);

        starter.pass(PROJECT);
        porelo.atStart = () -> {};
        starter.pass(PROJECT);

        assertThat(porelo.started).as("the start under way alone").hasSize(1);
    }

    // Harm: a start without an answer makes a new task of a plan the person ended meanwhile.
    @Test
    void aStartWithoutAnAnswerIsNotSentAgainOnceItsPlanEnded() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.silent = true;
        starter.pass(PROJECT);
        end(plan);
        porelo.silent = false;

        starter.pass(PROJECT);

        assertThat(porelo.started).as("no task of the ended plan").isEmpty();
    }

    // Harm: a plan nobody can tell to run starts all its work at once, past its bound and its end.
    @Test
    void aPlanWhoseInstallationCannotBeReadStartsNothingUntilItIsAndAStartFromTheBoardGoesOn() {
        final String plan = released("AA1");
        order("ST2");
        porelo.keys.put("planner/" + plan, 1);
        porelo.keys.put("planner/" + projects.work(PROJECT).work("ST2").id(), 1);
        installation = Installation.Fact.unreadable("no answer");

        assertThat(starter.pass(PROJECT)).as("asked again").isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(porelo.started).as("the start from the board alone").containsExactly("beta");
        service.handingOver(starter);
        assertThat(service.getProjectWork(PROJECT).runs())
                .filteredOn(run -> run.story().equals("ST1"))
                .singleElement()
                .satisfies(
                        run ->
                                assertThat(run.held())
                                        .as("the reason is shown")
                                        .singleElement()
                                        .satisfies(
                                                held ->
                                                        assertThat(held.reason())
                                                                .isEqualTo("NOT_PLACED")));

        installation = Installation.Fact.ready();
        starter.pass(PROJECT);
        assertThat(porelo.started).as("read again, it starts").containsExactly("beta", "alpha");
    }

    // Harm: a plan that can no longer be read while its pass runs goes on starting.
    @Test
    void aPlanThatCannotBeReadAnyMoreDuringAPassStartsNothingMore() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        porelo.atStart = () -> installation = Installation.Fact.unreadable("no answer");

        starter.pass(PROJECT);

        assertThat(porelo.started).as("the start under way alone").hasSize(1);
    }

    // Harm: a start without an answer makes a new task of a plan that is past its bound.
    @Test
    void aStartWithoutAnAnswerIsNotSentAgainOnceItsPlanReachedItsBound() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.silent = true;
        starter.pass(PROJECT);
        porelo.silent = false;
        tasks =
                (project, since) -> {
                    throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered("no answer");
                };

        starter.pass(PROJECT);
        assertThat(porelo.started).as("not sent again").isEmpty();

        tasks = (project, since) -> List.of();
        starter.pass(PROJECT);
        assertThat(porelo.started).as("under its bound it is asked again").containsExactly("alpha");
    }

    /** Reads Porelo's records, one story's task starting right after the read. */
    private void startsWhileAsked(final String story) {
        final java.util.concurrent.atomic.AtomicBoolean told =
                new java.util.concurrent.atomic.AtomicBoolean();
        tasks =
                (project, since) -> {
                    final List<TaskRecord> read = List.copyOf(porelo.records);
                    if (told.compareAndSet(false, true)) {
                        final String offer =
                                projects.work(PROJECT).work(story).offers().getFirst().id();
                        service.taskEvent(
                                PROJECT,
                                "late",
                                new Report(offer, Event.STARTED, "box-1", "workstation", null));
                    }
                    return read;
                };
    }

    // Harm: a task that starts while Porelo is asked counts as one without a record, so the plan
    // stops for nothing.
    @Test
    void aTaskThatStartsWhilePoreloIsAskedStopsNoOtherStart() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        startsWhileAsked("ST1");

        starter.pass(PROJECT);

        assertThat(porelo.started).as("the plan goes on").containsExactly("beta");
    }

    // Harm: the tokens of a plan are missing from its answer for a task that just started.
    @Test
    void aTaskThatStartsWhilePoreloIsAskedLeavesThePlansOwnFigure() {
        final String plan = released("AA1");
        final PlanService single = new PlanService(projects, changes);
        single.records((project, since) -> tasks.since(project, since));
        startsWhileAsked("ST1");

        assertThat(single.plan(PROJECT, plan, false).tokensUsed()).isZero();
    }

    // Harm: the list of every plan asks the person about a plan for a task that just started.
    @Test
    void aTaskThatStartsWhilePoreloIsAskedLeavesThePlanListsFigure() {
        released("AA1");
        startsWhileAsked("ST1");

        assertThat(
                        new PlanListService(
                                        projects, (project, since) -> tasks.since(project, since))
                                .list()
                                .plans())
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.tokensUsed()).isZero();
                            assertThat(each.needsYou()).as("nobody is asked").isZero();
                        });
    }

    // Harm: a planner that stops right after a plan's end leaves the plan's keys valid for good.
    @Test
    void theStockOfAReplacedPlanIsEndedAfterARestartToo() {
        final String plan = released("AA1");
        end(plan);
        order("ST1");

        try (OfferStarter again = starts()) {
            again.pass(PROJECT);
        }

        assertThat(porelo.ended).contains("planner/" + plan);
    }

    // Harm: the reading an ended plan never starts keeps the person from starting it on the board.
    @Test
    void aStartFromTheBoardTakesOverTheReadingAnEndedPlanLeft() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        starter.pass(PROJECT);
        ends("Built.", true);
        end(plan);
        starter.pass(PROJECT);
        // As any reading nobody started, the issue is moved back to where a reading starts from.
        store.save(store.board().revision(), new Writes(Map.of("AA1", "Building"), Map.of()));

        order("ST1", "Reading");

        assertThat(projects.work(PROJECT).work("ST1").plan()).as("in no plan now").isNull();
    }

    // Harm: an ended plan that waited for a key keeps its story from every start, unseen.
    @Test
    void aStartFromTheBoardTakesOverAStoryWhoseEndedPlanWaitedForAKey() {
        final String plan = released("AA1");
        final WorkRun work = projects.work(PROJECT);
        work.keyMissing(
                org.fuin.porelo.planner.core.work.RunKeys.of(work.work("ST1")),
                work.work("ST1").offers().getFirst().id(),
                WorkRun.NO_CERTIFIED_KEY);
        assertThat(service.itemsAskingPerson(PROJECT))
                .as("a key is asked, once for the plan")
                .isOne();
        end(plan);

        order("ST1");

        assertThat(work.work("ST1").plan()).as("in no plan now").isNull();
    }

    // Harm: tasks of one plan meet in no chat or in another plan's, or an order speaks of a chat
    // its
    // task is not in.
    @Test
    void everyNewTaskOfAPlanStartsInItsOwnPlansChatAsItsOrderSays() {
        final String one = released("AA1");
        final String two = released("BB2");
        order("ST3");
        porelo.keys.put("planner/" + one, 5);
        porelo.keys.put("planner/" + two, 5);
        porelo.keys.put("planner/" + projects.work(PROJECT).work("ST3").id(), 5);
        starter.pass(PROJECT);
        ends("Built.", true);
        // A planner started anew names the same chat.
        starter.close();
        starter = starts();
        starter.pass(PROJECT);
        ends("Findings:\n1. blocking | - | - | Preserve data", false);
        starter.pass(PROJECT);

        assertThat(chats("alpha"))
                .as("the builder, the reader of its landed work and the rework as a new task")
                .containsExactly("plan-" + one, "plan-" + one, "plan-" + one);
        assertThat(chats("beta")).as("the other plan's own").containsOnly("plan-" + two);
        assertThat(chats("gamma")).as("started from the board, in no plan").containsOnlyNulls();
        assertThat(porelo.asked)
                .allSatisfy(
                        offer -> {
                            final String prompt = offer.offered().task().prompt();
                            if (offer.conversation() == null) {
                                assertThat(prompt).doesNotContain("chat");
                            } else {
                                assertThat(prompt).containsOnlyOnce("chat " + offer.conversation());
                            }
                        });
    }

    private List<@Nullable String> chats(final String repository) {
        final List<@Nullable String> chats = new ArrayList<>();
        porelo.asked.stream()
                .filter(offer -> offer.offered().task().repository().equals(repository))
                .forEach(offer -> chats.add(offer.conversation()));
        return chats;
    }

    // Harm: a plan short of memory stands still and nobody sees why, or asks the person for it.
    @Test
    void aPlanShortOfMemorySaysSoInPorelosWordsUntilItsTasksStart() {
        final String plan = released("AA1");
        final String other = released("BB2");
        porelo.keys.put("planner/" + plan, 1);
        porelo.keys.put("planner/" + other, 1);
        porelo.memory = "You may use 32 GB, 30 GB are in use, 2 GB are free.";
        final java.util.concurrent.atomic.AtomicInteger looks =
                new java.util.concurrent.atomic.AtomicInteger();
        starter.memory(
                offer ->
                        porelo.memory == null
                                ? new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Goes()
                                : new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Short(
                                        looks.incrementAndGet() + " GB are free."));
        service.handingOver(starter);
        starter.pass(PROJECT);

        final ProjectWorkReply waiting = service.getProjectWork(PROJECT);
        assertThat(waiting.planHeld())
                .as("one reason, its words once")
                .singleElement()
                .satisfies(
                        reason -> {
                            assertThat(reason.code()).isEqualTo("MEMORY_SHORT");
                            assertThat(reason.text()).containsOnlyOnce(porelo.memory);
                        });
        assertThat(waiting.needsYou()).as("nobody is asked").isEmpty();

        // Harm: a pass takes the issues again and gives them back, or the page shows one shortage
        // as many times as tasks wait, each with a figure of its own.
        starter.pass(PROJECT);
        assertThat(looks)
                .as("each waiting start is asked for before it takes anything")
                .hasValue(2);
        assertThat(service.getProjectWork(PROJECT).planHeld())
                .singleElement()
                .satisfies(reason -> assertThat(reason.text()).containsOnlyOnce("GB are free."));

        porelo.memory = null;
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    // Harm: after the sign-in the work of a plan stands still until the person starts it again, or
    // the page names one missing sign-in as often as tasks wait for it.
    @Test
    void aPlanWhoseAgentIsNotSignedInSaysSoOnceAndStartsItsTasksAfterTheSignIn() {
        final String plan = released("AA1");
        final String other = released("BB2");
        porelo.keys.put("planner/" + plan, 1);
        porelo.keys.put("planner/" + other, 1);
        porelo.signedOut = "codex";
        askedForSignIns();
        service.handingOver(starter);
        starter.pass(PROJECT);
        starter.pass(PROJECT);

        final ProjectWorkReply waiting = service.getProjectWork(PROJECT);
        assertThat(waiting.planHeld())
                .singleElement()
                .satisfies(
                        reason -> {
                            assertThat(reason.code()).isEqualTo("SIGN_IN_NEEDED");
                            assertThat(reason.text())
                                    .isEqualTo(
                                            "The agent codex has no sign-in here for the provider"
                                                    + " of its model.");
                            assertThat(reason.agent()).isEqualTo("codex");
                        });
        assertThat(waiting.needsYou()).as("nobody is asked").isEmpty();
        assertThat(porelo.asked).as("one Start of the agent").hasSize(1);

        porelo.signedOut = null;
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    // Harm: a story started without a plan waits for a sign-in, and a window opened later says
    // nothing of it.
    @Test
    void aStorysOwnRunWhoseAgentIsNotSignedInIsToldWithoutAPlan() {
        order("ST1");
        final String run =
                java.util.Objects.requireNonNull(projects.work(PROJECT).work("ST1")).id();
        porelo.keys.put("planner/" + run, 1);
        porelo.signedOut = "codex";
        askedForSignIns();
        service.handingOver(starter);
        starter.pass(PROJECT);
        starter.pass(PROJECT);

        final ProjectWorkReply waiting = service.getProjectWork(PROJECT);
        assertThat(waiting.plan()).as("no plan runs").isNull();
        assertThat(waiting.planHeld())
                .singleElement()
                .satisfies(
                        reason -> {
                            assertThat(reason.code()).isEqualTo("SIGN_IN_NEEDED");
                            assertThat(reason.agent()).isEqualTo("codex");
                        });
        assertThat(starter.placed(PROJECT)).as("nothing is taken for a plan's hold").isNull();

        porelo.signedOut = null;
        starter.pass(PROJECT);

        assertThat(porelo.started).as("it starts by itself").hasSize(1);
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    // Harm: a second agent's missing sign-in is hidden behind the first, or hides why a plan waits.
    @Test
    void eachAgentToSignInIsAReasonBesideThePlans() {
        final ProjectWorkReply one =
                ProjectWorks.withSignIns(service.getProjectWork(PROJECT), List.of("claude"));

        assertThat(ProjectWorks.withSignIns(one, List.of("codex")).planHeld())
                .extracting(org.fuin.porelo.contracts.planner.PlanHeldReason::agent)
                .containsExactly("claude", "codex");
    }

    // Harm: the board tells the wait of the person's assistant twice, once as if work waited.
    @Test
    void aWaitingAssistantOfTheBoardIsNoReasonOfTheWork() {
        porelo.keys.put(org.fuin.porelo.planner.core.porelo.StockPurposes.press("a1"), 1);
        porelo.signedOut = "codex";
        askedForSignIns();
        service.handingOver(starter);

        starter.assistant(
                PROJECT,
                new org.fuin.porelo.planner.core.work.Offered(
                        "a1",
                        new org.fuin.porelo.planner.core.WorkOrder.Task(
                                "",
                                List.of(),
                                Roles.AUTHOR,
                                "codex",
                                "model",
                                null,
                                "AGENT",
                                "Help.")));
        starter.pass(PROJECT);

        assertThat(starter.assistantStart(PROJECT, "a1"))
                .isEqualTo(
                        org.fuin.porelo.planner.core.porelo.StartResult.Waiting.forSignIn("codex"));
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    /** Has the starter ask for the sign-ins, which know the agent signed out as such. */
    private void askedForSignIns() {
        starter.signIns(
                new org.fuin.porelo.planner.core.porelo.SignInAsks(
                        () ->
                                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                                        porelo.signedOut == null
                                                ? Map.of()
                                                : Map.of(
                                                        porelo.signedOut,
                                                        org.fuin.porelo.planner.core.porelo
                                                                .SignInLooks.State.SIGNED_OUT)),
                        Duration.ofSeconds(5),
                        Duration.ofMinutes(5)));
    }

    // Harm: a plan whose chat is down stands still and nobody sees why.
    @Test
    void aPlanWhoseChatIsOutOfReachSaysSoInPorelosWordsUntilItsTasksStart() {
        final String plan = released("AA1");
        final String other = released("BB2");
        porelo.keys.put("planner/" + plan, 1);
        porelo.keys.put("planner/" + other, 1);
        porelo.unreachable = "The homeserver does not answer.";
        service.handingOver(starter);
        starter.pass(PROJECT);

        final ProjectWorkReply waiting = service.getProjectWork(PROJECT);
        assertThat(waiting.planHeld())
                .as("one reason, naming each plan's chat")
                .singleElement()
                .satisfies(
                        reason -> {
                            assertThat(reason.code()).isEqualTo("CONVERSATION_UNREACHABLE");
                            assertThat(reason.text())
                                    .contains("plan-" + plan, "plan-" + other)
                                    .contains("The homeserver does not answer.");
                        });
        assertThat(waiting.needsYou()).as("nobody is asked").isEmpty();

        porelo.unreachable = null;
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    // Harm: without the homeserver a plan's tasks start as if it had no bounds and no chat.
    @Test
    void nothingOfAPlanStartsWhileTheHomeserverIsMissing() {
        final String plan = released("AA1");
        order("ST2");
        porelo.keys.put("planner/" + plan, 1);
        porelo.keys.put("planner/" + projects.work(PROJECT).work("ST2").id(), 1);
        service.handingOver(starter);
        for (final Installation.Fact gone :
                List.of(
                        Installation.Fact.homeserverMissing(),
                        Installation.Fact.unreadable("not read"))) {
            installation = gone;
            assertThat(starter.pass(PROJECT)).isEqualTo(OfferStarts.Next.AGAIN);
            assertThat(porelo.started).as("the start from the board alone").containsExactly("beta");
            assertThat(service.getProjectWork(PROJECT).runs())
                    .filteredOn(run -> run.story().equals("ST1"))
                    .singleElement()
                    .satisfies(
                            run ->
                                    assertThat(run.held())
                                            .as("the reason is shown while %s", gone.kind())
                                            .singleElement()
                                            .satisfies(
                                                    held ->
                                                            assertThat(held.reason())
                                                                    .isEqualTo("NOT_PLACED")));
        }

        installation = Installation.Fact.ready();
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactly("beta", "alpha");
    }

    // Harm: a homeserver taken out while a pass runs leaves the rest of the plan starting.
    @Test
    void aHomeserverGoneDuringAPassStopsThePlansNextStart() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 2);
        porelo.atStart = () -> installation = Installation.Fact.homeserverMissing();

        starter.pass(PROJECT);

        assertThat(porelo.started).as("the start under way alone").hasSize(1);
    }

    // Harm: a task Porelo made before the planner stopped works on unseen, as its plan is held.
    @Test
    void aStartSentBeforeARestartIsLookedUpThoughTheHomeserverIsMissing() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.silent = true;
        starter.pass(PROJECT);
        starter.close();
        starter = starts();
        porelo.silent = false;
        installation = Installation.Fact.homeserverMissing();
        final int asked = lookup.script().calls().size();
        final TaskLookup.Found found =
                new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING);
        lookup.script().then(found, found);

        assertThat(starter.pass(PROJECT))
                .as("found by its key, and looked at again until the record names it")
                .isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(lookup.script().calls()).as("Porelo is asked").hasSizeGreaterThan(asked);
        assertThat(projects.work(PROJECT).work("ST1").offers().getFirst().startRefusal())
                .as("the person is asked nothing")
                .isNull();
        assertThat(porelo.started).as("and no second one is started").isEmpty();
    }

    // Harm: a plan waits for a locked vault that only its start finds, and nobody sees why.
    @Test
    void aVaultFoundLockedByAStartAloneIsShownAsThePlansReason() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.locked = true;
        service.handingOver(starter);

        starter.pass(PROJECT);

        assertThat(service.getProjectWork(PROJECT).planHeld())
                .singleElement()
                .satisfies(reason -> assertThat(reason.code()).isEqualTo("VAULT_LOCKED"));

        porelo.locked = false;
        starter.pass(PROJECT);

        assertThat(porelo.started).containsExactly("alpha");
        assertThat(service.getProjectWork(PROJECT).planHeld()).isNull();
    }

    // Harm: while the homeserver is taken out a plan's issues move back and forth on the board.
    @Test
    void anOfferWhoseChatIsTakenOutTakesNothingAgainUntilTheHomeserverStays() {
        final String plan = released("AA1");
        porelo.keys.put("planner/" + plan, 1);
        porelo.unreachable = "The homeserver is being taken out.";
        installation = Installation.Fact.homeserverRemoving();
        service.handingOver(starter);
        final WorkRun work = projects.work(PROJECT);
        starter.pass(PROJECT);
        assertThat(state("AA1")).as("taken for its first start").isEqualTo("Building");
        // As the starter does once the start waited one polling period.
        work.oweTake(work.work("ST1").offers().getFirst().id());
        work.giveBack();
        assertThat(state("AA1")).as("given back").isEqualTo("Backlog");
        final int asked = porelo.asked.size();

        starter.pass(PROJECT);

        assertThat(state("AA1")).as("not taken again").isEqualTo("Backlog");
        assertThat(porelo.asked).as("nor sent again").hasSize(asked);
        assertThat(service.getProjectWork(PROJECT).planHeld())
                .as("the reason stays")
                .singleElement()
                .satisfies(
                        reason -> assertThat(reason.code()).isEqualTo("CONVERSATION_UNREACHABLE"));

        installation = Installation.Fact.ready();
        porelo.unreachable = null;
        starter.pass(PROJECT);

        assertThat(porelo.started).as("the homeserver stays").containsExactly("alpha");
    }

    // Harm: a reader the person starts for a plan's issue misses the plan's chat.
    @Test
    void aReaderStartedByHandIsInItsPlansChat() {
        final String plan = released("AA1", "BB2");
        porelo.keys.put("planner/" + plan, 5);
        starter.pass(PROJECT);
        ends("Built.", true);
        begins("BB2");
        starter.pass(PROJECT);
        ends("Findings: none", false);
        store.save(store.board().revision(), new Writes(Map.of("AA1", "Building"), Map.of()));
        order("ST1", "Reading");

        starter.pass(PROJECT);

        assertThat(chats("alpha"))
                .as("the builder, its reader and the reader started by hand")
                .containsExactly("plan-" + plan, "plan-" + plan, "plan-" + plan);
        assertThat(porelo.asked.getLast().offered().task().prompt())
                .containsOnlyOnce("chat plan-" + plan);
    }

    // Harm: a story ordered in a new plan goes on in the chat of the plan it was in before.
    @Test
    void aStoryWhoseNextRunIsInAnotherPlanStartsInThatPlansChat() {
        final String before = released("AA1");
        porelo.keys.put("planner/" + before, 1);
        porelo.unreachable = "The homeserver does not answer.";
        starter.pass(PROJECT);
        end(before);
        starter.pass(PROJECT);
        projects.work(PROJECT).giveBack();
        porelo.unreachable = null;

        final String next = released("AA1");
        porelo.keys.put("planner/" + next, 1);
        starter.pass(PROJECT);

        assertThat(chats("alpha")).containsExactly("plan-" + before, "plan-" + next);
        assertThat(porelo.asked.getLast().offered().task().prompt())
                .containsOnlyOnce("chat plan-" + next);
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 140})
    void everyStoryOfAReleaseIsOrderedHoweverManyWaitForAKey(final int count) {
        // Harm: the room kept free for each open task fills the record, so the eighth story of a
        // released plan, or one past the hundredth, is refused and never ordered again.
        final String[] issues = new String[count];
        for (int at = 0; at < count; at++) {
            issues[at] = "XX" + at;
            store.addStory("SX" + at, issues[at], "more-" + at);
        }

        released(issues);

        assertThat(
                        projects.work(PROJECT).snapshot().runs().values().stream()
                                .flatMap(run -> run.offers().stream())
                                .map(Offer::status))
                .as("each story's task waits for its key")
                .hasSize(count)
                .containsOnly("OFFERED");
    }

    /** How many items the list of every plan counts for the plan. */
    private long planListed(final String plan) {
        return new PlanListService(projects, (project, since) -> tasks.since(project, since))
                .list().plans().stream()
                        .filter(each -> each.id().equals(plan))
                        .findFirst()
                        .orElseThrow()
                        .needsYou();
    }

    private String state(final String issue) {
        return store.board().issue(issue).orElseThrow().state();
    }

    /** Drafts the issues and releases the draft; answers the running plan's id. */
    private String released(final String... issues) {
        final PlanReleases releases = projects.work(PROJECT).releases();
        final PlanReleases.Draft draft = releases.create(scope(issues), PROJECT);
        assertThat(draft.checks()).as("the draft may be released").isEmpty();
        final String id = draft.plan().id();
        final PlanReleases.Released released =
                releases.release(
                        plans(id),
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        PROJECT);
        assertThat(released.orders())
                .as("every order was taken")
                .hasSize(issues.length)
                .allSatisfy(order -> assertThat(order.refused()).isNull());
        return id;
    }

    /** Reports the start and the end of ST1's task, its work landed where it built something. */
    /** Reports the start of the offer that builds an issue, whose task runs on. */
    private void begins(final String issue) {
        final Offer at =
                projects.work(PROJECT).snapshot().runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .filter(offer -> offer.status().equals("OFFERED"))
                        .filter(offer -> offer.binding().issues().contains(issue))
                        .findFirst()
                        .orElseThrow();
        service.taskEvent(
                PROJECT,
                "task-" + at.id(),
                new Report(at.id(), Event.STARTED, "box-2", "workstation", null));
    }

    private void ends(final String answer, final boolean landed) {
        final Offer at =
                java.util.Objects.requireNonNull(projects.work(PROJECT).work("ST1"))
                        .offers()
                        .stream()
                        .filter(offer -> offer.status().equals("OFFERED"))
                        .findFirst()
                        .orElseThrow();
        final String task = "task-" + at.id();
        service.taskEvent(
                PROJECT, task, new Report(at.id(), Event.STARTED, "box-1", "workstation", null));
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
                        "box-1",
                        "workstation",
                        new Ended(
                                java.time.Instant.EPOCH.toString(),
                                true,
                                "",
                                answer,
                                0,
                                landed ? List.of(built) : List.of(),
                                null)));
    }

    private void end(final String plan) {
        final Plan now = java.util.Objects.requireNonNull(plans(plan).plan());
        plans(plan).end(now.revision(), PROJECT);
    }

    private Plans plans(final String id) {
        return java.util.Objects.requireNonNull(projects.work(PROJECT).plans(id));
    }

    private Scope scope(final String... issues) {
        final List<Scope.Entry> entries = new ArrayList<>();
        for (final String issue : issues) {
            entries.add(
                    new Scope.Entry(
                            issue,
                            store.board().stories().stream()
                                    .filter(story -> story.issues().contains(issue))
                                    .map(Story::id)
                                    .findFirst()
                                    .orElse(null)));
        }
        return new Scope(entries);
    }

    /** Orders a story's work from the board, in no plan, in place of the run it has. */
    private void order(final String story) {
        order(story, "Building");
    }

    private void order(final String story, final String to) {
        order(story, to, null);
    }

    private void order(final String story, final String to, final @Nullable List<String> issues) {
        final org.fuin.porelo.planner.core.work.@Nullable Run before =
                projects.work(PROJECT).work(story);
        service.orderStoryWork(
                PROJECT,
                story,
                () ->
                        new WorkService.StartBody(
                                new PlanRequests.Request(
                                        PROJECT,
                                        story,
                                        to,
                                        "UNATTENDED",
                                        Basis.of(store.board()),
                                        null,
                                        1,
                                        null,
                                        issues,
                                        before == null ? null : before.id(),
                                        null,
                                        null),
                                null),
                WorkService.FindingsWrite.NONE);
    }

    /** Starts a task only for a key left in the stock the start names, and remembers both. */
    private static final class Porelo implements PoreloStarts, KeyStocks {
        final Map<String, Integer> keys = new HashMap<>();

        /** The latest end of a key of each stock, where the test names one. */
        final Map<String, java.time.Instant> ends = new HashMap<>();

        /** The releases of the keys of a stock that carry one; the other keys fit every start. */
        final Map<String, List<KeyStocks.Release>> releases = new HashMap<>();

        final List<String> started = new ArrayList<>();
        final List<String> ended = new ArrayList<>();
        Runnable atStart = () -> {};
        boolean silent;

        /** What Porelo says of a chat it cannot reach, or null while it reaches every chat. */
        @Nullable String unreachable;

        /** What Porelo says of too little memory for any start, or null while enough is free. */
        @Nullable String memory;

        /** The agent that is not signed in, or null while each is. */
        @Nullable String signedOut;

        /** Whether a start finds the Porelo-Vault locked. */
        boolean locked;

        /** Each start asked for, also one refused. */
        final List<PoreloStarts.Offer> asked = new ArrayList<>();

        final List<TaskRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public synchronized Outcome start(final PoreloStarts.Offer offer) {
            if (silent) {
                return new Outcome.NoAnswer();
            }
            atStart.run();
            asked.add(offer);
            if (locked) {
                return new Outcome.Refused(new Refusal.VaultLocked());
            }
            if (signedOut != null) {
                return new Outcome.Refused(new Refusal.SignInNeeded(signedOut));
            }
            if (memory != null) {
                return new Outcome.Refused(new Refusal.MemoryShort(memory));
            }
            if (unreachable != null && offer.conversation() != null) {
                return new Outcome.Refused(new Refusal.ConversationUnreachable(unreachable));
            }
            final String purpose = java.util.Objects.requireNonNull(offer.certifiedAhead());
            final int left = keys.getOrDefault(purpose, 0);
            if (left == 0) {
                return new Outcome.Refused(new Refusal.NoCertifiedKey(PROJECT, purpose));
            }
            final String repository = offer.offered().task().repository();
            final List<KeyStocks.Release> released =
                    releases.computeIfAbsent(purpose, ignored -> new ArrayList<>());
            final ReleaseNeed need = new ReleaseNeed(repository, false);
            if (left == released.size()) {
                // Every key left names its release: one that covers the start is drawn.
                final KeyStocks.Release fits =
                        released.stream()
                                .filter(each -> each.covers(need))
                                .findFirst()
                                .orElse(null);
                if (fits == null) {
                    return new Outcome.Refused(
                            new Refusal.NotReleased(PROJECT, purpose, repository));
                }
                released.remove(fits);
            }
            keys.put(purpose, left - 1);
            started.add(offer.offered().task().repository());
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
            return new StockLeft.Count(
                    keys.getOrDefault(purpose, 0),
                    releases.getOrDefault(purpose, List.of()),
                    ends.get(purpose));
        }

        @Override
        public synchronized EndStock end(final String project, final String purpose) {
            keys.remove(purpose);
            ended.add(purpose);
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
     * Three stories of one issue each and an issue of no story, each in a repository of its own.
     */
    private static final class Store implements PlanningStore {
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
                        List.of(story("ST1", "AA1"), story("ST2", "BB2"), story("ST3", "CC3")),
                        List.of(
                                issue("AA1", "alpha"),
                                issue("BB2", "beta"),
                                issue("CC3", "gamma"),
                                issue(ALONE, "delta")),
                        List.of(
                                ProjectRepository.named("project"),
                                ProjectRepository.named("alpha"),
                                // Porelo calls it otherwise than the forge.
                                new ProjectRepository("beta", "key-b"),
                                ProjectRepository.named("gamma"),
                                ProjectRepository.named("delta")),
                        List.of(),
                        true);

        private static Story story(final String id, final String issue) {
            return new Story(id, "Story " + id, "Backlog", "High", null, List.of(issue), "", null);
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

        /** Adds a story of one issue, in a repository the project gains with it. */
        synchronized void addStory(final String story, final String id, final String repository) {
            final List<Story> stories = new ArrayList<>(board.stories());
            stories.add(story(story, id));
            final List<Issue> issues = new ArrayList<>(board.issues());
            issues.add(issue(id, repository));
            final List<ProjectRepository> repositories = new ArrayList<>(board.repositories());
            repositories.add(ProjectRepository.named(repository));
            board =
                    new Board(
                            new Revision("board@" + id),
                            board.workflow(),
                            stories,
                            issues,
                            repositories,
                            List.of(),
                            true);
        }

        /** Adds an issue of an agent to a story, in a repository the project gains with it. */
        synchronized void add(final String story, final String id, final String repository) {
            final List<Story> stories = new ArrayList<>();
            for (final Story each : board.stories()) {
                if (!each.id().equals(story)) {
                    stories.add(each);
                    continue;
                }
                final List<String> issues = new ArrayList<>(each.issues());
                issues.add(id);
                stories.add(
                        new Story(
                                each.id(),
                                each.title(),
                                each.state(),
                                each.priority(),
                                null,
                                issues,
                                "",
                                null));
            }
            final List<Issue> issues = new ArrayList<>(board.issues());
            issues.add(issue(id, repository));
            final List<ProjectRepository> repositories = new ArrayList<>(board.repositories());
            // A board names each repository once.
            if (!board.names().contains(repository)) {
                repositories.add(ProjectRepository.named(repository));
            }
            board =
                    new Board(
                            new Revision("board@" + id),
                            board.workflow(),
                            stories,
                            issues,
                            repositories,
                            List.of(),
                            true);
        }

        @Override
        public boolean keepsPlanMarks() {
            return true;
        }

        @Override
        public synchronized Board board() {
            return board;
        }

        /** Whether the store holds no board, as before its first read. */
        volatile boolean holdsNone;

        @Override
        public Optional<Revision> held() {
            return holdsNone ? Optional.empty() : Optional.of(board().revision());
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
    }
}
