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
class MinimalInstallationTest {

    private final FakePoreloStarts porelo = new FakePoreloStarts();
    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
    private final FakePlanCodec codec = new FakePlanCodec();
    private final PlannedRecord record = new PlannedRecord(f.record, codec, f.clock);
    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(
                    Installation.Fact.minimal("Open the installation", "echo marker"));
    private final WorkRun run =
            new WorkRun(
                    f.store,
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
    void minimalWorkBuildsReadsAndReworksInOrderWithoutAPlanOrItsGate() {
        // Harm: a minimal installation writes a plan or its bounds prevent the next task.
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
                .as("a minimal run belongs to no plan")
                .isNull();
    }

    @Test
    void makingTheInstallationFullDoesNotAdoptTheRunStartedWithoutAPlan() {
        // Harm: changing installation adds bounds to work that was started without them.
        final Offered build = order();
        installation.set(Installation.Fact.full());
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
                                    return read;
                                },
                                id -> PlanGroups.storyOf(run.snapshot(), id),
                                id -> PlanGroups.planOf(run.snapshot(), id)),
                        () -> {
                            throw new AssertionError("no plan reads its start conditions");
                        },
                        held -> {
                            throw new AssertionError("no plan writes holds");
                        },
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
                                new StartsHolds.Held.None()))
                .as("the offer starts without a plan gate")
                .isNull();
        porelo.script().then(new PoreloStarts.Outcome.Started(task));
        final OfferStarts offers =
                new OfferStarts(
                        porelo,
                        new FakeTaskLookup(),
                        report -> {
                            throw new AssertionError("a minimal start was refused: " + report);
                        },
                        "workstation",
                        new StockEnds(new FakeKeyStocks()),
                        new FakeStartsHolds(),
                        new OfferStarts.KeyAsk(
                                java.time.Duration.ofMinutes(1), f.clock, (project, offer) -> {}),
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
