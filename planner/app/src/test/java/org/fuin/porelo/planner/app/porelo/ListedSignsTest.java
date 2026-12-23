package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.junit.jupiter.api.Test;

/** What of porelod's list tells that a task works, and what that it waits. */
class ListedSignsTest {

    private static final Map<String, Object> NO_LIMIT = Map.of("usageReached", List.of());

    @Test
    void aTaskAtWorkIsReadWithItsCounts() {
        // Harm: a task's sign of work is missed, so it is stopped while it works.
        assertThat(rows(Map.of("reports", 4, "held", 0, "activity", "WORKING"), NO_LIMIT))
                .containsExactly(new TaskSigns.Row("box-1", "key-1", 4, 0, 0, false));
        assertThat(waits(Map.of("held", 0, "afterRestart", "BACK")))
                .as("brought back after a restart")
                .isFalse();
        assertThat(waits(Map.of("held", 0, "screen", "NOT_WAITING", "asked", "DID_NOT_ASK")))
                .isFalse();
    }

    @Test
    void aTaskThatWaitsForThePersonOrForPoreloIsReadSo() {
        // Harm: a task is stopped as stalled since the person has not answered it yet.
        for (final Map<String, Object> waiting :
                List.<Map<String, Object>>of(
                        Map.of("held", 1),
                        Map.of("waiting", 1),
                        Map.of("waitingFor", "review"),
                        Map.of("activity", "WAITING"),
                        Map.of("screen", "WAITING"),
                        Map.of("asked", "ASKED"),
                        Map.of("afterRestart", "HELD"),
                        Map.of("afterRestart", "WAITING"),
                        Map.of("afterRestart", "NOT_BACK"),
                        Map.of("afterRestart", "PERSON"))) {
            final Map<String, Object> task = new HashMap<>(Map.of("held", 0));
            task.putAll(waiting);
            assertThat(waits(task)).as("%s", waiting).isTrue();
        }
        assertThat(waits(Map.of())).as("held items unread").isTrue();
    }

    @Test
    void aTaskWhoseAgentsLimitIsReachedWaits() {
        // Harm: every task of the night is stopped once the provider's limit is reached.
        final Map<String, Object> reached =
                Map.of("usageReached", List.of(Map.of("agent", "claude", "provider", "anthropic")));
        assertThat(rows(Map.of("held", 0, "agent", "claude"), reached).getFirst().waits())
                .as("its agent's")
                .isTrue();
        assertThat(rows(Map.of("held", 0, "agent", "codex"), reached).getFirst().waits())
                .as("another agent's")
                .isFalse();
    }

    private static boolean waits(final Map<String, Object> task) {
        return rows(task, NO_LIMIT).getFirst().waits();
    }

    private static List<TaskSigns.Row> rows(
            final Map<String, Object> task, final Map<String, Object> account) {
        final Map<String, Object> row =
                new HashMap<>(Map.of("name", "box-1", "callerKey", "key-1", "project", "shop"));
        row.putAll(task);
        final Map<String, Object> answer = new HashMap<>(account);
        answer.put("tasks", List.of(row));
        return ListedSigns.rows(
                WatchAnswer.read(ScriptedPorelo.whole(Operation.WATCH, answer)).value());
    }
}
