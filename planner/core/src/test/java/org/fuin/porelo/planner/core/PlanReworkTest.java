package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A running plan's blocking readings lead to their rework by themselves while rounds are left. */
class PlanReworkTest {

    private static final String BLOCKING = "Findings:\n1. blocking | - | - | Preserve data";

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
    private final FakePlanCodec codec = new FakePlanCodec();
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final PlannedRecord record = new PlannedRecord(f.record, codec, clock);
    private final WorkRun run = opened();

    /**
     * The fixture's AA1 as a draft releases it: estimated, its workflow's measured states named.
     */
    @BeforeEach
    void readyBoard() {
        final Board source = f.store.current;
        final Workflow workflow = source.workflow();
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        workflow.states(),
                                        workflow.phases(),
                                        workflow.closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(workflow.working(), workflow.review()),
                        source.stories(),
                        source.issues().stream().map(i -> with(i, i.worker())).toList(),
                        source.repositories());
    }

    @Test
    void aBlockingReadingOfARunningPlanOffersItsReworkAndAsksNobody() {
        // Harm: a plan released for the night stands still at its first blocking reading, or its
        // rework starts without the findings it has to fix.
        released();

        final Answer read = reads("1", BLOCKING);

        final NextStep.Progress progress = read.work().issues().get("AA1");
        assertThat(progress.needsYou()).as("nobody is asked").isFalse();
        assertThat(progress.reason()).as("no reason stands").isEqualTo("NONE");
        assertThat(progress.rounds())
                .as("one reading counted and no round granted")
                .isEqualTo(new ReadingCycle.Rounds(1, 2, false));
        assertThat(read.tasks()).as("the rework is offered").hasSize(1);
        final Offer rework = WorkRunSupport.offerOf(read.work(), read.tasks().getFirst().offer());
        assertThat(rework.binding().state()).as("the rework's state").isEqualTo("Reworking");
        assertThat(rework.arguments().prompt())
                .as("the findings go with it")
                .contains("Preserve data");
        assertThat(state()).as("the issue moves with the rework's start").isEqualTo("Reading");
    }

    @Test
    void theReadingAndTheReworkAPlansRunOffersTakeTheSubAgentsTheirLaneHasThen() {
        // Harm: only the first task of a plan is held to the number the plan shows for its lane,
        // and what follows it runs with the project file's.
        final Plans plans = Objects.requireNonNull(run.plans(releases()), "the plan");
        assertThat(offered().arguments().subAgents()).as("the build, none set").isZero();
        plans.setInputs(
                Objects.requireNonNull(plans.plan(), "the plan").revision(),
                new org.fuin.porelo.planner.core.plan.InputsChange(
                        null, Map.of("alpha", 2), null, null, null, null, null),
                "project");

        works("build", "Built");
        assertThat(offered().arguments().subAgents()).as("the reading").isEqualTo(2);
        reads("1", BLOCKING);
        final Offer rework = offered();
        final WorkRun restarted = opened();
        restarted.opened();

        assertThat(rework.binding().state()).isEqualTo("Reworking");
        assertThat(rework.arguments().subAgents()).as("the rework").isEqualTo(2);
        assertThat(Objects.requireNonNull(restarted.work("ST1")).offers())
                .as("sent again after a restart as it was ordered")
                .filteredOn(offer -> offer.id().equals(rework.id()))
                .extracting(offer -> offer.arguments().subAgents())
                .containsExactly(2);
        works("rework", "Reworked");
        assertThat(offered().arguments().subAgents()).as("the next reading").isEqualTo(2);
    }

    @Test
    void aTaskOfNoPlanTakesNoNumberOfSubAgents() {
        // Harm: a start from the board loses the sub-agents the project file allows.
        run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        org.fuin.porelo.planner.store.Basis.of(f.store.board()),
                        null,
                        "",
                        2,
                        null));
        assertThat(offered().arguments().subAgents()).as("the build").isNull();

        works("build", "Built");

        assertThat(offered().arguments().subAgents()).as("its reading").isNull();
    }

    @Test
    void aPlansReadingAndItsReworkTakeTheUnattendedModeTheirRulesOffer() {
        // Harm: a plan released for the night waits at its first reading for a press nobody makes.
        unattended("Reading");
        unattended("Reworking");
        released();

        assertThat(offered().arguments().mode()).as("the reading").isEqualTo("UNATTENDED");
        final Answer read = reads("1", BLOCKING);
        final Offer rework = WorkRunSupport.offerOf(read.work(), read.tasks().getFirst().offer());
        assertThat(rework.arguments().mode()).as("its rework").isEqualTo("UNATTENDED");
    }

    @Test
    void theLastRoundsBlockingReadingAsksThePerson() {
        // Harm: a plan reads and reworks one issue for ever, past the rounds the person allowed.
        released();
        reads("1", BLOCKING);
        works("rework", "Reworked");

        final Answer last = reads("2", BLOCKING);

        asks(last, "ROUND_LIMIT");
        assertThat(last.work().issues().get("AA1").rounds())
                .as("stopped at two of two")
                .isEqualTo(new ReadingCycle.Rounds(2, 2, true));
    }

    @Test
    void theKeysCountedAreTheTasksAPlanStartsForAnIssueReadWithFindingsToItsLimit() {
        // Harm: the release proposes fewer tasks than the plan starts and it stops in the night, or
        // the running plan keeps keys no task takes, and its assistant never starts.
        for (final String state : List.of("Building", "Reading", "Reworking")) {
            unattended(state);
        }
        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        final int proposed =
                draft.release().firstTasks()
                        + draft.release().heldBack()
                        + draft.release().laterTasks();
        run.releases()
                .release(
                        Objects.requireNonNull(run.plans(draft.plan().id())),
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");

        final List<Integer> wanted = new java.util.ArrayList<>();
        int started = 0;
        while (Objects.requireNonNull(run.work("ST1")).offers().stream()
                .anyMatch(o -> o.status().equals("OFFERED"))) {
            wanted.add(wanted());
            final boolean reading = offered().binding().reading();
            final Offered task = started("task-" + ++started);
            wanted.add(wanted());
            ended(task, "task-" + started, reading ? BLOCKING : "Done");
        }

        assertThat(started)
                .as("the build, a reading, its rework and the last reading")
                .isEqualTo(4);
        assertThat(proposed).as("the release proposes as many").isEqualTo(started);
        assertThat(wanted)
                .as("before and after each start, the keys of the tasks still to start")
                .containsExactly(4, 3, 3, 2, 2, 1, 1, 0);
        assertThat(wanted()).as("once the person is asked").isZero();
    }

    /** The keys the tasks of the plan's run still want. */
    private int wanted() {
        final Run now = Objects.requireNonNull(run.work("ST1"));
        return org.fuin.porelo.planner.core.porelo.ReleaseRepositories.of(
                        now, f.store.board(), f.store.work)
                .plus(PlanReleases.later(now, f.store.board(), f.store.work))
                .wanted()
                .values()
                .stream()
                .mapToInt(Integer::intValue)
                .sum();
    }

    @Test
    void findingsThatCannotBeReadAskThePerson() {
        // Harm: a rework starts with nothing to fix, since nobody could read what was found.
        released();

        asks(reads("1", "Findings:\n1. blocking | a.txt | x | not a line"), "INVALID_FINDINGS");
    }

    @Test
    void aReadingWhoseBlocksDisagreeIsReadAgainOnceByItself() {
        // Harm: a plan stands still for a block written twice, or reads one issue for ever.
        final String disagreeing = "Findings:\n1. blocking | a.txt | 3 | Broken.\n\nFindings: none";
        released();

        final Answer first = reads("1", disagreeing);

        assertThat(first.tasks()).as("its second reading").hasSize(1);
        assertThat(offered().binding().state()).as("where it reads").isEqualTo("Reading");
        assertThat(offered().arguments().readLanded())
                .as("the same build")
                .containsExactly("build");
        assertThat(first.work().issues().get("AA1").needsYou()).as("asks nobody").isFalse();

        asks(reads("2", disagreeing), "INVALID_FINDINGS");
    }

    @Test
    void aSecondReadingByItselfGoesOnWithWhatItFound() {
        // Harm: the blocking finding one of two blocks named is lost with the second reading.
        released();
        reads("1", "Findings:\n1. blocking | a.txt | 3 | Broken.\n\nFindings: none");

        reads("2", BLOCKING);

        assertThat(offered().binding().state()).as("its rework").isEqualTo("Reworking");
    }

    @Test
    void aReadingInNoPlanWhoseBlocksDisagreeAsksThePerson() {
        // Harm: a start from the board spends the person's agents on a reading nobody chose.
        run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        org.fuin.porelo.planner.store.Basis.of(f.store.board()),
                        null,
                        "",
                        2,
                        null));
        works("build", "Built");

        asks(
                reads("1", "Findings:\n1. blocking | a.txt | 3 | Broken.\n\nFindings: none"),
                "INVALID_FINDINGS");
    }

    @Test
    void aBlockingReadingOfARunInNoPlanAsksThePerson() {
        // Harm: a start from the board spends the person's agents on a rework nobody chose.
        run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        org.fuin.porelo.planner.store.Basis.of(f.store.board()),
                        null,
                        "",
                        2,
                        null));
        works("build", "Built");

        final Answer read = reads("1", BLOCKING);

        assertThat(read.work().plan()).as("in no plan").isNull();
        asks(read, "BLOCKING_FINDINGS");
    }

    @Test
    void aBlockingReadingThatEndsAfterItsPlanAsksThePerson() {
        // Harm: a rework is offered that nothing starts any more, and nobody is told.
        final String plan = released();
        final Offered reader = started("reading-1");
        final Plans plans = Objects.requireNonNull(run.plans(plan));
        final Plan now = Objects.requireNonNull(plans.plan());
        plans.end(now.revision(), "project");

        asks(ended(reader, "reading-1", BLOCKING), "BLOCKING_FINDINGS");
    }

    @Test
    void aReworkThatCannotBeOfferedLeavesTheReadingToThePerson() {
        // Harm: the planner drops the stop for a rework it cannot offer, so no choice is left.
        released();
        final Offered reader = started("reading-1");
        final Map<String, WorkRule> rules = new java.util.HashMap<>(f.store.work.rules());
        rules.remove("Reworking");
        f.store.work = new Work(rules, f.store.work.faults());

        asks(ended(reader, "reading-1", BLOCKING), "NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aBlockingReadingOfAnIssueAPersonTookOverAsksThePerson() {
        // Harm: an agent reworks the issue a person works by hand.
        released();
        final Offered reader = started("reading-1");
        final Board board = f.store.current;
        f.store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream().map(i -> with(i, Worker.MANUAL)).toList(),
                        board.repositories());

        asks(ended(reader, "reading-1", BLOCKING), "BLOCKING_FINDINGS");
    }

    @Test
    void aRestartAfterTheReadingOffersItsReworkOnce() {
        // Harm: a planner restarted between a reading's end and its rework starts none, or two.
        released();
        final Offered reader = started("reading-1");
        final String rework = ended(reader, "reading-1", BLOCKING).tasks().getFirst().offer();

        final WorkRun restarted = opened();
        restarted.opened();
        restarted.repair();
        final Answer again = restarted.report("reading-1", end(reader, BLOCKING));

        assertThat(again.tasks())
                .as("the end taken again names the same rework")
                .extracting(Offered::offer)
                .containsExactly(rework);
        assertThat(Objects.requireNonNull(restarted.work("ST1")).offers())
                .as("one rework in the record")
                .filteredOn(offer -> offer.binding().state().equals("Reworking"))
                .extracting(Offer::id, Offer::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(rework, "OFFERED"));
    }

    /** The reading waits for the person's choice under the reason, and nothing is offered. */
    private void asks(final Answer read, final String reason) {
        final NextStep.Progress progress = read.work().issues().get("AA1");
        assertThat(progress.reason()).as("why the person is asked").isEqualTo(reason);
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.rounds().stopped()).as("the reading waits for a choice").isTrue();
        assertThat(read.tasks()).as("no rework is offered").isEmpty();
        assertThat(state()).as("the issue stays where it was read").isEqualTo("Reading");
    }

    /** Releases a plan of AA1 and builds it; answers the plan's id. */
    private String released() {
        final String plan = releases();
        works("build", "Built");
        return plan;
    }

    /** Releases a plan of AA1; answers the plan's id. */
    private String releases() {
        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        final String plan = draft.plan().id();
        run.releases()
                .release(
                        Objects.requireNonNull(run.plans(plan)),
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
        return plan;
    }

    /** Lets the rule of {@code state} also run unattended. */
    private void unattended(final String state) {
        final WorkRule rule = f.store.work.rules().get(state);
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        state,
                        new WorkRule(
                                rule.from(),
                                rule.done(),
                                rule.then(),
                                rule.blocked(),
                                rule.per(),
                                List.of("AGENT", "UNATTENDED"),
                                rule.order(),
                                rule.models(),
                                rule.role()));
    }

    /** The one task offered now. */
    private Offer offered() {
        return Objects.requireNonNull(run.work("ST1")).offers().stream()
                .filter(o -> o.status().equals("OFFERED"))
                .findFirst()
                .orElseThrow();
    }

    /** Starts and ends the reading offered. */
    private Answer reads(final String round, final String answer) {
        return works("reading-" + round, answer);
    }

    /** Starts and ends the one task offered. */
    private Answer works(final String task, final String answer) {
        return ended(started(task), task, answer);
    }

    private Offered started(final String task) {
        final Run at = Objects.requireNonNull(run.work("ST1"));
        final List<Offer> offers =
                at.offers().stream().filter(o -> o.status().equals("OFFERED")).toList();
        assertThat(offers).as("one task is offered for %s", task).hasSize(1);
        final Offer offer = offers.getFirst();
        run.report(task, new Report(offer.id(), Event.STARTED, "box", "workstation", null));
        return new Offered(offer.id(), offer.arguments());
    }

    private Answer ended(final Offered offer, final String task, final String answer) {
        return run.report(task, end(offer, answer));
    }

    private static Report end(final Offered offer, final String answer) {
        return new Report(
                offer.offer(), Event.ENDED, "box", "workstation", WorkRunSupport.ended(answer));
    }

    private String state() {
        return f.store.board().issue("AA1").orElseThrow().state();
    }

    /** The planner over the record and the plans as they stand, as after a start. */
    private WorkRun opened() {
        return new WorkRun(
                f.store,
                f.store.rules,
                record,
                clock,
                f.told::add,
                f.queue,
                new PlanSetup(
                        codec,
                        new PlanSchedule(f.store::board),
                        work -> Maker.PERSON,
                        () -> PlanRules.DEFAULT,
                        () -> "plan-1",
                        f.told::add,
                        Installation.Fact::ready,
                        "host-1"));
    }

    /** The issue with an estimate, as a draft asks of each issue it releases, and its worker. */
    private static Issue with(final Issue issue, final Worker worker) {
        return new Issue(
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        issue.size(),
                        issue.blockedBy(),
                        issue.parent(),
                        issue.link(),
                        issue.text(),
                        worker,
                        issue.risk(),
                        2.0,
                        issue.minutes(),
                        issue.priority(),
                        issue.warnings(),
                        issue.waitsOn(),
                        issue.version(),
                        issue.labels(),
                        issue.stateSince(),
                        issue.created())
                .withPlan(issue.plan());
    }
}
