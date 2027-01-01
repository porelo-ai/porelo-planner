package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.BoardStart;

/**
 * Tells the person's assistant from every other task: it stands in Porelo's list now, under a key
 * the planner itself recorded for an assistant of its project. A task chooses neither.
 */
final class BoardAssistantTasks {

    /**
     * The operations of the assistant that name a state, the only ones that let it do more than
     * another task; Porelo's list is asked for no other but {@link #MAKE_ISSUES}.
     */
    static final Set<String> NAME_STATES = Set.of("moveIssues", "applyBoardChange");

    /**
     * The other operations that make an issue: the assistant makes none where no task works, and
     * one in its story's pre-analysis gets its state from that. They let it do nothing another task
     * may not.
     */
    static final Set<String> MAKE_ISSUES = Set.of("createIssue", "createStory");

    private final Function<String, Map<String, BoardStart>> recorded;

    private final AssistantCalls.Listed listed;

    /**
     * Judges the callers.
     *
     * @param recorded the assistants the planner started in a project, by their keys
     * @param listed Porelo's list of standing tasks, asked anew
     */
    BoardAssistantTasks(
            final Function<String, Map<String, BoardStart>> recorded,
            final AssistantCalls.Listed listed) {
        this.recorded = recorded;
        this.listed = listed;
    }

    /**
     * The caller of an operation, told as the person's assistant where it is one.
     *
     * @param caller the task Porelo certified
     * @param operation the operation it calls
     * @return the caller; for an operation that rests on neither answer always as another task
     */
    Caller judge(final TaskPrincipal caller, final AgentOperation operation) {
        final String name = String.valueOf(operation.name());
        final boolean states = NAME_STATES.contains(name);
        if (!states && !MAKE_ISSUES.contains(name)) {
            return new Caller(caller.name());
        }
        try {
            final Map<String, BoardStart> starts = recorded.apply(caller.project());
            if (starts.isEmpty()) {
                return new Caller(caller.name());
            }
            final Optional<BoardStart> start =
                    listed.key(caller.project(), caller.task()).map(starts::get);
            if (start.isEmpty()) {
                return new Caller(caller.name());
            }
            return new Caller(
                    caller.name(),
                    states ? Caller.Assistant.YES : Caller.Assistant.YES_WITHOUT_RIGHTS,
                    start.get().story());
        } catch (final WorkRefusal | TaskRecords.Unanswered unread) {
            // Said only where the call needs the answer, since most moves are any task's.
            return new Caller(caller.name(), Caller.Assistant.UNREAD);
        }
    }
}
