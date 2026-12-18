package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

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
}
