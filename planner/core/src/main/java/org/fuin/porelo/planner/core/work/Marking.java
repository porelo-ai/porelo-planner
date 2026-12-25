package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The marks a draft's release, or a join of new issues to a running plan, is about to write, noted
 * in the record before any of them is sent, so a stop leaves no mark nobody knows of. It stands
 * until the plan holds the issues or the marks are cleared.
 *
 * @param groups the ids of the groups that write the marks, the attempt's own last and drawn anew
 *     for each; an earlier one stays while its save may still be written
 * @param issues the issues that may carry the mark
 * @param joins what joins the running plan once its marks stand, or null for nothing; while it
 *     stands its marks are not cleared
 */
public record Marking(List<String> groups, List<String> issues, @Nullable Joining joins) {

    /** Keeps the lists as they are. */
    public Marking {
        groups = List.copyOf(groups);
        issues = List.copyOf(issues);
    }

    /**
     * The marks of a release, which joins nothing.
     *
     * @param groups the ids of the groups that write the marks
     * @param issues the issues that may carry the mark
     */
    public Marking(final List<String> groups, final List<String> issues) {
        this(groups, issues, null);
    }

    /**
     * New issues of a story on their way into the running plan that works it.
     *
     * @param story the story
     * @param issues the issues, all among those that may carry the mark
     */
    public record Joining(String story, List<String> issues) {

        /** Keeps the list as it is. */
        public Joining {
            issues = List.copyOf(issues);
        }
    }
}
