package org.fuin.porelo.planner.core;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Under which runtime a task runs or ran and which protections it lacks, in the words of Porelo's
 * own record of it. The planner judges none of them: what Porelo did not say stays unsaid, and is
 * never read as protected.
 *
 * @param weaker whether it has less protection than Porelo's own, or null where Porelo did not say
 * @param runtime the runtime, or null where it is not known
 * @param lacks the protections it is without, empty where it lacks none, or null where that is not
 *     known
 */
public record TaskProtection(
        @Nullable Boolean weaker, @Nullable String runtime, @Nullable List<String> lacks) {

    /** A task of which nothing is known. */
    public static final TaskProtection UNKNOWN = new TaskProtection(null, null, null);

    /** Keeps the protections in Porelo's order. */
    public TaskProtection {
        lacks = lacks == null ? null : List.copyOf(lacks);
    }
}
