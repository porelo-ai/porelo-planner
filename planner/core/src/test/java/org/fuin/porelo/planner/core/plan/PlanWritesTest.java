package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** A run that starts its plan writes the start as the scope's owner it is. */
class PlanWritesTest {

    private static final Instant T0 = Instant.parse("2026-01-01T09:00:00Z");

    private final PlanWrites writes =
            new PlanWrites(
                    new PlanSetup(
                            new PlanCodec() {
                                @Override
                                public String line(final PlanEvent event) {
                                    throw new AssertionError("no line is written");
                                }

                                @Override
                                public PlanEvent event(final String line) {
                                    throw new AssertionError("no line is read");
                                }

                                @Override
                                public byte[] file(final PlanFile file) {
                                    throw new AssertionError("no file is written");
                                }

                                @Override
                                public PlanFile file(final byte[] bytes) {
                                    throw new AssertionError("no file is read");
                                }
                            },
                            (plan, work, host, now) ->
                                    new PlanPlacements.Schedule(List.of(), Map.of(), true),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> "plan-1",
                            told -> {},
                            "host-1"));

    @Test
    void aRunOfAnIssueOfNoStoryStartsItsPlanHoldingTheIssueAsOneOfNoStory() {
        // Harm: an issue of no story started alone is held as a story of the same id, so the
        // plan's answer names it as a story and weighs it by no priority.
        final Map<String, List<PlanEvent>> events = start(run("NN1", "NN1"));

        final PlanEvent started = events.get("plan-1").getFirst();
        assertThat(started.kind()).as("the plan's start").isEqualTo(EventKind.PLAN_STARTED);
        assertThat(started.change().get(PlanFold.ALONE)).as("held alone").isEqualTo("true");
        final Plan plan =
                java.util.Objects.requireNonNull(PlanFold.apply(null, started.withRevision(1)));
        assertThat(plan.scope().noStory("NN1")).as("an issue of no story").isTrue();
    }

    @Test
    void aRunOfAStoryStartsItsPlanHoldingItsIssuesInTheStory() {
        // Harm: a story's run is taken for an issue of no story and its issues lose their story.
        final PlanEvent started = start(run("ST1", "AA1")).get("plan-1").getFirst();

        assertThat(started.change())
                .as("no mark of an issue alone")
                .doesNotContainKey(PlanFold.ALONE);
        final Plan plan =
                java.util.Objects.requireNonNull(PlanFold.apply(null, started.withRevision(1)));
        assertThat(plan.scope().storyOf("AA1")).as("its story").isEqualTo("ST1");
    }

    @Test
    void anOrderIntoAReleasedPlanNamesTheIssuesThatWaitInItsRunToo() {
        // Harm: the plan's events leave out the issues that wait, so nobody reads that they were
        // ordered.
        final Plan plan =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                start(run("ST1", "AA2")).get("plan-1").getFirst().withRevision(1)));

        final PlanEvent ordered =
                events(Map.of("plan-1", plan), run("ST2", "BB2", "BB3", "BB1"))
                        .get("plan-1")
                        .getFirst();

        assertThat(ordered.kind()).isEqualTo(EventKind.RUN_ORDERED);
        assertThat(ordered.change()).containsEntry("issues", "BB1,BB2,BB3");
    }

    private Map<String, List<PlanEvent>> start(final Run run) {
        return events(Map.of(), run);
    }

    private Map<String, List<PlanEvent>> events(final Map<String, Plan> plans, final Run run) {
        return writes.events(
                plans,
                new Snapshot(1, Map.of(), Map.of(), Map.of()),
                new Snapshot(2, Map.of(run.story(), run)),
                Maker.PERSON,
                id -> T0,
                false);
    }

    /** A run of a story or of an issue of no story, of the plan {@code plan-1}. */
    private static Run run(final String story, final String issue, final String... heldBack) {
        return new Run(
                "run-" + story,
                "plan-1",
                story,
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                T0.toString(),
                List.of(),
                Map.of(issue, NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of(heldBack));
    }
}
