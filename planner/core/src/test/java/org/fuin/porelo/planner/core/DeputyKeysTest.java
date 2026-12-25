package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** The keys a release has to hold for a plan's deputy. */
class DeputyKeysTest {

    private static final Work RULES =
            new Work(
                    Map.of(),
                    List.of(),
                    Map.of(
                            "deputy",
                            new Role(
                                    "deputy",
                                    Role.End.HANDS_BACK_RESULT,
                                    Role.Workspace.NONE,
                                    false,
                                    true,
                                    List.of(Role.Right.REPORT, Role.Right.DECIDE))),
                    null);

    // Harm: a plan of a night runs out of keys for its deputy and stands still until the morning.
    @Test
    void aDeputyTakesAKeyForEachOfItsRunsUntilThePlanEnds() {
        assertThat(DeputyKeys.starts(Duration.ZERO)).isEqualTo(1);
        assertThat(DeputyKeys.starts(Duration.ofHours(4))).isEqualTo(1);
        assertThat(DeputyKeys.starts(Duration.ofHours(4).plusSeconds(1))).isEqualTo(2);
        assertThat(DeputyKeys.starts(Duration.ofHours(12))).isEqualTo(3);
    }

    // Harm: the keys are released for the plan's repositories alone, and Porelo refuses the deputy.
    @Test
    void aDraftNamesThemInTheProjectsOwnRepository() {
        final PlanReleases.DraftRelease alone =
                new PlanReleases.DraftRelease(
                        2,
                        1,
                        4,
                        new ReleaseRepositories(Map.of("other", 3), false, true),
                        List.of(),
                        List.of());

        final PlanReleases.DraftRelease both = DeputyKeys.added(alone, RULES, "own");

        assertThat(both.firstTasks()).as("with the deputy").isEqualTo(3);
        assertThat(both.laterTasks()).as("with its restarts in 12 hours").isEqualTo(6);
        assertThat(both.repositories().wanted()).isEqualTo(Map.of("other", 3, "own", 3));
        assertThat(DeputyKeys.added(alone, RULES, null).repositories().known()).isFalse();
        assertThat(DeputyKeys.added(alone, new Work(Map.of(), List.of(), Map.of(), null), "own"))
                .as("no deputy role")
                .isEqualTo(alone);
    }

    // Harm: the stock is topped up without the deputy, and the plan stands still at its next start.
    @Test
    void aRunningPlanStillNeedsAKeyForEachRunLeftAndOneIsAlwaysKept() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final Plan plan = plan(now);
        final PlanDeputy runs =
                PlanDeputy.NONE
                        .ordered(new PlanDeputy.Current("key", RULES.roles().get("deputy"), now))
                        .running("task", now);

