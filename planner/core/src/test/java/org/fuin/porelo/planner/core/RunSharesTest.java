package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecord.Call;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What one run of a task gives each issue it worked. Harm: an issue's sums hold another's work. */
class RunSharesTest {

    private static final Instant START = Instant.parse("2026-11-10T08:00:00Z");

    @Test
    void anIssueGetsItsOwnCallsAndAnEvenPartOfTheRest() {
        // Harm: the issue whose sub-agent worked longest is measured as the one that did least.
        final List<RunShares.Share> shares =
                RunShares.of(
                        record(
                                60,
                                null,
                                List.of("Own#1", "own#2"),
                                call("own#1", 0, 30, null),
                                call("OWN#1", 20, 40, null)));

        assertThat(shares)
                .as("40 minutes of its calls, each moment once, and 10 of the other 20")
                .extracting(RunShares.Share::issue, RunShares.Share::minutes)
                .containsExactly(tuple("own#1", 50.0), tuple("own#2", 10.0));
        assertThat(shares.getFirst().from()).as("the first starts the run").isZero();
        assertThat(shares.getLast().from())
                .as("the next goes on where the one before ends")
                .isEqualTo(shares.getFirst().to());
        assertThat(shares.getLast().to()).as("the last ends it").isEqualTo(1);
    }

    @Test
    void parallelIssuesGetNoMoreThanTheRunLasted() {
        // Harm: two sub-agents beside each other double what the run took.
        final List<RunShares.Share> shares =
                RunShares.of(
                        record(
                                60,
                                null,
                                List.of("own#1", "own#2"),
                                call("own#1", 0, 60, null),
                                call("own#2", 0, 60, null)));

        assertThat(shares).as("half each").extracting(RunShares.Share::minutes).containsOnly(30.0);
    }

    @Test
    void aLaterRunIsMeasuredWithoutThePauseBeforeIt() {
        // Harm: the hours a task waited for a rework count as work on its issue.
        final List<RunShares.Share> shares =
                RunShares.of(
                        record(
                                600,
                                new TaskRecord.Runs(2, 100L),
                                List.of("own#1"),
                                call(null, 0, 30, 1),
                                call(null, 580, 590, 2)));

        assertThat(shares.getFirst().minutes())
                .as("from the second run's first call to its end")
                .isCloseTo(20, within(1e-9));
    }

    @Test
    void aLaterRunWithoutACallHasNoMinutesButItsPartOfTheTokens() {
        // Harm: a run nothing is known of is written down with the whole task's time.
        final List<RunShares.Share> shares =
                RunShares.of(
                        record(
                                600,
                                new TaskRecord.Runs(2, 100L),
                                List.of("own#1", "own#2"),
                                call(null, 0, 30, 1)));

        assertThat(shares).extracting(RunShares.Share::minutes).as("not known").containsOnlyNulls();
        assertThat(shares.getFirst().to()).as("shared evenly").isEqualTo(0.5);
    }

    private static org.assertj.core.groups.Tuple tuple(final Object... values) {
        return org.assertj.core.groups.Tuple.tuple(values);
    }

    private static TaskRecord record(
            final int minutes,
            final TaskRecord.@Nullable Runs runs,
            final List<String> issues,
            final Call... calls) {
        return new TaskRecord(
                        "box-1",
                        "box-1",
                        "project",
                        null,
                        issues,
                        START,
                        START.plusSeconds(60L * minutes),
                        TaskRecord.End.DONE,
                        List.of(calls))
                .withRuns(runs);
    }

    private static Call call(
            final @Nullable String issue,
            final int from,
            final int to,
            final @Nullable Integer run) {
        return new Call(issue, START.plusSeconds(60L * from), START.plusSeconds(60L * to), run);
    }
}
