package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.issues.api.IssuesProtocol;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.jspecify.annotations.Nullable;

/**
 * Reads issues of a board by their references, with their board values, in calls of at most as many
 * references as the issues service takes, never paging the whole board for a few of them.
 */
final class BoardIssueReads {

    /** The most references one call names. */
    static final int MOST = IssuesProtocol.MAX_BOARD_ISSUES;

    private BoardIssueReads() {}

    /**
     * Reads every reference named once, asking again for the rest of a call the tracker answered
     * shorter than asked.
     *
     * @param references the issues, each read once in the order first named
     * @param ask one call of the issues service for up to {@link #MOST} distinct references
     * @param refused the failure of a read whose answer does not move it on or names another issue,
     *     given what went wrong
     * @return each reference with the issue answered, null where the tracker has no such issue
     */
    static Map<String, @Nullable TrackerIssue> read(
            final Collection<String> references,
            final Function<List<String>, List<@Nullable TrackerIssue>> ask,
            final Function<String, RuntimeException> refused) {
        final List<String> rest = new ArrayList<>(new LinkedHashSet<>(references));
        final Map<String, @Nullable TrackerIssue> read = new LinkedHashMap<>();
        while (!rest.isEmpty()) {
            final List<String> asked = List.copyOf(rest.subList(0, Math.min(MOST, rest.size())));
            final List<@Nullable TrackerIssue> answer = ask.apply(asked);
            // An empty answer would ask the same again without end; a longer one is not ours.
            if (answer.isEmpty() || answer.size() > asked.size()) {
                throw refused.apply(
                        "the tracker answered "
                                + answer.size()
                                + " issues of the board for "
                                + asked.size()
                                + " asked");
            }
            for (int at = 0; at < answer.size(); at++) {
                final String reference = asked.get(at);
                final @Nullable TrackerIssue issue = answer.get(at);
                if (issue != null && !reference.equals(issue.reference())) {
                    throw refused.apply(
                            "the tracker answered another issue for one of the board asked");
                }
                read.put(reference, issue);
            }
            rest.subList(0, answer.size()).clear();
        }
        return read;
    }

    /**
     * Whether an issue the tracker answered stands on the board: one it has no such issue for or
     * that is not on the board carries no archived flag, as the issues service answers it.
     *
     * @param issue the issue answered, or null for none
     * @return true when it stands on the board, archived or not
     */
    static boolean onBoard(final @Nullable TrackerIssue issue) {
        return issue != null && issue.archived() != null;
    }
}
