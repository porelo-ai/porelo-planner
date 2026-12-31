package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.deputy.AssistantOrder;
import org.fuin.porelo.planner.core.deputy.DeputyOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Where a prompt that names the planner's tools says they are. */
class PlannerToolsTest {

    static Stream<Arguments> prompts() {
        return Stream.of(
                Arguments.of(
                        "the board's assistant",
                        BoardAssistant.offer(
                                        WorkProposalTest.board(),
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "List every issue",
                                        null,
                                        null)
                                .prompt(),
                        "getOutline"),
                Arguments.of(
                        "the plan's deputy",
                        DeputyOrder.of(
                                        "p",
                                        "plan-a",
                                        "Round 14",
                                        "key",
                                        role(),
                                        DeputyRules.BUILT_IN)
                                .offered()
                                .task()
                                .prompt(),
                        "getPlanWatch"),
                Arguments.of(
                        "the plan's assistant",
                        AssistantOrder.of(
                                        "p",
                                        "plan-a",
                                        "Round 14",
                                        "key",
                                        role(),
                                        AssistantRules.BUILT_IN)
                                .offered()
                                .task()
                                .prompt(),
                        "getPlanEvents"));
    }

    // Harm: the agent looks for the tools in its own list, finds none and says it cannot work.
    @ParameterizedTest(name = "{0}")
    @MethodSource("prompts")
    void aPromptThatNamesTheToolsSaysWhereTheyAre(
            final String whose, final String prompt, final String tool) {
        assertThat(prompt)
                .as("what %s is told", whose)
                .contains(tool)
                .containsOnlyOnce(PlannerTools.WHERE);
        assertThat(PlannerTools.WHERE)
                .as("the endpoint, how it is called and why the own list does not help")
                .contains("MCP endpoint", "curl", "PORELO_URL_PORELO_MCP", "tools/list")
                .contains("your own tool list does not show them");
    }

    private static Role role() {
        return new Role(
                "of-the-plan",
                Role.End.HANDS_BACK_RESULT,
                Role.Workspace.NONE,
                false,
                true,
                List.of(Role.Right.PLAN));
    }
}
