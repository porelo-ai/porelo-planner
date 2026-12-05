package org.fuin.porelo.planner.store.issues;

import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The planner's priorities and their words in a tracker's issue field Priority: Highest is Urgent
 * there, High, Medium and Low keep their words, and Lowest has no option.
 */
public final class IssuePriority {

    /** The refusal of a priority the issue field cannot hold, in fixed words. */
    static final String NO_OPTION = "a priority on GitHub is Highest, High, Medium or Low";

    private IssuePriority() {}

    /**
     * The planner's word for an option of the field.
     *
     * @param option the option's name, or null for none
     * @return the planner's priority, or null for none or an option the planner does not know
     */
    public static @Nullable String read(final @Nullable String option) {
        return switch (option) {
            case "Urgent" -> "Highest";
            case "High", "Medium", "Low" -> option;
            case null, default -> null;
        };
    }

    /**
     * The field's option for a planner's priority.
     *
     * @param id the item the priority is for, named in a refusal
     * @param priority the planner's priority
     * @return the option's name
     * @throws StoreException.NotSavable for Lowest, none or a word the planner does not know
     */
    public static String option(final String id, final @Nullable String priority) {
        return switch (priority) {
            case "Highest" -> "Urgent";
            case "High", "Medium", "Low" -> priority;
            case null, default -> throw new StoreException.NotSavable(id, NO_OPTION);
        };
    }
}
