package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.PlanStory;
import org.fuin.porelo.planner.core.plan.Baseline;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.junit.jupiter.api.Test;

/** A plan's answer names each story of its scope and each issue of no story it holds. */
class PlanAnswerTest {

    private static final Instant AT = Instant.parse("2026-12-10T08:00:00Z");

    @Test
    void anIssueOfNoStoryIsAnsweredByItsIssueWithItsOwnEndsAfterTheStories() {
        // Harm: the window never sees an issue of no story's planned end, or reads it as a story.
        final Instant end = AT.plusSeconds(7200);
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        2,
                        AT,
                        // The issue of no story joined first, so the answer's order guards.
                        new Scope(
                                List.of(
                                        new Scope.Entry("BB1", null),
                                        new Scope.Entry("AA1", "ST1"))),
                        Bounds.of(end, 1),
                        Inputs.EMPTY,
                        List.of(),
                        Map.of("ST1", new Baseline(AT, end), "BB1", new Baseline(AT, end)),
                        Map.of(
                                "ST1",
                                new Forecast(end, null, List.of(Forecast.JOINED)),
                                "BB1",
                                new Forecast(AT.plusSeconds(1800), null, List.of(Forecast.JOINED))),
                        List.of(),
                        null);

        final List<PlanStory> stories =
                PlanService.answer(plan, false, PlanService.Facts.NONE).stories();

        assertThat(stories)
                .as("the story first, then the issue of no story, each naming one of the two")
                .extracting(PlanStory::story, PlanStory::issue, PlanStory::endByEstimates)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ST1", null, end.toString()),
                        org.assertj.core.groups.Tuple.tuple(
                                null, "BB1", AT.plusSeconds(1800).toString()));
    }

    @Test
    void everyPlanButADraftIsAnsweredWithItsChat() {
        // Harm: the window offers to open a chat a draft does not have, or none for a plan's own.
        assertThat(conversation(PlanState.DRAFT)).isNull();
        assertThat(conversation(PlanState.RUNNING)).isEqualTo("plan-a1");
        assertThat(conversation(PlanState.ENDED)).isEqualTo("plan-a1");
    }

    private static @org.jspecify.annotations.Nullable String conversation(final PlanState state) {
        final Plan plan =
                new Plan(
                        "a1",
                        state,
                        2,
                        AT,
                        new Scope(List.of(new Scope.Entry("BB1", null))),
                        Bounds.of(AT.plusSeconds(7200), 1),
                        Inputs.EMPTY,
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);
        return PlanService.answer(plan, false, PlanService.Facts.NONE).conversation();
    }
}
