package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.deputy.DeputyTasks;
import org.junit.jupiter.api.Test;

/** What porelod's list says of the plans' deputies. */
class ListedDeputiesTest {

    private static DeputyTasks.Listed read(final Map<String, Object> members) {
        final Map<String, Object> task = new java.util.HashMap<>(members);
        task.put("callerKey", "key");
        final ListedDeputies deputies = new ListedDeputies(java.time.Clock.systemUTC());
        deputies.listed(answer(task));
        return java.util.Objects.requireNonNull(deputies.of("shop", "key"));
    }

    private static WatchAnswer answer(final Map<String, Object> task) {
        task.putIfAbsent("name", "box-1");
        task.putIfAbsent("project", "shop");
        return WatchAnswer.read(
                        ScriptedPorelo.whole(Operation.WATCH, Map.of("tasks", List.of(task))))
                .value();
    }

    // Harm: a deputy that waits for the person after a restart is taken for silent, and one that
    // cannot come back is waited for without an end.
    @Test
    void eachWordOfARestartIsReadAndOneNotKnownWaits() {
        assertThat(read(Map.of()).afterRestart()).isEqualTo(DeputyTasks.AfterRestart.RUNS);
        for (final Map.Entry<String, DeputyTasks.AfterRestart> each :
                Map.of(
                                "BACK", DeputyTasks.AfterRestart.RUNS,
                                "NOT_BACK", DeputyTasks.AfterRestart.NOT_BACK,
                                "HELD", DeputyTasks.AfterRestart.WAITS,
                                "WAITING", DeputyTasks.AfterRestart.WAITS,
                                "PERSON", DeputyTasks.AfterRestart.WAITS)
                        .entrySet()) {
            assertThat(read(Map.of("afterRestart", each.getKey())).afterRestart())
                    .as(each.getKey())
                    .isEqualTo(each.getValue());
        }
    }

    // Harm: the deputy's certificate ends unseen, and its calls are refused until it is silent.
    @Test
    void theCertificatesEndIsReadAndNoneOrAnUnreadableOneIsNone() {
        assertThat(read(Map.of("certifiedUntil", "2026-12-24T06:00:00Z")).certifiedUntil())
                .isEqualTo(Instant.parse("2026-12-24T06:00:00Z"));
        assertThat(read(Map.of("certifiedUntil", "")).certifiedUntil()).isNull();
        assertThat(read(Map.of("certifiedUntil", "echo marker")).certifiedUntil()).isNull();
    }

    // Harm: another project's task of the same key is taken for the plan's deputy.
    @Test
    void aTaskOfAnotherProjectOrKeyIsNone() {
        final ListedDeputies deputies = new ListedDeputies(java.time.Clock.systemUTC());
        assertThat(deputies.of("shop", "key")).as("before the first list").isNull();
        deputies.listed(answer(new java.util.HashMap<>(Map.of("callerKey", "key"))));
        assertThat(deputies.of("docs", "key")).isNull();
        assertThat(deputies.of("shop", "other")).isNull();
    }

    // Harm: no call of an assistant ever counts as its life, or another project's task keeps it
    // alive.
    @Test
    void aTasksKeyIsFoundByItsNameInItsProjectAlone() {
        final ListedDeputies deputies = new ListedDeputies(java.time.Clock.systemUTC());
        assertThat(deputies.key("shop", "watch")).as("before the first list").isNull();
        deputies.listed(
                answer(new java.util.HashMap<>(Map.of("callerKey", "key", "task", "watch"))));
        assertThat(deputies.key("shop", "watch")).isEqualTo("key");
        assertThat(deputies.key("shop", "box-1")).as("the container's name").isNull();
        assertThat(deputies.key("docs", "watch")).as("another project").isNull();
        deputies.listed(answer(new java.util.HashMap<>(Map.of("callerKey", "", "task", "watch"))));
        assertThat(deputies.key("shop", "watch")).as("a task without a key").isNull();
    }

    // Harm: a silent deputy is left standing for another agent's usage limit, or stopped at its
    // own.
    @Test
    void theAgentIsReadAsPoreloNamesIt() {
        assertThat(read(Map.of("agent", "codex")).agent()).isEqualTo("codex");
        assertThat(read(Map.of()).agent()).as("not named").isEmpty();
    }
}
