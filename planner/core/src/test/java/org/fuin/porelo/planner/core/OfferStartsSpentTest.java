package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** A run that has nothing left to draw a key for has its key stock ended. */
class OfferStartsSpentTest {

    @Test
    void aRunOfAnIssueOfNoStoryIsSpentOnceItsIssueLeftTheStateItsRuleStartsFrom() {
        // Harm: the key stock of a run of an issue of no story stays drawable after its work is
        // done, as the run names no story the board holds.
        final Snapshot snapshot = new Snapshot(1, Map.of("AA1.1", run("AA1.1")));

        assertThat(
                        OfferStarts.waiting(
                                        snapshot,
                                        NextStepTest.board("Backlog", "Review"),
                                        NextStepTest.rules(),
                                        Set.of())
                                .ended())
                .as("its issue in review: nothing left to start")
                .containsExactly("run-AA1.1");
        assertThat(
                        OfferStarts.waiting(
                                        snapshot,
                                        NextStepTest.board("Backlog", "Backlog"),
                                        NextStepTest.rules(),
                                        Set.of())
                                .ended())
                .as("its issue still in the backlog: its stock stays")
                .isEmpty();
    }

    private static Run run(final String issue) {
        return new Run(
                "run-" + issue,
                "plan-1",
                issue,
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(),
                Map.of(issue, NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }
}
