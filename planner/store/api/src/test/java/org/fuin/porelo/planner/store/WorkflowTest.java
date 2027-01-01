package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The one rule an open story with no issue left is read by. */
class WorkflowTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Idea", "Backlog", "Review", "Rework", "Finished"),
                            List.of(),
                            List.of("Finished"),
                            List.of("Review"))
                    .marked(List.of(), "Review");

    private static String read(
            final String given, final boolean whole, final List<Warning> warnings) {
        return WORKFLOW.ownState(given, whole, warnings);
    }

    // Harm: two stores read one story in two states, or one warns where the other does not.
    @Test
    void aWholeListKeepsAStateBeforeBuildingAndNothingElse() {
        final List<Warning> told = new ArrayList<>();

        assertThat(read("Backlog", true, told)).as("before building").isEqualTo("Backlog");
        assertThat(read("Idea", true, told)).as("the first state").isEqualTo("Idea");
        assertThat(read(null, true, told)).as("none given").isEqualTo("Idea");
        assertThat(told).as("nothing to tell").isEmpty();
    }

    @Test
    void aWholeListWithAStateAfterOrOutsideTheWorkflowFallsBackToTheFirstStateTold() {
        for (final String given : new String[] {"", "Review", "Rework", "Finished", "Parked"}) {
            final List<Warning> told = new ArrayList<>();

            assertThat(read(given, true, told)).as(given).isEqualTo("Idea");
            assertThat(told).as(given + " told").containsExactly(Warning.noState());
        }
    }

    @Test
    void aStoryPastItsPreAnalysisWithNoIssueLeftKeepsItsStateAndIsTold() {
        // Harm: a story set to Accepted on the tracker looks ready on the board, while it has no
        // issue anybody could ever work on.
        final Workflow plain =
                new Workflow(
                                List.of("New", "Talking", "Accepted", "Backlog", "Build", "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Build"))
                        .marked(List.of("Talking", "Build"), null);
        final Workflow marked = plain.withPreAnalysis("Talking");
        for (final String given : List.of("Accepted", "Backlog")) {
            final List<Warning> told = new ArrayList<>();
            final List<Warning> without = new ArrayList<>();

            assertThat(marked.ownState(given, true, told)).as("the state stated").isEqualTo(given);
            assertThat(told)
                    .as(given + " told, holding neither work nor change, no correction offered")
                    .extracting(
                            Warning::kind,
                            Warning::holdsWork,
                            Warning::holdsChange,
                            Warning::correction)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple(
                                    "PreAnalysisMissing", false, false, null));
            assertThat(told.getFirst().text())
                    .as("what is missing, and what the person can do")
                    .contains("no issue left to build", "move it back to the first state");

            assertThat(plain.ownState(given, true, without)).isEqualTo(given);
            assertThat(without).as("a workflow without a pre-analysis").isEmpty();
        }
        for (final String given : List.of("New", "Talking")) {
            final List<Warning> told = new ArrayList<>();

            assertThat(marked.ownState(given, true, told)).isEqualTo(given);
            assertThat(told).as(given + " is not past it").isEmpty();
        }
    }

    @Test
    void theRuleKeepsTheStateItReportsKept() {
        assertThat(WORKFLOW.keepsOwnState("Backlog", true)).isTrue();
        assertThat(WORKFLOW.keepsOwnState("Idea", false)).isFalse();
        assertThat(WORKFLOW.keepsOwnState("Review", true)).isFalse();
        assertThat(WORKFLOW.keepsOwnState(null, true)).isFalse();
        assertThat(WORKFLOW.keepsOwnState("", true)).isFalse();
    }

    @Test
    void aListInDoubtIsAlwaysTheFirstStateAndTold() {
        for (final String given : new String[] {null, "", "Idea", "Backlog", "Parked"}) {
            final List<Warning> told = new ArrayList<>();

            assertThat(read(given, false, told)).as("given " + given).isEqualTo("Idea");
            assertThat(told).as("given " + given + " told").containsExactly(Warning.noState());
        }
    }

    // Harm: the writer and the merge of a moved command tell a reopen apart, and so leave an issue
    // closed on the tracker that a move was to reopen, or reopen one a close was to leave.
    @Test
    void aMoveIntoAnOpenStateReopensOutOfAClosedOrUnknownStateAndIntoTheStateShown() {
        assertThat(WORKFLOW.reopens("Finished", "Backlog")).as("out of a closed state").isTrue();
        assertThat(WORKFLOW.reopens("Parked", "Backlog")).as("out of an unknown state").isTrue();
        assertThat(WORKFLOW.reopens("Backlog", "Backlog")).as("into the state shown").isTrue();
        assertThat(WORKFLOW.reopens("Backlog", "Review"))
                .as("from one open state to another")
                .isFalse();
    }

    @Test
    void aBoxLabelLongerThanItsLimitIsRefused() {
        // Harm: a label too long for its box, built by any store, clips on the board.
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                new Workflow(
                                        List.of("New", "Done"),
                                        List.of(),
                                        List.of("Done"),
                                        List.of(),
                                        java.util.Map.of("Done", "x".repeat(41))))
                .as("refused at 41 characters")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(
                        new Workflow(
                                        List.of("New", "Done"),
                                        List.of(),
                                        List.of("Done"),
                                        List.of(),
                                        java.util.Map.of("Done", "x".repeat(40)))
                                .boxes())
                .as("taken at 40")
                .containsKey("Done");
    }

    @Test
    void aMarkOnAnUnknownOrClosedStateOrTwoMarksOnOneAreRefused() {
        // Harm: a store builds a board whose closed work is worked on, or with no review anyone
        // reaches.
        final Workflow plain =
                new Workflow(
                                List.of("New", "Building", "Review", "Done"),
                                List.of(),
                                List.of("Done"))
                        .marked(List.of("Building"), "Review");
        for (final org.assertj.core.api.ThrowableAssert.ThrowingCallable wrong :
                List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        () -> plain.marked(List.of("Parked"), null),
                        () -> plain.marked(List.of("Done"), null),
                        () -> plain.marked(List.of(), "Parked"),
                        () -> plain.marked(List.of(), "Done"),
                        () -> plain.marked(List.of("Review"), "Review"))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(wrong)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(plain.marked(List.of("Review", "Building"), null).working())
                .as("in the workflow's order")
                .containsExactly("Building", "Review");
    }

    // Harm: marking a workflow's states drops what the project expects of each size, a seed read in
    // another order makes every planner read its board anew, and a wrong one is taken as it is.
    @Test
    void aSeedIsKeptThroughMarksInTheSizesOrderAndAWrongOneIsRefused() {
        final Workflow plain =
                new Workflow(List.of("Open", "Review", "Done"), List.of(), List.of("Done"));
        final java.util.Map<String, Double> given = new java.util.LinkedHashMap<>();
        given.put("M", 70.0);
        given.put("XS", 10.0);

        final Workflow seeded = plain.withSeed(given).marked(List.of("Open"), "Review");

        assertThat(plain.seed()).as("a workflow given none").isEmpty();
        assertThat(seeded.seed())
                .as("the seed after the marks")
                .containsExactly(java.util.Map.entry("XS", 10.0), java.util.Map.entry("M", 70.0));
        for (final java.util.Map<String, Double> wrong :
                List.of(
                        java.util.Map.of("XXL", 10.0),
                        java.util.Map.of("S", 0.0),
                        java.util.Map.of("S", Double.NaN))) {
            assertThatThrownBy(() -> plain.withSeed(wrong))
                    .as("the seed %s", wrong)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void thePreAnalysisIsKeptThroughMarksAndSeedsAndAMisplacedOneIsRefused() {
        // Harm: marking a workflow drops the state a story without issues is accepted into, or a
        // story is moved into one that nothing follows.
        final Workflow marked =
                new Workflow(
                                List.of("New", "Talking", "Accepted", "Building", "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Building"))
                        .marked(List.of("Talking", "Building"), null)
                        .withPreAnalysis("Talking");

        assertThat(marked.withSeed(java.util.Map.of("S", 30.0)).preAnalysis())
                .as("through a seed")
                .isEqualTo("Talking");
        assertThat(marked.marked(List.of("Talking"), "Accepted").preAnalysis())
                .as("through marks")
                .isEqualTo("Talking");
        for (final String wrong : List.of("Parked", "New", "Building", "Done")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> marked.withPreAnalysis(wrong))
                    .as(wrong)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
