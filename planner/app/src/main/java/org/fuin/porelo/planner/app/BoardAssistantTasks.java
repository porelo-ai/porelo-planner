package org.fuin.porelo.planner.app;

import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;

/**
 * Tells the person's assistant from every other task: it stands in Porelo's list now, under a key
 * the planner itself recorded for an assistant of its project. A task chooses neither.
 */
final class BoardAssistantTasks {

    /**
     * The operations of the assistant that name a state, the only ones that let it do more than
     * another task; Porelo's list is asked for no other.
     */
    static final Set<String> NAME_STATES = Set.of("moveIssues", "applyBoardChange");

    private final Function<String, Set<String>> recorded;

    private final AssistantCalls.Listed listed;

    /**
     * Judges the callers.
     *
     * @param recorded the keys the planner started a project's assistants under
     * @param listed Porelo's list of standing tasks, asked anew
     */
    BoardAssistantTasks(
            final Function<String, Set<String>> recorded, final AssistantCalls.Listed listed) {
        this.recorded = recorded;
        this.listed = listed;
    }

    /**
     * Whether the caller of an operation is the person's assistant.
     *
     * @param caller the task Porelo certified
     * @param operation the operation it calls
     * @return the answer, for an operation that names no state always that it is not
     */
    Caller.Assistant judge(final TaskPrincipal caller, final AgentOperation operation) {
        if (!NAME_STATES.contains(String.valueOf(operation.name()))) {
            return Caller.Assistant.NO;
        }
        try {
            final Set<String> keys = recorded.apply(caller.project());
            return !keys.isEmpty()
                            && listed.key(caller.project(), caller.task())
                                    .filter(keys::contains)
                                    .isPresent()
                    ? Caller.Assistant.YES
                    : Caller.Assistant.NO;
        } catch (final WorkRefusal | TaskRecords.Unanswered unread) {
            // Said only where the call needs the answer, since most moves are any task's.
            return Caller.Assistant.UNREAD;
        }
    }
}
