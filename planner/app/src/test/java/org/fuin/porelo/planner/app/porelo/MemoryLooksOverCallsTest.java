package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.MemoryLooks;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.work.Offered;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Porelo is asked whether memory is still short, without starting anything. */
class MemoryLooksOverCallsTest {

    private static final PoreloStarts.Offer OFFER =
            new PoreloStarts.Offer(
                    "example",
                    new Offered(
                            "k1",
                            new WorkOrder.Task(
                                    "repo",
                                    List.of("repo#1"),
                                    null,
                                    "claude",
                                    "opus",
                                    null,
                                    "UNATTENDED",
                                    "go")),
                    null,
                    60,
                    true,
                    "planner/r1",
                    null);

    private static MemoryLooks.Look look(final ScriptedPorelo calls) {
        return new MemoryLooksOverCalls(calls, project -> RepositoryKeys.SAME).look(OFFER);
    }

    // Harm: the plan shows no reason, or takes its issues while no start can succeed.
    @Test
    void shortMemoryIsToldInPorelosWordsAndTheStartsProjectAndRepositoryAreAsked() {
        final Map<String, Object> asked = new ConcurrentHashMap<>();
        final ScriptedPorelo calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        asked.put(method, parameters);
                        return Map.of(
                                "ready", false, "outcome", "MEMORY_SHORT", "detail", "2 GB free");
                    }
                };

        assertThat(look(calls)).isEqualTo(new MemoryLooks.Look.Short("2 GB free"));
        assertThat(asked)
                .as("CanStart alone, for what the start itself names")
                .isEqualTo(Map.of("CanStart", Map.of("project", "example", "repository", "repo")));
    }

    // Harm: a start waits for good on something that is not memory, unseen.
    @ParameterizedTest
    @ValueSource(strings = {"READY", "VAULT_LOCKED", "NO_PROJECT_FILE"})
    void anyOtherAnswerLetsTheStartGo(final String outcome) {
        assertThat(look(new FakeCalls(method -> Map.of("ready", false, "outcome", outcome))))
                .isEqualTo(new MemoryLooks.Look.Goes());
    }

    // Harm: a Porelo that restarts makes each waiting start take its issues again.
    @Test
    void noAnswerIsNotTakenForEnoughMemory() {
        assertThat(
                        look(
                                new FakeCalls(
                                        method -> {
                                            throw new TaskRecords.Unanswered("echo marker");
                                        })))
                .isEqualTo(new MemoryLooks.Look.Unanswered());
    }
}
