package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A list of every plan names the tokens each plan's tasks used and the share of its time. */
class PlanListTest {

    private static final Instant T0 = Instant.parse("2026-12-17T08:00:00Z");

    @Test
    void aPlansTokensAreTheSumOfItsTasksRecordsAndNoOtherTasks() {
        // Harm: the list shows a plan's usage short, or with another plan's tasks in it.
        final List<TaskRecord> records =
                List.of(
                        record("t-1", "offer-a", 1_000L),
                        record("t-2", "offer-b", 2_500L),
                        record("t-3", "offer-of-another-plan", 900_000L),
                        record("t-4", null, 700_000L));

        assertThat(PlanList.sum(PlanList.named(Set.of("offer-a", "offer-b"), records)))
                .as("the two tasks of the plan's offers, summed")
                .isEqualTo(3_500L);
    }

    @Test
    void aRecordWithoutTokensMakesThePlansTokensUnknownNeverZero() {
        // Harm: a plan of a task whose tokens are not known is shown as having used less.
        final List<TaskRecord> records =
                List.of(record("t-1", "offer-a", 1_000L), record("t-2", "offer-b", null));

        assertThat(PlanList.sum(PlanList.named(Set.of("offer-a", "offer-b"), records)))
                .as("unknown, not the sum of the one counted")
                .isNull();
        assertThat(PlanList.sum(PlanList.named(Set.of("offer-a"), records)))
                .as("the uncounted task of another offer leaves the sum known")
                .isEqualTo(1_000L);
    }

    @Test
    void aPlanOfNoRunTheRecordHoldsHasNoTokenFigure() {
        // Harm: a plan whose runs are gone from the work record is shown as having used none.
        assertThat(
                        PlanList.tokensUsed(
                                plan(PlanState.RUNNING),
                                Map.of(),
                                Set.of(),
                                List.of(record("t-1", "o", 5L))))
                .as("no run of the plan held")
                .isNull();
    }

    @Test
    void theTimeUsedRunsFromTheStartToNowOrToTheEndAndADraftHasNone() {
        // Harm: the list's time bar reads past its end, or shows a draft's time as running.
        final Plan running = plan(PlanState.RUNNING);

        assertThat(PlanList.timeUsed(running, null, T0.plus(Duration.ofHours(3))))
                .as("three of twelve hours")
                .isEqualTo(0.25);
        assertThat(PlanList.timeUsed(running, null, T0.plus(Duration.ofHours(20))))
                .as("past its end")
                .isEqualTo(1.0);
        assertThat(
                        PlanList.timeUsed(
                                plan(PlanState.ENDED),
                                T0.plus(Duration.ofHours(6)),
                                T0.plus(Duration.ofHours(20))))
                .as("an ended plan, up to when it ended")
                .isEqualTo(0.5);
        assertThat(PlanList.timeUsed(plan(PlanState.DRAFT), null, T0)).as("a draft").isNull();
    }

    @Test
    void anEndedPlanEndedAtItsEndEventElseAtItsEnd() {
        // Harm: the list shows an ended plan as ended when its time ran out, though the person
        // ended it before.
        final Plan ended = plan(PlanState.ENDED);
        final Instant at = T0.plus(Duration.ofHours(2));

        assertThat(
                        PlanList.ended(
                                ended,
                                List.of(
                                        new PlanEvent(
                                                3,
                                                at,
                                                EventKind.PLAN_ENDED,
                                                Maker.PERSON,
                                                PlanReasons.ENDED_BY_PERSON,
                                                null,
                                                "plan-1",
                                                Map.of()))))
                .as("its end event")
                .isEqualTo(at);
        assertThat(PlanList.ended(ended, List.of()))
                .as("its end, which passed")
                .isEqualTo(T0.plus(Duration.ofHours(12)));
        assertThat(PlanList.ended(plan(PlanState.RUNNING), List.of())).as("running").isNull();
    }

    private static Plan plan(final PlanState state) {
        return new Plan(
                "plan-1",
                state,
                1,
                T0,
                new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                Bounds.of(T0.plus(Duration.ofHours(12)), 600_000_000L),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static TaskRecord record(
            final String task, final @Nullable String offer, final @Nullable Long tokens) {
        return new TaskRecord(
                        task,
                        task,
                        "project",
                        null,
                        List.of("AA1"),
                        T0,
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        offer)
                .withTokens(tokens == null ? null : new TaskTokens(tokens, 1, 0));
    }
}
