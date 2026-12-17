package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.SaveMoves;
import org.junit.jupiter.api.Test;

class OutboxPlanSavesTest {

    // Harm: a save whose item two running plans hold is told in one of them as if it were that
    // plan's alone, or kept due twice, so one plan's log names a move another plan also owns.
    @Test
    void aCommandWhoseMovesTwoRunningPlansTellIsRefusedNamingTheCommandAndBothPlans() {
        final List<SaveMoves> found = Arrays.asList(null, moves("plan-a"), null, moves("plan-b"));

        assertThatThrownBy(() -> OutboxPlanSaves.one("group-1/0", found))
                .as("never one PlanDue for one of them, never a second")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("group-1/0")
                .hasMessageContaining("plan-a")
                .hasMessageContaining("plan-b");
    }

    @Test
    void aCommandOneRunningPlanTellsIsThatPlansAndOneNoneTellsIsNoPlans() {
        final SaveMoves own = moves("plan-a");

        assertThat(OutboxPlanSaves.one("group-1/0", Arrays.asList(null, own, null)))
                .as("the one plan's moves")
                .isSameAs(own);
        assertThat(OutboxPlanSaves.one("group-1/1", Arrays.asList(null, null)))
                .as("no plan tells it")
                .isNull();
    }

    private static SaveMoves moves(final String plan) {
        return new SaveMoves(
                plan,
                3,
                List.of(
                        new SaveMoves.Move(
                                "AA1",
                                "ST1",
                                "Ready",
                                "Building",
                                Maker.PERSON,
                                PlanReasons.MOVED)));
    }
}
