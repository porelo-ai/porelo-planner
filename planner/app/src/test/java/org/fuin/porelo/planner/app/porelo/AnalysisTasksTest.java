package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** Tests the start of an analysis's agent over Porelo's calls. */
class AnalysisTasksTest {

    private static final Role ROLE =
            new Role(
                    "reader",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    true,
                    true,
                    List.of(Role.Right.REPLY));

    private static AnalysisTasks tasks(final Map<String, Object> reply) {
        return new AnalysisTasks(
                new FakeCalls(method -> reply),
                "project",
                "machine-a",
                role -> ROLE,
                java.util.Set::of,
                (name, since) -> List.of());
    }

    private static AgentTasks.Start start() {
        return new AgentTasks.Start(
                "analysis-1",
                new Agent(
                        "lane-a",
                        Agent.Kind.LANE,
                        List.of("repo"),
                        false,
                        "reader",
                        "claude",
                        "opus"),
                "plan-1",
                "echo marker",
                Map.of(),
                "result.md");
    }

    // Harm: Porelo's own words of why it refused a start are dropped, so the person sees only an
    // exit code and a word.
    @Test
    void aStartPoreloRefusedSaysPorelosOwnWordsOfTheRefusal() {
        for (final Object output :
                List.<Object>of(
                        List.of(
                                "Checking the agent.",
                                "The model opus is not one claude takes."))) {
            assertThatThrownBy(
                            () ->
                                    tasks(
                                                    Map.of(
                                                            "exitCode",
                                                            64,
                                                            "reason",
                                                            "wrong_use",
                                                            "output",
                                                            output))
                                            .start(start()))
                    .as("%s", output)
                    .isInstanceOf(TaskRecords.Unanswered.class)
                    .hasMessageContaining("(exit code 64): wrong_use")
                    .hasMessageContaining("The model opus is not one claude takes.");
        }
    }

    // Harm: an analysis's agent is started as a task that runs nothing until someone attaches, so
    // no agent of the analysis ever works.
    @Test
    void eachAgentsStartOpensItsAttendedSessionAtOnce() {
        final Map<String, Object> asked = tasks(Map.of()).request(start(), "key").toDocument();

        assertThat(asked)
                .as("an agent's task whose session starts at once")
                .containsEntry("mode", "AGENT")
                .containsEntry("openSession", true);
    }

    // Harm: a reply without lines says something it was never told, or loses what it says today.
    @Test
    void aStartRefusedWithoutLinesSaysWhatItSaidBefore() {
        assertThatThrownBy(
                        () -> tasks(Map.of("exitCode", 64, "reason", "wrong_use")).start(start()))
                .isInstanceOf(TaskRecords.Unanswered.class)
                .hasMessage(
                        "Porelo's Start of the agent lane-a ended without a task (exit code 64):"
                                + " wrong_use");
    }

    // Harm: words Porelo said that turn a line or hide text reach the log and the answer as they
    // are.
    @Test
    void theWordsOfARefusalLoseWhatWouldTurnOrHideALine() {
        assertThatThrownBy(
                        () ->
                                tasks(
                                                Map.of(
                                                        "exitCode",
                                                        64,
                                                        "output",
                                                        List.of("bad\u001b[2Jwords\u202e")))
                                        .start(start()))
                .isInstanceOf(TaskRecords.Unanswered.class)
                .satisfies(
                        failed ->
                                assertThat(failed.getMessage())
                                        .doesNotContain("\u001b", "\u202e")
                                        .contains("bad"));
    }
}
