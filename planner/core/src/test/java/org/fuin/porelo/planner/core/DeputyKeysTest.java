package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.PlanDeputy;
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
        final Plan plan =
                new Plan(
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
}
