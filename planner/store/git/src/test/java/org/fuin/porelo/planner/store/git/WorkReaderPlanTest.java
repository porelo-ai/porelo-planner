package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.store.Work;
import org.junit.jupiter.api.Test;

/** The work rules' bounds of a new plan, and the faults a wrong one loads with. */
class WorkReaderPlanTest {

    private static final String RULES =
            """
            roles:
              author: {end: push, workspace: own, rights: [push, reply]}
            work:
              Implementing:
                from: [Backlog]
                done: Review
                per: repository
                modes: [UNATTENDED]
                order: "Build {issues} of {story}."
                models: {claude-code: claude-opus-5-5}
                role: author
            """;

    @Test
    void rulesWithoutAPlanNameNoBoundsSoTheBuiltInOnesHold() {
        // Harm: a project that never set a plan's bounds gets none, or a fault it cannot mend.
        final Work work = WorkReader.read(RULES);

        assertThat(work.plan()).as("the plan's bounds").isNull();
        assertThat(work.faults()).as("the faults").isEmpty();
    }

    @Test
    void thePlansHoursAndTokensAreRead() {
        // Harm: the person's own bounds are dropped and the plan runs on the defaults.
        final Work work = WorkReader.read(RULES + "plan: {hours: 8, tokens: 1000}\n");

        assertThat(work.plan()).as("the plan's bounds").isEqualTo(new Work.PlanBounds(8, 1000));
        assertThat(work.faults()).as("the faults").isEmpty();
    }

    @Test
    void aPlanNamingOneBoundTakesTheBuiltInOneForTheOther() {
        // Harm: a plan with hours alone gets no usage bound at all.
        assertThat(WorkReader.read(RULES + "plan: {hours: 3}\n").plan())
                .as("hours alone")
                .isEqualTo(new Work.PlanBounds(3, 600_000_000L));
        assertThat(WorkReader.read(RULES + "plan: {tokens: 5}\n").plan())
                .as("tokens alone")
                .isEqualTo(new Work.PlanBounds(12, 5));
    }

    @Test
    void aWrongBoundIsALoadFaultAndTheRulesStillLoad() {
        // Harm: a wrong bound passes unseen, or hides every rule of the file.
        for (final String wrong :
                java.util.List.of(
                        "plan: {hours: 0}",
                        "plan: {hours: 169}",
                        "plan: {hours: 1.5}",
                        "plan: {tokens: 0}",
                        "plan: {tokens: many}",
                        "plan: {days: 2}",
                        "plan: 12")) {
            final Work work = WorkReader.read(RULES + wrong + "\n");

            assertThat(work.plan()).as("the bounds of %s", wrong).isNull();
            assertThat(work.faults())
                    .as("the faults of %s", wrong)
                    .singleElement()
                    .asString()
                    .startsWith("stories/work.yml: plan");
            assertThat(work.rules()).as("the rules beside %s", wrong).containsKey("Implementing");
        }
    }
}
