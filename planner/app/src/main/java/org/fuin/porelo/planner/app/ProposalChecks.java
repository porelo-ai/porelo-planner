package org.fuin.porelo.planner.app;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/**
 * Judges the proposals one acceptance applies together, over the board as it would then be and the
 * blockers the analysis's draft holds, writing nothing.
 */
final class ProposalChecks {

    /** What the person does about a proposal that cannot be applied. */
    private static final String REJECT = " Reject this proposal, then accept the analysis again.";

    private final Board now;
    private final List<IssueWrites.Change> changes;
    private final Function<RuntimeException, String> words;

    /** Each changed issue's blockers on the board as it would then be. */
    private final Map<String, List<String>> after = new LinkedHashMap<>();

    /** Every wait there would be, by the issue that waits, each with where it stands. */
    private final Map<String, Map<String, String>> waits = new HashMap<>();

    private final List<String> refused = new ArrayList<>();

    private ProposalChecks(
            final Board now,
            final IssueWrites.Whole whole,
            final Function<RuntimeException, String> words) {
        this.now = now;
        this.changes = whole.changes();
        this.words = words;
        for (final IssueWrites.Change change : changes) {
            final Result.Proposal proposal = change.proposal();
            if (proposal.kind() == Result.ProposalKind.BLOCKER_REMOVED) {
                blockers(proposal).remove(proposal.blocker());
            }
        }
        whole.blockers()
                .forEach(
                        (issue, by) -> by.forEach(blocker -> waits(issue, blocker, "in the plan")));
        for (final Issue issue : now.issues()) {
            after.getOrDefault(issue.id(), issue.blockedBy())
                    .forEach(blocker -> waits(issue.id(), blocker, "on the board"));
        }
        for (final IssueWrites.Change change : changes) {
            final Result.Proposal proposal = change.proposal();
            if (proposal.kind() == Result.ProposalKind.BLOCKER_ADDED) {
                final String blocker = Objects.requireNonNull(proposal.blocker());
                final List<String> held = blockers(proposal);
                if (!held.contains(blocker)) {
                    held.add(blocker);
                }
                waits.computeIfAbsent(issue(proposal), any -> new LinkedHashMap<>())
                        .putIfAbsent(blocker, "by the proposal " + change.point());
            }
        }
    }

    /**
     * Why proposals of an acceptance cannot be applied.
     *
     * @param now the board
     * @param whole what the acceptance writes
     * @param words the words of a refusal of the board
     * @return one reason for each proposal that cannot, naming it, its issue and why
     */
    static List<String> refused(
            final Board now,
            final IssueWrites.Whole whole,
            final Function<RuntimeException, String> words) {
        final ProposalChecks checks = new ProposalChecks(now, whole, words);
        checks.judge();
        return checks.refused;
    }

    private void judge() {
        final Map<String, Integer> joined = new HashMap<>();
        final Set<String> circling = new LinkedHashSet<>();
        for (final IssueWrites.Change change : changes) {
            final Result.Proposal proposal = change.proposal();
            switch (proposal.kind()) {
                case NEW_ISSUE -> tried(change, () -> filed(proposal, joined));
                case SIZE ->
                        tried(
                                change,
                                () ->
                                        Edits.fields(
                                                now,
                                                issue(proposal),
                                                fields(Fields.Field.SIZE, proposal)));
                case ESTIMATE ->
                        tried(
                                change,
                                () ->
                                        Edits.fields(
                                                now,
                                                issue(proposal),
                                                fields(Fields.Field.ESTIMATE, proposal)));
                case BLOCKER_ADDED -> {
                    final String circle = circle(proposal);
                    if (circle != null) {
                        circling.add(issue(proposal));
                        refused.add(change.point() + ": " + circle + REJECT);
                    }
                }
                case BLOCKER_REMOVED -> {}
            }
        }
        final Set<String> judged = new LinkedHashSet<>(circling);
        for (final IssueWrites.Change change : changes) {
            final Result.Proposal proposal = change.proposal();
            final List<String> blockers =
                    proposal.issue() == null ? null : after.get(proposal.issue());
            // An issue's blockers are written as one list, so they are judged as one.
            if (blockers != null && blocks(proposal) && judged.add(issue(proposal))) {
                tried(change, () -> Edits.blockedBy(others(proposal), issue(proposal), blockers));
            }
        }
    }

