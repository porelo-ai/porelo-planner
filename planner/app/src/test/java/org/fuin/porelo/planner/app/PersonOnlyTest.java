package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A task never puts an item into a closed state or one behind the first reading, wherever the item
 * stands; the person's assistant alone may, but for the state that completes the work.
 */
class PersonOnlyTest {

    private static final Caller TASK = new Caller("task:alpha:coord");

    private static final Caller WINDOW = new Caller(null);

    private static final Set<String> READINGS = Set.of("Reading");

    private static final Caller ASSISTANT = new Caller("task:alpha:talk", Caller.Assistant.YES);

    /** Porelo's list cannot be read, so nobody can say who calls. */
    private static final Caller UNREAD = new Caller("task:alpha:coord", Caller.Assistant.UNREAD);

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
                                    "Done",
                                    "Rejected"),
                            List.of(),
                            List.of("Done", "Rejected")),
                    List.of(),
                    List.of(
                            issue("AA1", "Reading"),
                            issue("AA2", "Implementing"),
                            issue("AA3", "Plan reading")),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));

    private static Issue issue(final String id, final String state) {
        return new Issue(id, "alpha", id, state, null, List.of(), null, null, "");
    }

    private static @Nullable Refusal task(
            final Caller caller, final String item, final String to, final String... through) {
        return PersonOnly.of(caller, BOARD, READINGS, item, to, List.of(through));
    }

    @Test
    void aStateBehindTheReadingIsRefusedWhereverTheItemStands() {
        // Harm: an agent passes its own work's reading, or another's, so unread code reaches
        // review.
        final Refusal refused = task(TASK, "AA1", "Review");

        assertThat(refused).as("out of the reading").isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("PersonOnly");
        assertThat(refused.status().value()).as("its status").isEqualTo(403);
        assertThat(refused.getMessage())
                .as("its words")
                .isEqualTo(
                        "Only the reading's answer or the person puts an item into Review, which"
                                + " lies behind Reading, never a task.");
        assertThat(refused.parameters())
                .as("the item and the state")
                .containsEntry("item", "AA1")
                .containsEntry("to", "Review");
        assertThat(task(TASK, "AA2", "Review")).as("straight from Implementing").isNotNull();
        assertThat(task(TASK, "AA2", "Reworking")).as("into the rework").isNotNull();
        assertThat(task(TASK, "", "Review")).as("a new issue made there").isNotNull();
        assertThat(task(TASK, "ST1", "Review")).as("a story, which no issue is").isNotNull();
        assertThat(task(TASK, "AA1", "Implementing", "Review"))
                .as("a move that only passes such a state")
                .satisfies(passed -> assertThat(passed.parameters()).containsEntry("to", "Review"));
    }

    @Test
    void theFirstReadingBoundsTheStatesOfRulesWithSeveral() {
        // Harm: with a plan reading and a code reading, a task passes the first of them.
        final Set<String> two = Set.of("Reading", "Plan reading");

        assertThat(PersonOnly.of(TASK, BOARD, two, "AA3", "Implementing", List.of()))
                .as("behind the plan reading")
                .isNotNull();
        assertThat(PersonOnly.of(TASK, BOARD, two, "AA3", "Plan reading", List.of()))
                .as("the first reading itself")
                .isNull();
    }

    @Test
    void aTaskStillMovesUpToTheReadingAndBack() {
        // Harm: a task cannot hand its work to the reading, or take it back to be built again.
        assertThat(task(TASK, "AA2", "Reading")).as("into the reading").isNull();
        assertThat(task(TASK, "AA1", "Implementing")).as("back to be built").isNull();
        assertThat(task(TASK, "", "Backlog")).as("a new issue before it").isNull();
        assertThat(PersonOnly.of(TASK, BOARD, Set.of(), "AA1", "Review", List.of()))
                .as("rules that name no reading")
                .isNull();
    }

    @Test
    void theAssistantRejectsAndMovesBehindTheReadingButNeverFinishes() {
        // Harm: the person's assistant cannot do what the person asked, or ends work as done.
        assertThat(task(ASSISTANT, "AA1", "Review")).as("behind the reading").isNull();
        assertThat(task(ASSISTANT, "AA1", "Rejected")).as("rejected").isNull();
        assertThat(task(ASSISTANT, "AA1", "Done")).as("completed").isNotNull();
        assertThat(task(ASSISTANT, "AA1", "Rejected", "Done")).as("passing it").isNotNull();
        assertThat(task(ASSISTANT, "", "Rejected")).as("a new issue made closed").isNotNull();
        assertThat(task(TASK, "AA1", "Rejected")).as("another task's rejection").isNotNull();
    }

    @Test
    void whoCallsMattersOnlyWhereItDecides() {
        // Harm: every move of every task fails while Porelo's list is silent.
        assertThat(task(UNREAD, "AA2", "Reading")).as("allowed to any task").isNull();
        assertThat(task(UNREAD, "AA1", "Done")).as("allowed to no task").isNotNull();
        assertThatThrownBy(() -> task(UNREAD, "AA1", "Review"))
                .as("only the assistant may")
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("TasksUnreadable"));
    }

    @Test
    void theWindowIsNeverRefused() {
        // Harm: the person cannot move an issue on by hand past a reading.
        assertThat(PersonOnly.of(WINDOW, BOARD, READINGS, "AA1", "Review", List.of()))
                .as("the window's move")
                .isNull();
        assertThat(PersonOnly.of(WINDOW, BOARD, null, "AA1", "Done", List.of()))
                .as("the window's move while nothing is known")
                .isNull();
    }

    @Test
    void whileTheReadingsAreNotKnownEveryStateIsRefusedTheAssistantsToo() {
        // Harm: a task passes a reading in the moment before the planner read the project's rules.
        for (final Caller who : List.of(TASK, ASSISTANT)) {
            for (final String item : List.of("AA2", "")) {
                assertThat(PersonOnly.of(who, BOARD, null, item, "Backlog", List.of()))
                        .as("readings not read, item '%s'", item)
                        .isNotNull();
                assertThat(
                                PersonOnly.of(
                                        who, BOARD, Set.of("Proofing"), item, "Backlog", List.of()))
                        .as("a reading the workflow does not order, item '%s'", item)
                        .isNotNull();
            }
        }
    }
}
