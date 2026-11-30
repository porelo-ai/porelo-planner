package org.fuin.porelo.planner.store;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What became of several commands of one group written together, in their order: each command
 * answered, then at most one failure, which concerns the commands right after those answered.
 *
 * @param written what became of each command answered, in order, from the first; a conflict ends
 *     it, and nothing after a conflict was sent
 * @param failed what the store's call threw for the commands after those answered, or null when
 *     every command was answered or a conflict ended the list
 * @param sent how many commands after those answered the failure concerns: 1 when only the next
 *     command was sent, more when one call carried several, any of which may then stand; 0 without
 *     a failure
 */
public record WrittenTogether(List<Written> written, @Nullable RuntimeException failed, int sent) {

    /** Copies the outcomes; refuses a failure that concerns no command, or a count without one. */
    public WrittenTogether {
        written = List.copyOf(written);
        if (failed == null ? sent != 0 : sent < 1) {
            throw new IllegalArgumentException(
                    "A failure concerns one command or more, and only a failure concerns any.");
        }
    }

    /**
     * Every command written, or the list ended by a conflict.
     *
     * @param written what became of each command, in order
     * @return the outcome
     */
    public static WrittenTogether answered(final List<Written> written) {
        return new WrittenTogether(written, null, 0);
    }
}