    private void tried(final IssueWrites.Change change, final Runnable check) {
        try {
            check.run();
        } catch (final Moves.Refused | Refusal cannot) {
            final String issue = change.proposal().issue();
            refused.add(
                    change.point()
                            + ": "
                            + (issue == null ? "" : issue + ": ")
                            + words.apply(cannot)
                            + REJECT);
        }
    }

    /** Refuses a new issue the board does not take, counting those the acceptance files before. */
    private void filed(final Result.Proposal proposal, final Map<String, Integer> joined) {
        final String story = Objects.requireNonNull(proposal.story());
        BoardTextChecks.judge(
                BoardTextChecks.newIssue(
                        NewIssues.check(
                                now,
                                proposal.repository(),
                                proposal.title(),
                                proposal.text(),
                                proposal.size(),
                                null)),
                true);
        final org.fuin.porelo.planner.store.Story held =
                now.story(story)
                        .orElseThrow(
                                () ->
                                        NewIssues.refused(
                                                "story",
                                                "The story " + story + " is not on the board."));
        NewIssues.joins(now, story);
        final int more = joined.merge(story, 1, Integer::sum);
        final int most = now.takes().mostChildren().most();
        if (held.issues().size() + more > most) {
            throw NewIssues.refused("story", "The story " + story + " holds at most " + most + ".");
        }
    }

    /** Why the blocker a proposal adds closes a circle, or null where it closes none. */
    private @Nullable String circle(final Result.Proposal proposal) {
        final String issue = issue(proposal);
        final String blocker = Objects.requireNonNull(proposal.blocker());
        final Map<String, String> from = new HashMap<>();
        final Deque<String> open = new ArrayDeque<>(List.of(blocker));
        while (!open.isEmpty() && !from.containsKey(issue)) {
            final String at = open.poll();
            for (final String next : waits.getOrDefault(at, Map.of()).keySet()) {
                if (!next.equals(blocker) && from.putIfAbsent(next, at) == null) {
                    open.add(next);
                }
            }
        }
        if (issue.equals(blocker) || !from.containsKey(issue)) {
            // An issue that would block itself is refused by the board's own words.
            return null;
        }
        final List<String> way = new ArrayList<>();
        for (String to = issue; !to.equals(blocker); to = from.get(to)) {
            final String waiting = Objects.requireNonNull(from.get(to));
            way.addFirst(
                    waiting
                            + " waits on "
                            + to
                            + " "
                            + Objects.requireNonNull(waits.get(waiting)).get(to));
        }
        return issue
                + " waits on "
                + blocker
                + ": "
                + String.join(", ", way)
                + ", so each would wait for the other.";
    }

    /** The board as it would then be, but for the proposal's own issue. */
    private Board others(final Result.Proposal proposal) {
        return new Board(
                now.revision(),
                now.workflow(),
                now.stories(),
                now.issues().stream()
                        .map(
                                issue -> {
                                    final List<String> blockers = after.get(issue.id());
                                    return blockers == null || issue.id().equals(proposal.issue())
                                            ? issue
                                            : issue.withBlockedBy(blockers);
                                })
                        .toList(),
                now.repositories(),
                now.faults(),
                now.tracked(),
                now.unlisted(),
                now.repositoryWarnings(),
                now.takes());
    }

    private static boolean blocks(final Result.Proposal proposal) {
        return proposal.kind() == Result.ProposalKind.BLOCKER_ADDED
                || proposal.kind() == Result.ProposalKind.BLOCKER_REMOVED;
    }

    private static Fields fields(final Fields.Field field, final Result.Proposal proposal) {
        return new Fields(Set.of(field), proposal.size(), proposal.estimate(), null, null);
    }

    private void waits(final String issue, final String blocker, final String where) {
        waits.computeIfAbsent(issue, any -> new LinkedHashMap<>()).put(blocker, where);
    }

    /** The blockers of a proposal's issue as the acceptance leaves them, to change. */
    private List<String> blockers(final Result.Proposal proposal) {
        return after.computeIfAbsent(
                issue(proposal),
                id -> new ArrayList<>(now.issue(id).map(Issue::blockedBy).orElse(List.of())));
    }

    private static String issue(final Result.Proposal proposal) {
        return Objects.requireNonNull(proposal.issue());
    }
}
