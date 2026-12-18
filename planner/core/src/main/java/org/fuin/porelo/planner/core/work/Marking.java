package org.fuin.porelo.planner.core.work;

import java.util.List;

/**
 * The marks a draft's release is about to write, noted in the record before any of them is sent, so
 * a stop between the marks and the release leaves no mark nobody knows of. It stands until the plan
 * runs or the marks are cleared.
 *
 * @param groups the ids of the groups that write the marks, the attempt's own last and drawn anew
 *     for each; an earlier one stays while its save may still be written
 * @param issues the issues that may carry the mark
 */
public record Marking(List<String> groups, List<String> issues) {

    /** Keeps the lists as they are. */
    public Marking {
        groups = List.copyOf(groups);
        issues = List.copyOf(issues);
    }
}
