package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** Only the task Porelo lists under a key the planner recorded is the person's assistant. */
class BoardAssistantTasksTest {

    private static final String KEY = "4f2c1d7e-8a3b-4c5d-9e6f-0a1b2c3d4e5f";

    private final Map<String, String> listed = new HashMap<>(Map.of("alpha/talk", KEY));

    private final BoardAssistantTasks tasks =
            new BoardAssistantTasks(
                    project -> project.equals("alpha") ? Set.of(KEY) : Set.of(),
                    (project, task) -> Optional.ofNullable(listed.get(project + "/" + task)));

    private static final AgentOperation MOVE = operation("moveIssues");

    private static AgentOperation operation(final String name) {
        return new AgentOperation(name, org.fuin.porelo.contracts.daemon.common.ToolAccess.WRITE);
    }

    private boolean assistant(final String project, final String task) {
        return tasks.judge(new TaskPrincipal(project, task), MOVE) == Caller.Assistant.YES;
    }

    @Test
    void theTaskListedUnderTheRecordedKeyIsTheAssistant() {
        // Harm: the person's assistant cannot do what it was started for.
        assertThat(assistant("alpha", "talk")).isTrue();
    }

    @Test
    void noOtherTaskIsWhateverItsNameKeyOrProject() {
        // Harm: a task gives itself the person's rights by a key or a name that looks like one.
        listed.put("alpha/build", "9f2c1d7e-8a3b-4c5d-9e6f-0a1b2c3d4e5f");
        listed.put("alpha/plain", "");
        listed.put("beta/talk", KEY);

        assertThat(assistant("alpha", "build")).as("another key").isFalse();
        assertThat(assistant("alpha", "plain")).as("no key").isFalse();
        assertThat(assistant("beta", "talk")).as("a project without one").isFalse();
    }

    @Test
    void anEndedAssistantIsNoneAnyMore() {
        // Harm: a certificate that holds on after the task's end still rejects issues.
        listed.clear();

        assertThat(assistant("alpha", "talk")).isFalse();
    }

    @Test
    void whileTheListIsNotReadNobodySaysThatItIsNot() {
        // Harm: a task passes as the assistant, or the assistant is refused as another task.
        final BoardAssistantTasks unread =
                new BoardAssistantTasks(
                        project -> Set.of(KEY),
                        (project, task) -> {
                            throw new TaskRecords.Unanswered("silent");
                        });

        assertThat(unread.judge(new TaskPrincipal("alpha", "talk"), MOVE))
                .isEqualTo(Caller.Assistant.UNREAD);
    }

    @Test
    void theListIsAskedForAnOperationThatNamesAStateAlone() {
        // Harm: every call of every task waits for Porelo's list.
        final BoardAssistantTasks asking =
                new BoardAssistantTasks(
                        project -> Set.of(KEY),
                        (project, task) -> {
                            throw new AssertionError("asked");
                        });

        assertThat(asking.judge(new TaskPrincipal("alpha", "talk"), operation("comment")))
                .isEqualTo(Caller.Assistant.NO);
    }
}
