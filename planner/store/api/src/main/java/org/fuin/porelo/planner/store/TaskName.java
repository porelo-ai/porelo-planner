package org.fuin.porelo.planner.store;

import java.util.regex.Pattern;

/** The rule a task's name follows, wherever a caller is named. */
public final class TaskName {

    /** A task's name as its certificate's principal gives it: two names after {@code task:}. */
    private static final Pattern TASK =
            Pattern.compile("task:[A-Za-z0-9._-]{1,100}:[A-Za-z0-9._-]{1,100}");

    private TaskName() {}

    /**
     * Checks a task's name, {@code task:<project>:<task>}, before it is written anywhere.
     *
     * @param name the name
     * @return the name
     * @throws IllegalArgumentException for a name that is no task's, which is never shown
     */
    public static String checked(final String name) {
        if (!TASK.matcher(name).matches()) {
            throw new IllegalArgumentException("A caller is a task's name.");
        }
        return name;
    }
}
