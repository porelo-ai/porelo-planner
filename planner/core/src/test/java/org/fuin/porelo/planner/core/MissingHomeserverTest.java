package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.porelo.FakeKeyStocks;
import org.fuin.porelo.planner.core.porelo.FakePoreloStarts;
import org.fuin.porelo.planner.core.porelo.FakeStartsHolds;
import org.fuin.porelo.planner.core.porelo.FakeTaskLookup;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanGroups;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Basis;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Work without a plan must still reach its readings and chosen rework. */
class MissingHomeserverTest {

    private final FakePoreloStarts porelo = new FakePoreloStarts();
    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
    private final FakePlanCodec codec = new FakePlanCodec();
    private final PlannedRecord record = new PlannedRecord(f.record, codec, f.clock);
    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.homeserverMissing());
    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    record,
                    f.clock,
                    f.told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new PlanSchedule(f.store::board, Map::of),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> "plan-full",
                            f.told::add,
                            installation::get,
                            "host-1"));

    @Test
    void workWithoutTheHomeserverBuildsReadsAndReworksInOrderWithoutAPlanOrItsGate() {
        // Harm: a computer without the homeserver writes a plan or its bounds prevent the next
        // task.
        final List<String> started = new ArrayList<>();
        final Offered build = order();
        start(build, "build", started);
        final Offered reading = end(build, "build", "Built").tasks().getFirst();
        start(reading, "reading", started);
        final var blocked =
                end(reading, "reading", "Findings:\n1. blocking | - | - | Preserve data");
        assertThat(blocked.tasks()).as("rework waits for the person's choice").isEmpty();
        final Offered rework =
                run.choose(
                                "ST1",
                                "AA1",
                                1,
                                ReadingCycle.Choice.REWORK,
                                "",
                                Basis.of(f.store.board()),
                                null)
                        .tasks()
                        .getFirst();
        start(rework, "rework", started);
        end(rework, "rework", "Reworked");

        assertThat(porelo.script().calls()).as("one Porelo Start per task").hasSize(3);
        assertThat(started)
                .as("the tasks start in their work order")
                .containsExactly("build", "reading", "rework");
        assertThat(Objects.requireNonNull(run.work("ST1")).issues().get("AA1").rounds().rounds())
                .as("work progress is retained without plan events")
                .isEqualTo(1);
        assertThat(record.planIds()).as("no plan's journal").isEmpty();
        assertThat(record.plan("plan-full").read(1, Integer.MAX_VALUE).lines())
                .as("no plan events or conversation identity")
                .isEmpty();
        assertThat(record.plan("plan-full").plan()).as("no plan file").isNull();
        assertThat(run.snapshot().planEvents()).as("no pending plan events").isEmpty();
        assertThat(run.plans()).as("no plan selected").isNull();
        assertThat(Objects.requireNonNull(run.work("ST1")).plan())
                .as("the run belongs to no plan")
                .isNull();
    }

    @Test
    void installingTheHomeserverDoesNotAdoptTheRunStartedWithoutAPlan() {
        // Harm: changing installation adds bounds to work that was started without them.
        final Offered build = order();
        installation.set(Installation.Fact.ready());
        start(build, "build", new ArrayList<>());
        end(build, "build", "Built");
        assertThat(record.planIds()).as("no plan's journal").isEmpty();
        assertThat(record.plan("plan-full").read(1, Integer.MAX_VALUE).lines())
                .as("only a new run may start a plan after the switch")
                .isEmpty();
    }

    @Test
    void anUnreadableFactRefusesARunIntoAPlanBeforeItCanBeSavedOrStarted() {
        // Harm: an unknown installation silently enables plan writes and dispatches work.
        installation.set(Installation.Fact.unreadable("The installation answer is missing."));
        final WorkRefusal refused =
                catchThrowableOfType(
                        () ->
                                run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                2,
                                                null),
                                        org.fuin.porelo.planner.core.work.Start.into("plan-full")),
                        WorkRefusal.class);
        assertThat(refused).as("the unreadable fact is a refusal").isNotNull();
        assertThat(refused.name())
                .as("the refusal names the failure")
                .isEqualTo("InstallationUnreadable");
        assertThat(refused.getMessage())
                .as("the port's reason is preserved")
                .contains("The installation answer is missing.");
        assertThat(run.snapshot().runs()).as("no work dispatched on a guess").isEmpty();
        assertThat(record.planIds()).as("no plan's journal").isEmpty();
        assertThat(record.plan("plan-full").read(1, Integer.MAX_VALUE).lines())
                .as("nothing journaled")
                .isEmpty();
    }

    @Test
    void aReleasedPlansStoryIsRefusedRatherThanRunBesideItsPlan() {
        // Harm: the homeserver goes between a release and an order, and the story runs free of its
        // plan's lanes and WIP limit while its issues carry the plan's mark.
        final WorkRefusal refused =
                catchThrowableOfType(
                        () ->
                                run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                2,
                                                null),
                                        org.fuin.porelo.planner.core.work.Start.into("plan-full")),
                        WorkRefusal.class);
        assertThat(refused).as("the order is refused").isNotNull();
        assertThat(refused.name()).isEqualTo("PlansNeedHomeserver");
        assertThat(run.snapshot().runs()).as("no run beside the plan").isEmpty();
    }

    @Test
    void aRunOfAPlanIsNeverSavedWithoutItsEventsHoweverLateTheHomeserverGoes() {
        // Harm: the homeserver goes between the choice of the plan and the write, and the plan's
        // run is kept while its log knows nothing of it.
        boolean refused = false;
        boolean ordered = false;
        for (int there = 0; there < 12; there++) {
            final Flipping flipping = new Flipping();
            final WorkRunSupport.Fixture g = new WorkRunSupport.Fixture();
            final WorkRun late = planned(g, flipping);
            g.store.mark("ST1", "host-1/plan-1");
            flipping.missingAfter(there);
            try {
                orderInto(late, g);
                ordered = true;
            } catch (final WorkRefusal refusal) {
                refused = true;
                assertThat(refusal.name())
                        .as("the refusal after %s reads", there)
                        .isEqualTo("PlansNeedHomeserver");
            }
            flipping.ready();
            final boolean inPlan =
                    late.snapshot().runs().values().stream()
                            .anyMatch(each -> "plan-1".equals(each.plan()));
            final Plans plans = late.plans("plan-1");
            assertThat(inPlan)
                    .as("a run of the plan beside its log, after %s reads", there)
                    .isEqualTo(plans != null && plans.plan() != null);
        }
        assertThat(refused).as("a homeserver gone early refuses").isTrue();
        assertThat(ordered).as("one that stays long enough does not").isTrue();
    }

    @Test
    void aPlanIsNotTakenForEndedWhenTheHomeserverGoesWhileItIsLookedAt() {
        // Harm: the plan's log keeps no move any more, until the planner starts again.
        for (int there = 1; there < 6; there++) {
            final Flipping flipping = new Flipping();
            final WorkRunSupport.Fixture g = new WorkRunSupport.Fixture();
            final WorkRun looked = planned(g, flipping);
            g.store.mark("ST1", "host-1/plan-1");
            orderInto(looked, g);
            final Plans plans = Objects.requireNonNull(looked.plans("plan-1"), "plans");
            plans.saved();
            flipping.missingAfter(there);
            plans.polled(g.store.current);
            flipping.ready();
            plans.polled(g.store.current);

            g.store.current = WorkRunSupport.moved(g.store.current, "AA1", "Review");
            plans.polled(g.store.current);

            assertThat(plans.kept())
                    .as("the move after the homeserver came back, gone after %s reads", there)
                    .anyMatch(event -> "Review".equals(event.change().get("to")));
        }
    }

    /** An installation whose homeserver goes after some more reads. */
    private static final class Flipping implements Installation {

        private int left = Integer.MAX_VALUE;

        @Override
        public synchronized Fact read() {
            if (left == Integer.MAX_VALUE) {
                return Fact.ready();
            }
            if (left == 0) {
                return Fact.homeserverMissing();
            }
            left--;
            return Fact.ready();
        }

        synchronized void missingAfter(final int reads) {
            left = reads;
        }

        synchronized void ready() {
            left = Integer.MAX_VALUE;
        }
    }

    private static WorkRun planned(
            final WorkRunSupport.Fixture g, final Installation installation) {
        final FakePlanCodec codec = new FakePlanCodec();
        return new WorkRun(
                g.store,
                g.store.rules,
                new PlannedRecord(g.record, codec, g.clock),
                g.clock,
                g.told::add,
                g.queue,
                new PlanSetup(
                        codec,
                        new PlanSchedule(g.store::board, Map::of),
                        work -> Maker.PERSON,
                        () -> PlanRules.DEFAULT,
                        () -> "plan-1",
                        g.told::add,
                        installation,
                        "host-1"));
    }

    private static void orderInto(final WorkRun into, final WorkRunSupport.Fixture g) {
        into.order(
                "ST1",
                "Building",
                new WorkOrder.Decision("AGENT", Basis.of(g.store.board()), null, "", 2, null),
                org.fuin.porelo.planner.core.work.Start.into("plan-1"));
    }

    @Test
    void aStartOnAStoryNeedsNoInstallationReadSinceItEntersNoPlan() {
        // Harm: a Start on a story, which makes no plan, is refused for a fact only a plan needs.
        installation.set(Installation.Fact.unreadable("The installation answer is missing."));

        order();

        assertThat(Objects.requireNonNull(run.work("ST1")).plan())
                .as("the run belongs to no plan")
                .isNull();
        assertThat(record.planIds()).as("no plan's journal").isEmpty();
    }

    private Offered order() {
        return run.order(
                        "ST1",
                        "Building",
                        new WorkOrder.Decision(
                                "AGENT", Basis.of(f.store.board()), null, "", 2, null))
                .tasks()
                .getFirst();
    }

    private void start(final Offered offered, final String task, final List<String> started) {
        final PlanStarts starts =
                new PlanStarts(
                        new PlanGroups(
                                () -> {
                                    final List<org.fuin.porelo.planner.core.plan.Plan> read =
                                            new ArrayList<>();
                                    for (final Plans each : run.allPlans()) {
                                        final org.fuin.porelo.planner.core.plan.@Nullable Plan
                                                plan = each.plan();
                                        if (plan != null) {
                                            read.add(plan);
                                        }
                                    }
                                    return new PlanGroups.Standing(read, Set.of());
                                },
                                id -> PlanGroups.storyOf(run.snapshot(), id),
                                id -> PlanGroups.planOf(run.snapshot(), id)),
                        () -> {
                            throw new AssertionError("no plan reads its start conditions");
                        },
                        running -> {
                            throw new AssertionError("no plan measures its usage");
                        },
                        held -> {
                            throw new AssertionError("no plan writes holds");
                        },
                        PlanStarts.Deputies.NONE,
                        f.clock);
        assertThat(
                        starts.decide(
                                List.of(
                                        new OfferStarts.Candidate(
                                                offered,
                                                null,
                                                Objects.requireNonNull(run.work("ST1")).id(),
                                                true)),
                                Set.of(),
                                new StartsHolds.Held.None(),
                                List.of()))
                .as("the offer starts without a plan gate")
                .isNull();
        porelo.script().then(new PoreloStarts.Outcome.Started(task));
        final OfferStarts offers =
                new OfferStarts(
                        porelo,
                        new FakeTaskLookup(),
                        report -> {
                            throw new AssertionError("a start was refused: " + report);
                        },
                        "workstation",
                        new StockEnds(new FakeKeyStocks()),
                        new FakeStartsHolds(),
                        new OfferStarts.KeyAsk(
                                java.time.Duration.ofMinutes(1),
                                f.clock,
                                (project, offer, on) -> {}),
                        starts);
        offers.pass(
                "project",
                List.of(
                        new OfferStarts.Candidate(
                                offered,
                                null,
                                Objects.requireNonNull(run.work("ST1")).id(),
                                true)));
        assertThat(offers.result("project", offered.offer()))
                .as("Porelo accepted the ungated start")
                .isInstanceOf(StartResult.Started.class);
        run.report(task, new Report(offered.offer(), Event.STARTED, "box", "workstation", null));
        started.add(task);
    }

    private org.fuin.porelo.planner.core.work.Answer end(
            final Offered offered, final String task, final String text) {
        return run.report(
                task,
                new Report(
                        offered.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        WorkRunSupport.ended(text)));
    }
}
