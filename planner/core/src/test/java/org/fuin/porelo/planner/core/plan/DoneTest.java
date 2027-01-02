package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The plan's done work: kept from its log, and the rows it takes in the chart. */
class DoneTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static Instant at(final int minute) {
        return T0.plusSeconds(60L * minute);
    }

    private static Plan plan(final List<Placement> placements) {
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                Scope.of(Map.of("ST1", List.of("AA1", "AA2", "AA3"))),
                new Bounds(at(600), 1, Map.of(), Map.of(), Map.of("alpha", "Core", "beta", "Core")),
                Inputs.EMPTY,
                placements,
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static Placement atWork(
            final String issue, final @Nullable String subLane, final int start) {
        return new Placement(
                "ST1:" + issue,
                "Core",
                subLane,
                "alpha",
                Placement.GROUP,
                1,
                PlanReasons.AT_WORK,
                true,
                at(start),
                at(300));
    }

    private static PlanEvent landed(
            final String offer,
            final String issues,
            final String repository,
            final int start,
            final int end) {
        final Map<String, String> change = new LinkedHashMap<>();
        change.put("story", "ST1");
        change.put(PlanFold.LANDED, issues);
        change.put(PlanFold.REPOSITORY, repository);
        change.put(PlanFold.START, at(start).toString());
        change.put(PlanFold.END, at(end).toString());
        return new PlanEvent(
                2,
                at(end),
                EventKind.WORK_LANDED,
                Maker.PLANNER,
                PlanReasons.WORK_LANDED,
                null,
                offer,
                change);
    }

    private static Plan after(final Plan plan, final PlanEvent... events) {
        Plan next = plan;
        for (final PlanEvent event : events) {
            next = java.util.Objects.requireNonNull(PlanFold.apply(next, event));
        }
        return next;
    }

    @Test
    void workBuiltAtTheSameTimeStandsOnARowOfItsOwnAndLaterWorkOnTheAgents() {
        // Harm: one bar covers another, so an issue that is done cannot be seen.
        final Plan plan =
                after(
                        plan(List.of()),
                        landed("o1", "AA1", "alpha", 0, 30),
                        landed("o2", "AA2", "beta", 10, 40),
                        landed("o3", "AA3", "alpha", 30, 50));

        assertThat(Done.rows(plan))
                .as("the rows, a bar that starts where another ends beside it")
                .extracting(row -> row.done().issue(), Done.Row::lane, Done.Row::subLane)
                .containsExactly(
                        tuple("AA1", "Core", null),
                        tuple("AA2", "Core", "sub-agent 1"),
                        tuple("AA3", "Core", null));
    }

    @Test
    void doneWorkMakesRoomForTheGroupsAtWork() {
        // Harm: a done bar covers the one of the issue at work, or moves it to another row.
        final Plan plan =
                after(
                        plan(List.of(atWork("AA1", null, 20), atWork("AA2", "sub-agent 1", 5))),
                        landed("o3", "AA3", "alpha", 0, 30),
                        landed("o1", "AA1", "alpha", 0, 20));

        assertThat(Done.rows(plan))
                .as("the rows left by the two at work")
                .extracting(row -> row.done().issue(), Done.Row::subLane)
                .containsExactly(tuple("AA1", null), tuple("AA3", "sub-agent 2"));
    }

    @Test
    void aBuildAndItsReworkAreTwoAndATaskOfTwoIssuesIsOneEachOnce() {
        // Harm: a rework hides the build before it, or a landing told twice is drawn twice.
        final PlanEvent both = landed("o1", "AA1,AA2,ZZ9", "alpha", 0, 30);
        final Plan plan = after(plan(List.of()), both, both, landed("o2", "AA1", "alpha", 40, 50));

        assertThat(plan.done())
                .as("each issue of the plan by each task, one of another plan left out")
                .extracting(Done::group, Done::offer, Done::start, Done::end)
                .containsExactly(
                        tuple("ST1:AA1", "o1", at(0), at(30)),
                        tuple("ST1:AA2", "o1", at(0), at(30)),
                        tuple("ST1:AA1", "o2", at(40), at(50)));
        assertThat(Done.rows(plan))
                .as("the two of one task beside each other")
                .extracting(Done.Row::subLane)
                .containsExactly(null, "sub-agent 1", null);
    }

    @Test
    void aStepKeepsTheGroupItWasPlacedAs() {
        // Harm: a done sub-issue stands under a group the chart does not know.
        final Placement step =
                new Placement(
                        "ST1:AA1:AA2",
                        "Core",
                        null,
                        "alpha",
                        Placement.GROUP,
                        1,
                        PlanReasons.AT_WORK,
                        true,
                        at(0),
                        at(30));

        assertThat(after(plan(List.of(step)), landed("o1", "AA2", "alpha", 0, 30)).done())
                .as("the step's group and its own id")
                .extracting(Done::group, Done::issue)
                .containsExactly(tuple("ST1:AA1:AA2", "AA2"));
    }
}
