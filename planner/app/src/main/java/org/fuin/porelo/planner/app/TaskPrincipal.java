package org.fuin.porelo.planner.app;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * A Porelo task that called the planner with its certified key, named as its certificate's
 * principal; a call of the person's own window has no caller of this kind.
 *
 * @param project The Porelo project the task belongs to, which is the planner's project too.
 * @param task The task's name within it.
 */
record TaskPrincipal(String project, String task) {

    /** The opening of every task's principal. */
    private static final String PREFIX = "task:";

    private static final Pattern PRINCIPAL = Pattern.compile("task:([^:]+):([^:]+)");

    /**
     * Checks both names, so a caller's name can stand in a log line, a comment or a refusal as it
     * is.
     *
     * @param project The project's name.
     * @param task The task's name.
     * @throws IllegalArgumentException when either is not of its form
     */
    TaskPrincipal {
        Ids.name(project);
        Ids.task(task);
    }

    /**
     * Reads a task's principal.
     *
     * @param principal The principal, {@code task:<project>:<task>}.
     * @return The caller, or {@code null} when the text is no such principal.
     */
    static @Nullable TaskPrincipal of(final String principal) {
        final Matcher parts = PRINCIPAL.matcher(principal);
        if (!parts.matches() || !Ids.isTask(parts.group(2)) || !isName(parts.group(1))) {
            return null;
        }
        return new TaskPrincipal(parts.group(1), parts.group(2));
    }

    /**
     * The caller's principal, as Porelo certifies it.
     *
     * @return {@code task:<project>:<task>}.
     */
    String name() {
        return PREFIX + project + ":" + task;
    }

    private static boolean isName(final String text) {
        try {
            Ids.name(text);
            return true;
        } catch (final IllegalArgumentException notAName) {
            return false;
        }
    }
}
