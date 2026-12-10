package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * A save refusal kept without exception text, paths or credentials.
 *
 * @param name the refusal's name
 * @param subject what it is about: a repository, an id, or a forge's origin
 * @param pushed the repositories already pushed
 * @param right the right a forge named as missing, null for every other refusal
 * @param group the id of the refused save's command group, kept for a task's event refused before
 *     writing so the owner account can save it again; null otherwise
 */
public record SaveFailure(
        String name,
        String subject,
        List<String> pushed,
        @Nullable String right,
        @Nullable String group) {
    /** Keeps evidence of repositories already pushed. */
    public SaveFailure {
        pushed = List.copyOf(pushed);
    }

    /**
     * A refusal that names no save's group.
     *
     * @param name the refusal's name
     * @param subject what it is about
     * @param pushed the repositories already pushed
     * @param right the right a forge named as missing, or null
     */
    public SaveFailure(
            final String name,
            final String subject,
            final List<String> pushed,
            final @Nullable String right) {
        this(name, subject, pushed, right, null);
    }

    /**
     * The same refusal, naming the save's group.
     *
     * @param id the group's id
     * @return the refusal
     */
    public SaveFailure naming(final String id) {
        return new SaveFailure(name, subject, pushed, right, id);
    }

    /**
     * A refusal that names no right.
     *
     * @param name the refusal's name
     * @param subject what it is about
     * @param pushed the repositories already pushed
     */
    public SaveFailure(final String name, final String subject, final List<String> pushed) {
        this(name, subject, pushed, null, null);
    }

    /**
     * Keeps a store's refusal as it can be told again; any other failure, a fault of the planner's
     * own among them, as NotOffered.
     *
     * @param refused what the save threw
     * @return the refusal kept
     */
    public static SaveFailure of(final RuntimeException refused) {
        return new SaveFailure(
                refused instanceof StoreException
                        ? refused.getClass().getSimpleName()
                        : "NotOffered",
                refused instanceof StoreException failure ? failure.subject() : "",
                refused instanceof StoreException.PartlySaved partly ? partly.pushed() : List.of(),
                refused instanceof StoreException.NoForgeAccess access ? access.right() : null);
    }
}
