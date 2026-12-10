package org.fuin.porelo.planner.core.views;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Query;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The views of the plan answer what the plan holds, to whom the views over running work allow. */
class PlanViewsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static final List<PlanEvent> EVENTS =
            List.of(
                    new PlanEvent(
                            1,
                            T0,
                            EventKind.PLAN_STARTED,
                            Maker.PERSON,
                            PlanReasons.STARTED_WORK,
                            null,
                            "plan-1",
                            Map.of(
                                    "end", "2026-01-01T12:00:00Z",
                                    "tokens", "600",
                                    "story", "own#100",
                                    "issues", "own#2",
                                    "run", Fakes.RUN_ME)),
                    new PlanEvent(
                            2,
                            T0,
                            EventKind.PLACED,
                            Maker.PLANNER,
                            PlanReasons.STORY_ORDER,
                            null,
                            Fakes.RUN_ME + "/11111111",
                            Map.of("lane", "author", "kind", "GROUP", "order", "1")),
                    new PlanEvent(
                            3,
                            T0,
                            EventKind.TASK_ENDED,
                            Maker.task("author", "11111111"),
                            PlanReasons.TASK_ENDED,
                            "Implementing",
                            "11111111",
                            Map.of()),
                    new PlanEvent(
                            4,
                            T0,
                            EventKind.TASK_ENDED,
                            Maker.task("author", "22222222"),
                            PlanReasons.TASK_ENDED,
                            null,
                            "22222222",
                            Map.of()));

    private static Plan plan() {
        Plan plan = null;
        for (final PlanEvent event : EVENTS) {
            plan = PlanFold.apply(plan, event);
        }
        return plan;
    }

    private static PlanReads reads(final @Nullable Plan plan, final List<PlanEvent> events) {
        return new PlanReads() {
            @Override
            public Plan plan() {
                return plan;
            }

            @Override
            public List<PlanEvent> events() {
                return events;
            }
        };
    }

    private static Catalog catalog(final Caller caller, final PlanReads reads) {
        return ModelViews.of(
                Fakes.board(),
                Fakes.snapshot(),
                caller,
                run -> run.id().equals(Fakes.RUN_ME) ? "me" : "you",
                task -> 0,
                List::of,
                reads);
    }

    private static List<List<Object>> rows(final Caller caller, final String text) {
        return List.copyOf(Query.answer(text, catalog(caller, reads(plan(), EVENTS))).rows());
    }

    @Test
    void aMemberReadsThePlanAndItsPlacementsAsThePlanHoldsThem() {
        // Harm: an agent's question answers other figures than the plan it reads.
        final Plan plan = plan();
        final Caller me = new Caller("me", true);

        assertThat(rows(me, "SELECT id, state, revision, end, tokens FROM plan"))
                .as("the plan's head")
                .containsExactly(
                        List.of(
                                "plan-1",
                                "RUNNING",
                                plan.revision(),
                                plan.bounds().end(),
                                plan.bounds().tokens()));
        assertThat(
                        rows(
                                me,
                                "SELECT groupId, lane, kind, position, reasonCode, reasonText"
                                        + " FROM placements"))
                .as("the placements")
                .containsExactly(
                        List.of(
                                Fakes.RUN_ME + "/11111111",
                                "author",
                                "GROUP",
                                1L,
                                "STORY_ORDER",
                                PlanReasons.STORY_ORDER.text()));
    }

    @Test
    void aMemberReadsEveryEventButATasksOfferOnlyOnTheRunsItOwns() {
        // Harm: a caller learns the offer of a task on a run another person owns, which the
        // offers view keeps to its owner.
        final List<List<Object>> rows =
                rows(
                        new Caller("me", true),
                        "SELECT revision, makerKind, makerRole, makerTask, rule FROM planEvents"
                                + " ORDER BY revision");

        assertThat(rows).as("every event").hasSize(4);
        assertThat(rows.get(2))
                .as("a task on my run")
                .containsExactly(3L, "TASK", "author", "11111111", "Implementing");
        assertThat(rows.get(3))
                .as("a task on your run")
                .containsExactly(4L, "TASK", "author", null, null);
    }

    @Test
    void aCallerWhoSeesNoRunSeesNoneOfThePlan() {
        // Harm: someone outside the project reads the plan's work.
        final Caller stranger = new Caller("stranger", false);

        for (final String text :
                List.of(
                        "SELECT id FROM plan",
                        "SELECT kind FROM placements",
                        "SELECT kind FROM planEvents")) {
            assertThat(rows(stranger, text)).as("the rows of %s", text).isEmpty();
        }
    }

    @Test
    void aProjectWithoutAPlanAnswersNoRowsAndAnUnreadablePlanRefusesTheView() {
        // Harm: an unreadable plan reads as a project that has none.
        assertThat(
                        Query.answer(
                                        "SELECT id FROM plan",
                                        catalog(new Caller("me", true), PlanReads.NONE))
                                .rows())
                .as("no plan")
                .isEmpty();
        final PlanReads broken =
                new PlanReads() {
                    @Override
                    public Plan plan() {
                        throw new PlanStore.Unavailable("The plan's file is damaged");
                    }

                    @Override
                    public List<PlanEvent> events() {
                        throw new PlanStore.Unavailable("The plan's log is damaged");
                    }
                };
        for (final String text :
                List.of(
                        "SELECT id FROM plan",
                        "SELECT lane FROM placements",
                        "SELECT kind FROM planEvents")) {
            final QueryRefusal refused =
                    catchThrowableOfType(
                            QueryRefusal.class,
                            () -> Query.answer(text, catalog(new Caller("me", true), broken)));
            assertThat(refused).as("the refusal of %s", text).isNotNull();
            assertThat(refused.name()).as("its name").isEqualTo("ViewUnavailable");
        }
    }
}
