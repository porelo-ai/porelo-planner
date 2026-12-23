package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.deputy.DeputyOrder;
import org.junit.jupiter.api.Test;

/** What a plan's deputy is told first. */
class DeputyOrderTest {

    // Harm: the watch names no issue that asks, so a deputy that reads it alone answers nothing.
    @Test
    void theOrderNamesTheReadThatSaysWhatAsksAndWhatMayBeAnswered() {
        final Role role =
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE));
        final String prompt =
                DeputyOrder.of("example", "plan-a", "key", role, DeputyRules.BUILT_IN)
                        .offered()
                        .task()
                        .prompt();
        assertThat(prompt)
                .contains("getPlanWatch", "getPlanWork")
                .containsSubsequence("After each read", "getPlanWork", "Answer an issue");
    }
}