        assertThat(DeputyKeys.wanted(plan, PlanDeputy.NONE, RULES, "own", now).wanted())
                .isEqualTo(Map.of("own", 3));
        assertThat(DeputyKeys.wanted(plan, runs, RULES, "own", now).wanted())
                .as("the one that runs drew its key")
                .isEqualTo(Map.of("own", 2));
        assertThat(
                        DeputyKeys.wanted(plan, runs, RULES, "own", now.plus(Duration.ofHours(8)))
                                .wanted())
                .isEqualTo(Map.of("own", 1));
    }

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    private static final Snapshot NEW = new Snapshot(0, Map.of());

    /** The rules with both roles. */
    private static final Work BOTH =
            new Work(
                    Map.of(),
                    List.of(),
                    Map.of("assistant", ASSISTANT, "deputy", RULES.roles().get("deputy")),
                    null);

    private static final Work ASSISTANT_ALONE =
            new Work(Map.of(), List.of(), Map.of("assistant", ASSISTANT), null);

    // Harm: a plan is released without the keys of its assistant, which then never starts, or takes
    // the keys of an issue.
    @Test
    void aDraftNamesTheAssistantsKeysTooAlsoWhereNoDeputyIsNamed() {
        final PlanReleases.DraftRelease alone =
                new PlanReleases.DraftRelease(
                        2, 1, 4, ReleaseRepositories.NONE, List.of(), List.of());

        final PlanReleases.DraftRelease both = DeputyKeys.added(alone, BOTH, "own");
        assertThat(both.firstTasks()).as("the first of each").isEqualTo(4);
        assertThat(both.laterTasks()).as("the restarts of each").isEqualTo(8);
        assertThat(both.repositories().wanted()).as("the keys").isEqualTo(Map.of("own", 6));

        final PlanReleases.DraftRelease one = DeputyKeys.added(alone, ASSISTANT_ALONE, "own");
        assertThat(one.firstTasks()).as("without a deputy").isEqualTo(3);
        assertThat(one.laterTasks()).as("its restarts").isEqualTo(6);
        assertThat(one.repositories().wanted()).as("its keys").isEqualTo(Map.of("own", 3));
    }

    // Harm: a running plan is topped up without its assistant's keys, so its last ones go to it.
    @Test
    void aRunningPlansStockWantsTheAssistantsKeysToo() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final PlanDeputy runs =
                PlanDeputy.NONE
                        .ordered(new PlanDeputy.Current("key", ASSISTANT, now))
                        .running("task", now);
        final Snapshot started = NEW.withAssistants(Map.of("plan-1", runs));

        assertThat(DeputyKeys.wanted(plan(now), NEW, BOTH, "own", now).wanted())
                .as("three runs of each in nine hours")
                .isEqualTo(Map.of("own", 6));
        assertThat(DeputyKeys.wanted(plan(now), started, BOTH, "own", now).wanted())
                .as("the assistant that runs drew its key")
                .isEqualTo(Map.of("own", 5));
        assertThat(DeputyKeys.wanted(plan(now), started, ASSISTANT_ALONE, "own", now).wanted())
                .as("without a deputy")
                .isEqualTo(Map.of("own", 2));
    }

    // Harm: the assistant draws the key an issue of the plan or the plan's deputy waits for.
    @Test
    void theOpenWorkAndTheDeputyComeBeforeTheAssistant() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        f.order();
        final Run run = Objects.requireNonNull(f.record.value.runs().get("ST1"));
        final Work work = f.store.rules.current();
        final Map<String, Role> roles = new HashMap<>(work.roles());
        roles.putAll(BOTH.roles());
        final Work both = new Work(work.rules(), List.of(), roles, null);
        final int waiting =
                ReleaseRepositories.of(of(run, "plan-1"), f.store.board(), both)
                        .wanted()
                        .values()
                        .stream()
                        .mapToInt(Integer::intValue)
                        .sum();
        assertThat(waiting).as("the run's tasks that wait for a key").isPositive();

        final Snapshot record =
                new Snapshot(1, Map.of("ST1", of(run, "plan-1"), "ST2", of(run, "plan-2")));
        assertThat(
                        DeputyKeys.beforeAssistant(plan(now), record, f.store.board(), both, now)
                                .wanted()
                                .values()
                                .stream()
                                .mapToInt(Integer::intValue)
                                .sum())
                .as("the plan's own waiting tasks and three deputies")
                .isEqualTo(waiting + 3);
    }

    /** The run as a run of the plan given, its tasks started by the planner without a press. */
    private static Run of(final Run r, final String plan) {
        return new Run(
                r.id(),
                plan,
                r.story(),
                r.to(),
                r.mode(),
                r.comment(),
                r.coordinator(),
                r.readingRounds(),
                r.issueReadingRounds(),
                r.repositories(),
                r.since(),
                r.offers().stream().map(DeputyKeysTest::unattended).toList(),
                r.issues(),
                r.stopped(),
                r.halted(),
                r.pending(),
                r.places(),
                r.placeOffers(),
                r.heldBack());
    }

    private static Offer unattended(final Offer o) {
        final WorkOrder.Task task = o.arguments();
        return new Offer(
                o.id(),
                new WorkOrder.Task(
                        task.repository(),
                        task.issues(),
                        task.role(),
                        task.agent(),
                        task.model(),
                        task.effort(),
                        "UNATTENDED",
                        task.prompt()),
                o.binding(),
                o.status(),
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal(),
                o.claim(),
                o.judged());
    }

    private static Plan plan(final Instant now) {
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                now,
                new Scope(List.of()),
                new Bounds(now.plus(Duration.ofHours(9)), 600_000_000L, Map.of(), Map.of()),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }
}
