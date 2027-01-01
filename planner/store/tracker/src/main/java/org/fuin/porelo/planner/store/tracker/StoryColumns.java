package org.fuin.porelo.planner.store.tracker;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;

/**
 * The Status a story is written after its issues: the state the board derives for it.
 *
 * @param states derives a story's state from its issues'
 * @param options the options the project's field Status has; a state without one is written for no
 *     story, and the board's faults name it
 */
record StoryColumns(StoryStates states, Set<String> options) {

    /** Writes no story's Status. */
    static final StoryColumns NONE = new StoryColumns(issues -> null, Set.of());

    StoryColumns {
        options = Set.copyOf(options);
    }

    /** The Status of a story whose issues stand in the states given, or null for none. */
    @Nullable String of(final List<String> issues) {
        final String state = states.storyState(issues);
        return state != null && options.contains(state) ? state : null;
    }
}
