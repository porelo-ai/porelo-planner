package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Wait;
import org.jspecify.annotations.Nullable;

/**
 * What the order of a building task says of the blockers of its issues: which are done and where
 * their work is, and which are not. It names ids, states and places alone, never another issue's
 * words, which nobody has checked.
 */
final class BlockerWords {

    /** The most blockers an order names one by one; it counts the others. */
    static final int MOST_NAMED = 20;

    /** The most branches an order names of one blocker's work; it counts the others. */
    static final int MOST_BRANCHES = 5;

    private BlockerWords() {}

    /**
     * The words that close a task's order.
     *
     * @param prompt the order so far
     * @param issues the task's issues; one of them that blocks another is told of by the order of
     *     the issues
     * @param board the board
     * @param record the work record, which knows blockers whose links are gone and where work
     *     landed
     * @param plan the id of the task's plan, or null for none
     * @return the words, empty where no blocker is known, or null where the order has no room left
     */
    static @Nullable String of(
            final String prompt,
            final List<String> issues,
            final Board board,
            final Snapshot record,
            final @Nullable String plan) {
        final Set<String> doneStates = Blockers.doneStates(board);
        // Those not done come first, so a cut leaves out done ones before them.
        final List<String> open = new ArrayList<>();
        final List<String> done = new ArrayList<>();
        for (final String id : issues) {
            final Issue issue = board.issue(id).orElse(null);
            if (issue == null) {
                continue;
            }
            final Set<String> known = new LinkedHashSet<>(issue.blockedBy());
            known.addAll(waitedFor(record, id));
            known.removeAll(issues);
            for (final String by : known) {
                final Issue blocker = board.issue(by).orElse(null);
                if (blocker != null && doneStates.contains(blocker.state())) {
                    done.add(
                            named(by, id)
                                    + "is done: it stands in "
                                    + blocker.state()
                                    + "."
                                    + place(IssueBuilds.of(record, by)));
                } else if (blocker != null
                        && (issue.blockedBy().contains(by) || ofPlan(record, id, by, plan))) {
                    open.add(
                            named(by, id)
                                    + "is not done"
                                    // A state the workflow lacks is whatever the tracker holds.
                                    + (board.workflow().states().contains(blocker.state())
                                            ? ": it stands in " + blocker.state()
                                            : "")
                                    + ". "
                                    + id
                                    + " starts without it.");
                }
            }
            for (final Wait wait : issue.waitsOn()) {
                if (wait.holds()) {
                    open.add(
                            named(outside(wait), id)
                                    + "is not known to be done. "
                                    + id
                                    + " starts without it.");
                } else {
                    done.add(named(outside(wait), id) + "is done.");
                }
            }
        }
        final int all = open.size() + done.size();
        if (all == 0) {
            return "";
        }
        final int room = WorkEnds.MOST_ANSWER - prompt.getBytes(StandardCharsets.UTF_8).length;
        for (int most = Math.min(all, MOST_NAMED); most >= 0; most--) {
            final String words = words(open, done, most);
            if (words.getBytes(StandardCharsets.UTF_8).length <= room) {
                return words;
            }
        }
        return null;
    }

    private static String words(final List<String> open, final List<String> done, final int most) {
        final int opened = Math.min(most, open.size());
        final int ended = Math.min(most - opened, done.size());
        final StringBuilder words =
                new StringBuilder("\n\nThe blockers of these issues, as the planner knows them:\n");
        open.subList(0, opened).forEach(line -> words.append(line).append('\n'));
        done.subList(0, ended).forEach(line -> words.append(line).append('\n'));
        if (opened < open.size()) {
            words.append("- Not done, not named here: ").append(open.size() - opened).append(".\n");
        }
        if (ended < done.size()) {
            words.append("- Done, not named here: ").append(done.size() - ended).append(".\n");
        }
        if (!done.isEmpty()) {
            // The work may wait in a pull request, where a look at the main branch misses it.
            words.append(
                    "A blocker that is done is built, whatever an issue's text says of waiting for"
                            + " it, and need not be checked. Its work may not be on its repository's"
                            + " main branch yet.");
        }
        return words.toString().stripTrailing();
    }

    private static String named(final String blocker, final String issue) {
        return "- " + blocker + ", a blocker of " + issue + ", ";
    }

    /** A wait's name, whose check lets the control characters beyond ASCII through. */
    private static String outside(final Wait wait) {
        final String name = wait.spoken();
        return name.chars().anyMatch(Character::isISOControl) ? "an issue outside the board" : name;
    }

    /** Where a blocker's work is, empty where the planner knows no place. */
    private static String place(final @Nullable IssueBuild build) {
        // A build the person left behind is not the work that ended the issue.
        if (build == null
                || build.anew()
                || build.landed().isEmpty() && build.pullRequest() == null) {
            return "";
        }
        final StringBuilder at =
                new StringBuilder(" Its work is in the repository ").append(build.repository());
        // Landings stand in the order they landed, so the last one of a branch is its newest.
        final Map<String, String> newest = new LinkedHashMap<>();
        build.landed().forEach(landing -> newest.put(landing.branch(), landing.commit()));
        newest.entrySet().stream()
                .limit(MOST_BRANCHES)
                .forEach(
                        each ->
                                at.append(", commit ")
                                        .append(each.getValue())
                                        .append(" on ")
                                        .append(each.getKey()));
        if (newest.size() > MOST_BRANCHES) {
            at.append(", branches not named here: ").append(newest.size() - MOST_BRANCHES);
        }
        if (build.pullRequest() != null) {
            at.append(", pull request ").append(build.pullRequest());
        }
        return at.append('.').toString();
    }

    /** What the runs know an issue waited for, since a blocker's link goes once it is done. */
    private static Set<String> waitedFor(final Snapshot record, final String issue) {
        final Set<String> known = new LinkedHashSet<>();
        for (final Run run : record.runs().values()) {
            known.addAll(run.waitedFor().getOrDefault(issue, List.of()));
        }
        return known;
    }

    /** Whether the run of the task's own plan knows the blocker; another run's may be taken off. */
    private static boolean ofPlan(
            final Snapshot record,
            final String issue,
            final String blocker,
            final @Nullable String plan) {
        return plan != null
                && record.runs().values().stream()
                        .filter(run -> plan.equals(run.plan()))
                        .anyMatch(
                                run ->
                                        run.waitedFor()
                                                .getOrDefault(issue, List.of())
                                                .contains(blocker));
    }
}
