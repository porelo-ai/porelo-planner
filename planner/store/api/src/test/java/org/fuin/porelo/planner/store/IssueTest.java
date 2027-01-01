package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class IssueTest {

    @Test
    void aSubIssueWorkedAsItsParentKeepsItsWarningsPriorityAndWaits() {
        // A store gives a sub-issue its parent's worker by a copy; one that dropped the warnings
        // would let a held sub-issue be worked and moved, one that dropped the waits would start it
        // over an open blocker.
        final Issue sub =
                new Issue(
                        "AB1.1",
                        "alpha",
                        "Part",
                        "Parked",
                        "S",
                        List.of(),
                        "AB1",
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        12.0,
                        3.0,
                        "High",
                        List.of(Warning.stateOutsideWorkflow()),
                        List.of(new Wait("owner/lib#7", false, null)));

        final Issue worked = sub.withWorkerAndRisk(Worker.MANUAL, Risk.HARM);

        assertThat(worked.worker()).as("the parent's worker").isEqualTo(Worker.MANUAL);
        assertThat(worked.risk()).as("the higher risk").isEqualTo(Risk.HARM);
        assertThat(worked)
                .as(
                        "everything else as it was, its own version too: an inherited worker is none of it")
                .isEqualTo(
                        new Issue(
                                "AB1.1",
                                "alpha",
                                "Part",
                                "Parked",
                                "S",
                                List.of(),
                                "AB1",
                                null,
                                "",
                                Worker.MANUAL,
                                Risk.HARM,
                                12.0,
                                3.0,
                                "High",
                                List.of(Warning.stateOutsideWorkflow()),
                                List.of(new Wait("owner/lib#7", false, null)),
                                sub.version()));
    }

    // Harm: an issue moved to another state keeps the time it entered the old one, so a question
    // about how long it waits is answered from the wrong state.
    @Test
    void anIssueMovedToAnotherStateHasNotStoodInItBeforeAndEveryOtherChangeKeepsItsTime() {
        final java.time.Instant since = java.time.Instant.parse("2026-11-01T10:00:00Z");
        final Issue issue =
                new Issue(
                                "AB1",
                                "alpha",
                                "One",
                                "Backlog",
                                "S",
                                List.of(),
                                null,
                                null,
                                "",
                                Worker.AGENT,
                                Risk.ORDINARY,
                                null,
                                null)
                        .withStateSince(since);

        assertThat(issue.stateSince()).isEqualTo(since);
        assertThat(issue.withState("Implementing").stateSince()).as("moved").isNull();
        assertThat(issue.withPriority("High").stateSince()).as("priority").isEqualTo(since);
        assertThat(issue.withLabels(List.of()).stateSince()).as("labels").isEqualTo(since);
        assertThat(issue.withWorkerAndRisk(Worker.MANUAL, Risk.HARM).stateSince())
                .as("worker and risk")
                .isEqualTo(since);
        assertThat(issue.withWaits(List.of()).stateSince()).as("waits").isEqualTo(since);
        assertThat(issue.withWarnings(List.of()).stateSince()).as("warnings").isEqualTo(since);
        assertThat(
                        new Issue(
                                        "AB1",
                                        "alpha",
                                        "One",
                                        "Backlog",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        Worker.AGENT,
                                        Risk.ORDINARY,
                                        null,
                                        null)
                                .stateSince())
                .as("a store that cannot tell")
                .isNull();
    }

    @Test
    void everyCopyOfAnIssueKeepsItsTokens() {
        // Harm: a write or a correction of the board copies the issue, and what it cost is gone
        // from the figures until the store is read anew.
        final Issue issue =
                new Issue(
                                "AB1",
                                "alpha",
                                "Part",
                                "Parked",
                                "S",
                                List.of(),
                                null,
                                null,
                                "",
                                Worker.AGENT,
                                Risk.ORDINARY)
                        .withTokens(1200.0);

        assertThat(
                        List.of(
                                issue.withNames(issue.names()),
                                issue.withVersion(issue.version()),
                                issue.withState("Done"),
                                issue.withStateSince(null),
                                issue.withCreated(null),
                                issue.withPlan("plan"),
                                issue.withPriority("High"),
                                issue.withWarnings(List.of()),
                                issue.withWorkerAndRisk(Worker.MANUAL, Risk.HARM),
                                issue.withBlockedBy(List.of()),
                                issue.withWaits(List.of()),
                                issue.withLabels(List.of())))
                .as("each copy")
                .extracting(Issue::tokens)
                .containsOnly(1200.0);
    }
}
