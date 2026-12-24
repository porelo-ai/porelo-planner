package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** The keys a plan's stock is to hold, its deputy's among them. */
class PlanStockDeputyTest {

    // Harm: the window says the plan has keys enough, and its deputy finds none at its next start.
    @Test
    void aPlansStockCountsTheKeysItsDeputyStillDraws() {
        final ProjectWorkReply answer =
                ProjectWorks.of(
                        RenamedRepositories.BOARD,
                        new Work(Map.of(), List.of()),
                        new Snapshot(1, Map.of()),
                        TaskHelds.Counts.NONE,
                        Set.of(),
                        KeyStocks.unavailable(),
                        "one",
                        null,
                        null,
                        null,
                        null,
                        Map.of(
                                "plan-a",
                                new ReleaseRepositories(Map.of("porelo-project", 3), false, true)));

        assertThat(answer.planStocks())
                .singleElement()
                .satisfies(
                        stock -> {
                            assertThat(stock.plan()).isEqualTo("plan-a");
                            assertThat(stock.keysWanted()).isEqualTo(3);
                            assertThat(stock.needsYou()).isFalse();
                            assertThat(stock.releaseRepositories())
                                    .singleElement()
                                    .satisfies(
                                            each ->
                                                    assertThat(each.repository())
                                                            .as("the key Porelo certifies it by")
                                                            .isEqualTo("porelo"));
                        });
    }

    // Harm: the release of an analysis names a repository Porelo does not know, or another one.
    @Test
    void anAnalysissReleaseNamesPorelosKeysAndLeavesOutWhatTheProjectDoesNotName() {
        assertThat(
                        AnalysisService.release(
                                        "a1",
                                        List.of(lane("porelo"), lane("porelo-frontend"), lane("x")),
                                        0,
                                        java.time.Instant.parse("2030-01-01T00:00:00Z"),
                                        () -> RenamedRepositories.KEYS)
                                .releaseRepositories())
                .extracting(org.fuin.porelo.contracts.planner.ReleaseRepository::repository)
                .containsExactly("core", "frontend");
    }

    private static org.fuin.porelo.planner.analysis.Agent lane(final String repository) {
        return new org.fuin.porelo.planner.analysis.Agent(
                "lane-" + repository,
                org.fuin.porelo.planner.analysis.Agent.Kind.LANE,
                List.of(repository),
                false,
                "reader",
                "claude",
                "opus");
    }
}
