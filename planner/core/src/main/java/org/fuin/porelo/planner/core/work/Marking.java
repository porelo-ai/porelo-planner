package org.fuin.porelo.planner.core.work;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The marks a draft's release, or a join of new issues to a running plan, is about to write, noted
 * in the record before any of them is sent, so a stop leaves no mark nobody knows of. It stands
 * until the plan holds the issues or the marks are cleared, and the blockers a release added and no
 * plan needs are off the board.
 *
 * @param groups the ids of the groups that write the marks and the blockers, the attempt's own last
 *     and drawn anew for each; an earlier one stays while its save may still be written
 * @param issues the issues that may carry the mark
 * @param blockers the blockers releases that did not come to be added to each issue's own, by the
 *     issue's id; one that stood before is none of them
 * @param adding the blockers the release under way adds, or null before it adds any
 * @param joins what joins the running plan once its marks stand, or null for nothing; while it
 *     stands its marks are not cleared
 */
public record Marking(
        List<String> groups,
        List<String> issues,
        Map<String, List<String>> blockers,
        @Nullable Adding adding,
        @Nullable Joining joins) {

    /** Keeps the lists and the blockers in their order. */
    public Marking {
        groups = List.copyOf(groups);
        issues = List.copyOf(issues);
        blockers = kept(blockers);
    }

    /**
     * Marks with the blockers earlier releases added, and none under way.
     *
     * @param groups the ids of the groups that write the marks
     * @param issues the issues that may carry the mark
     * @param blockers the blockers added, by the issue's id
     * @param joins what joins the running plan once its marks stand, or null for nothing
     */
    public Marking(
            final List<String> groups,
            final List<String> issues,
            final Map<String, List<String>> blockers,
            final @Nullable Joining joins) {
        this(groups, issues, blockers, null, joins);
    }

    /**
     * Marks written without any blocker.
     *
     * @param groups the ids of the groups that write the marks
     * @param issues the issues that may carry the mark
     * @param joins what joins the running plan once its marks stand, or null for nothing
     */
    public Marking(
            final List<String> groups, final List<String> issues, final @Nullable Joining joins) {
        this(groups, issues, Map.of(), joins);
    }

    /**
     * The marks of a release, which joins nothing and adds no blocker.
     *
     * @param groups the ids of the groups that write the marks
     * @param issues the issues that may carry the mark
     */
    public Marking(final List<String> groups, final List<String> issues) {
        this(groups, issues, null);
    }

    /**
     * This note with other blockers.
     *
     * @param added the blockers added, by the issue's id
     * @return the note
     */
    public Marking withBlockers(final Map<String, List<String>> added) {
        return new Marking(groups, issues, added, adding, joins);
    }

    /**
     * This note with the blockers a release is about to add, their group beside those it names.
     *
     * @param group the id of the group that writes them
     * @param added the blockers, by the issue's id
     * @return the note
     */
    public Marking adding(final String group, final Map<String, List<String>> added) {
        final List<String> all = new ArrayList<>(groups);
        all.add(group);
        return new Marking(all, issues, blockers, new Adding(group, added), joins);
    }

    private static Map<String, List<String>> kept(final Map<String, List<String>> blockers) {
        final Map<String, List<String>> kept = new LinkedHashMap<>();
        blockers.forEach((issue, by) -> kept.put(issue, List.copyOf(by)));
        return Collections.unmodifiableMap(kept);
    }

    /**
     * The blockers a release adds, noted with the group that writes them: what the queue knows of
     * that group tells which of them are the release's, as a person may set the same one.
     *
     * @param group the group's id, one of the note's
     * @param blockers the blockers, by the issue's id
     */
    public record Adding(String group, Map<String, List<String>> blockers) {

        /** Keeps the blockers in their order. */
        public Adding {
            blockers = kept(blockers);
        }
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
