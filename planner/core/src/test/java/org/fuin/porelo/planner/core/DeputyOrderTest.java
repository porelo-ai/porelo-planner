package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.fuin.porelo.planner.core.deputy.DeputyOrder;
import org.junit.jupiter.api.Test;

/** What a plan's deputy is told first. */
class DeputyOrderTest {

    // Harm: the watch names no issue that asks, so a deputy that reads it alone answers nothing.
    @Test
    void theOrderNamesTheReadThatSaysWhatAsksAndWhatMayBeAnswered() {
        final String prompt = task(DeputyRules.BUILT_IN).prompt();
        assertThat(prompt)
                .contains("getPlanWatch", "getPlanWork")
                .containsSubsequence("After each read", "getPlanWork", "Answer an issue");
    }

    // Harm: Porelo refuses to pick among several agents, and the one the person named is dropped.
    @Test
    void theOrderNamesTheAgentAndTheModelOfTheRulesAndNeitherWithoutThem() {
        final WorkOrder.Task named =
                task(new DeputyRules(1, Duration.ofMinutes(10), "claude", "claude-opus-5-5"));
        assertThat(named.agent()).isEqualTo("claude");
        assertThat(named.model()).isEqualTo("claude-opus-5-5");

        final WorkOrder.Task unnamed = task(DeputyRules.BUILT_IN);
        assertThat(unnamed.agent()).as("without an agent").isEmpty();
        assertThat(unnamed.model()).as("without a model").isEmpty();
    }

    private static WorkOrder.Task task(final DeputyRules rules) {
        final Role role =
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE));
        return DeputyOrder.of("example", "plan-a", "Round 14", "key", role, rules).offered().task();
    }
}
