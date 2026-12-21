package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** A task never moves an issue out of a reading state to a later one, nor while none is known. */
class PersonOnlyTest {

    private static final Caller TASK = new Caller("task:alpha:coord");

    private static final Caller WINDOW = new Caller(null);

    /** The carried rules' reading state, beside a plan reading of a custom rules file. */
    private static final Set<String> READINGS = Set.of("Reading", "Plan reading");

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(
                            List.of(
                                    "Backlog",
                                    "Plan reading",
                                    "Implementing",
                                    "Reading",
                                    "Review",
                                    "Reworking",
                                    "Done"),
                            List.of(),
                            List.of("Done")),
                    List.of(),
                    List.of(
                            issue("AA1", "Reading"),
                            issue("AA2", "Implementing"),
                            issue("AA3", "Plan reading")),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));

    private static Issue issue(final String id, final String state) {
        return new Issue(id, "alpha", id, state, null, List.of(), null, null, "");
    }

    @Test
    void aTasksMoveOutOfAReadingStateToALaterOneIsRefused() {
        // Harm: an agent passes its own work's reading, or another's, so unread code reaches
        // review.
        final Refusal refused = PersonOnly.of(TASK, BOARD, READINGS, "AA1", "Review", List.of());

        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("PersonOnly");
        assertThat(refused.status().value()).as("its status").isEqualTo(403);
        assertThat(refused.getMessage())
                .as("its words")
                .isEqualTo(
                        "Only the reading's answer or the person moves AA1 out of Reading, never a"
                                + " task.");
        assertThat(refused.parameters())
                .as("the issue and the state")
                .containsEntry("item", "AA1")
                .containsEntry("from", "Reading");
        assertThat(PersonOnly.of(TASK, BOARD, READINGS, "AA3", "Implementing", List.of()))
                .as("a plan reading of a custom rules file")
                .isNotNull();
        assertThat(PersonOnly.of(TASK, BOARD, READINGS, "AA1", "Reading", List.of("Review")))
                .as("a move that passes a later state")
                .isNotNull();
    }

    @Test
    void aTasksMoveOutOfAReadingStateTheWorkflowDoesNotOrderIsRefused() {
        // Harm: a reading state missing from the workflow's order lets every move out of it pass.
        // The tracker keeps such an issue on the board, warned that its state is outside the
        // workflow.
        final Board board =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        List.of(),
                        List.of(
                                issue("AA4", "Proofing")
                                        .withWarnings(List.of(Warning.stateOutsideWorkflow()))),
                        BOARD.repositories());

        assertThat(PersonOnly.of(TASK, board, Set.of("Proofing"), "AA4", "Implementing", List.of()))
                .as("no move out of it is known to be earlier")
                .isNotNull();
    }

    @Test
    void aTasksMoveBackFromAReadingStateGoesOn() {
        // Harm: a task cannot hand its read work back to be built again.
        assertThat(PersonOnly.of(TASK, BOARD, READINGS, "AA1", "Implementing", List.of()))
                .as("back to an earlier state")
                .isNull();
        assertThat(PersonOnly.of(TASK, BOARD, READINGS, "AA2", "Review", List.of()))
                .as("Implementing to Review, no reading left")
                .isNull();
        assertThat(PersonOnly.of(TASK, BOARD, Set.of(), "AA1", "Review", List.of()))
                .as("rules that name no reading")
                .isNull();
        assertThat(PersonOnly.of(TASK, BOARD, null, "", "Review", List.of()))
                .as("a new issue leaves no state")
                .isNull();
    }

    @Test
    void theWindowsMoveOutOfAReadingStateGoesOn() {
        // Harm: the person cannot move an issue on by hand past a reading.
        assertThat(PersonOnly.of(WINDOW, BOARD, READINGS, "AA1", "Review", List.of()))
                .as("the window's move")
                .isNull();
        assertThat(PersonOnly.of(WINDOW, BOARD, null, "AA1", "Review", List.of()))
                .as("the window's move while nothing is known")
                .isNull();
    }

    @Test
    void aTasksMoveWhileTheReadingStatesAreNotKnownIsRefused() {
        // Harm: a task passes a reading in the moment before the planner read the project's rules.
        final Refusal refused = PersonOnly.of(TASK, BOARD, null, "AA2", "Review", List.of());

        assertThat(refused).as("refused, failing closed").isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("PersonOnly");
        assertThat(refused.getMessage())
                .as("its words")
                .isEqualTo(
                        "Only the person moves AA2 while the project's work rules are not read,"
                                + " never a task.");
    }
}
