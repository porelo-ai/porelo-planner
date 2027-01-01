package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.junit.jupiter.api.Test;

/** Only the task Porelo lists under a key the planner recorded is the person's assistant. */
class BoardAssistantTasksTest {

    private static final String KEY = "4f2c1d7e-8a3b-4c5d-9e6f-0a1b2c3d4e5f";

    /** An assistant of no story. */
    private static final Map<String, BoardStart> PLAIN =
            Map.of(KEY, new BoardStart(Instant.EPOCH, null));

    private final Map<String, String> listed = new HashMap<>(Map.of("alpha/talk", KEY));

    private final BoardAssistantTasks tasks =
            new BoardAssistantTasks(
                    project -> project.equals("alpha") ? PLAIN : Map.of(),
                    (project, task) -> Optional.ofNullable(listed.get(project + "/" + task)));

    private static final AgentOperation MOVE = operation("moveIssues");

    private static AgentOperation operation(final String name) {
        return new AgentOperation(name, org.fuin.porelo.contracts.daemon.common.ToolAccess.WRITE);
    }

    private boolean assistant(final String project, final String task) {
        return tasks.judge(new TaskPrincipal(project, task), MOVE).assistant()
                == Caller.Assistant.YES;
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
                        project -> PLAIN,
                        (project, task) -> {
                            throw new TaskRecords.Unanswered("silent");
                        });

        assertThat(unread.judge(new TaskPrincipal("alpha", "talk"), MOVE).assistant())
                .isEqualTo(Caller.Assistant.UNREAD);
    }

    @Test
    void theListIsAskedForAnOperationThatNamesAStateAlone() {
        // Harm: every call of every task waits for Porelo's list.
        final BoardAssistantTasks asking =
                new BoardAssistantTasks(
                        project -> PLAIN,
                        (project, task) -> {
                            throw new AssertionError("asked");
                        });

        assertThat(
                        asking.judge(new TaskPrincipal("alpha", "talk"), operation("comment"))
                                .assistant())
                .isEqualTo(Caller.Assistant.NO);
    }

    @Test
    void theAssistantIsKnownWhereItMakesAnIssueAndMayDoNoMoreThere() {
        // Harm: its issue is made where no task works, or behind the reading by its own word.
        for (final String making : List.of("createIssue", "createStory")) {
            assertThat(tasks.judge(new TaskPrincipal("alpha", "talk"), operation(making)))
                    .as("%s by the assistant", making)
                    .isEqualTo(
                            new Caller(
                                    "task:alpha:talk", Caller.Assistant.YES_WITHOUT_RIGHTS, null));
            assertThat(tasks.judge(new TaskPrincipal("alpha", "build"), operation(making)))
                    .as("%s by another task", making)
                    .isEqualTo(new Caller("task:alpha:build"));
        }
    }
}
