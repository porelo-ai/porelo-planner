package org.fuin.porelo.planner.store;

import java.util.regex.Pattern;

/** The shapes an id or a name must have before the planner lets it reach a path or a command. */
public final class Ids {

    /** The most characters of an id. */
    public static final int MOST = 128;

    /**
     * The one bound of every id, whatever tracker gives it: none of the characters the planner
     * joins ids with ({@code :}, {@code @}, {@code ,}), none that leaves a directory and none that
     * reads as an option.
     */
    private static final Pattern ID =
            Pattern.compile("(?!.*\\.\\.)[A-Za-z0-9][A-Za-z0-9._#-]{0," + (MOST - 1) + "}");

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,99}");

    private static final Pattern TASK = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");

    private Ids() {}

    /**
     * Refuses a story id out of the bound of every id.
     *
     * @param id the id to check
     * @return the id
     */
    public static String story(final String id) {
        return checked(id, "story id");
    }

    /**
     * Refuses an issue id out of the bound of every id.
     *
     * @param id the id to check
     * @return the id
     */
    public static String issue(final String id) {
        return checked(id, "issue id");
    }

    /**
     * Whether a text can be an id: its store alone knows more of its form.
     *
     * @param id the text to look at
     * @return whether it can
     */
    public static boolean isIssue(final String id) {
        return ID.matcher(id).matches();
    }

    /**
     * Refuses a project's or repository's name that could leave a directory or read as an option.
     *
     * @param name the name to check
     * @return the name
     */
    public static String name(final String name) {
        // A refused name is never shown: it may be a clone URL with a password in it.
        if (!NAME.matcher(name).matches() || name.contains("..")) {
            throw new IllegalArgumentException(
                    "Not a name ("
                            + NAME.pattern()
                            + ", without '..'), "
                            + name.length()
                            + " characters");
        }
        return name;
    }

    /**
     * Whether a text has the shape of a Porelo task's name or label: no space, no line break and
     * nothing Markdown reads, so it can stand in a file or a refusal as it is.
     *
     * @param task the text to check
     * @return whether it is one
     */
    public static boolean isTask(final String task) {
        return TASK.matcher(task).matches();
    }

    /**
     * Refuses a text that is not a Porelo task's name.
     *
     * @param task the text to check
     * @return the name
     */
    public static String task(final String task) {
        // A refused name is never shown: it may carry a bidi control or a line separator.
        if (!isTask(task)) {
            throw new IllegalArgumentException(
                    "Not a task name (" + TASK.pattern() + "), " + task.length() + " characters");
        }
        return task;
    }

    // A refused id is never shown: what a caller put in its place may be a token or a URL.
    private static String checked(final String value, final String what) {
        if (!isIssue(value)) {
            throw new IllegalArgumentException(
                    "Not a " + what + " (" + ID.pattern() + "), " + value.length() + " characters");
        }
        return value;
    }

    static String quoted(final String value) {
        final String shown = value.length() > 40 ? value.substring(0, 40) + "..." : value;
        return "'" + shown.replaceAll("\\p{Cntrl}", "?") + "'";
    }
}
