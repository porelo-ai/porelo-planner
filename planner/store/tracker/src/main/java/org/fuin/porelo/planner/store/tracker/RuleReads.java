package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Recheck;

/**
 * What the rules of a save read, as one view of issues with the related issues the tracker answers
 * with them, so the rules cost the tracker one read however many items they look at.
 */
final class RuleReads {

    private RuleReads() {}

    /**
     * What the rules' read comes to on the issues the window saw.
     *
     * @param needs what the rules need
     * @param named the issues the rules name
     * @param blockers the blockers reached from those named, and through the blockers the save
     *     plans to set
     * @param storyIssues the issues of the stories named
     * @param parents the parents of the issues named
     */
    record Walk(
            Set<Recheck.Need> needs,
            Set<IssueRef> named,
            Set<IssueRef> blockers,
            Set<IssueRef> storyIssues,
            Set<IssueRef> parents) {}

    /**
     * Works out what rules read, walking blockers along the links the window saw and along those
     * the save plans, so a circle through a planned link is read too. A story's issues are those
     * the board names for it, its body's included; an issue the window did not see is named by its
     * reference.
     *
     * @param rechecks the rules' reads
     * @param seen what the window saw
     * @param planned the blockers the save plans, by the planner's id of the blocked issue
     * @param board the board the store holds, whose stories name their issues
     * @return what is read
     */
    static Walk walk(
            final Collection<Recheck> rechecks,
            final Seen seen,
            final Map<String, List<String>> planned,
            final Board board) {
        final Set<Recheck.Need> needs = EnumSet.noneOf(Recheck.Need.class);
        final Set<IssueRef> named = new LinkedHashSet<>();
        final Set<IssueRef> blockers = new LinkedHashSet<>();
        final Set<IssueRef> storyIssues = new LinkedHashSet<>();
        final Set<IssueRef> parents = new LinkedHashSet<>();
        for (final Recheck recheck : rechecks) {
            if (recheck.needs().equals(Set.of(Recheck.Need.LABELS))) {
                // Its names are repositories, whose labels are read beside the issues.
                continue;
            }
            needs.addAll(recheck.needs());
            final Deque<String> chain = new ArrayDeque<>();
            for (final String id : recheck.from()) {
                final Issue issue = seen.find(id);
                if (issue == null) {
                    // An issue the board does not hold is read by its reference, which is the
                    // planner's id of an issue the window did not see; the tracker answers the
                    // links it has with it.
                    if (!id.isBlank()) {
                        named.add(new IssueRef(id));
                    }
                    continue;
                }
                named.add(issue.ref());
                if (recheck.needs().contains(Recheck.Need.STORY_ISSUES)) {
                    issue.children().stream()
                            .filter(child -> seen.idOf(child) != null)
                            .forEach(storyIssues::add);
                    storyIssuesOf(board, id, seen, storyIssues);
                }
                final IssueRef parent = issue.parent();
                final String parentId = parent == null ? null : seen.idOf(parent);
                if (recheck.needs().contains(Recheck.Need.PARENT)
                        && parent != null
                        && parentId != null) {
                    parents.add(parent);
                    // A parent story's state comes from all its issues, its body's too.
                    storyIssuesOf(board, parentId, seen, storyIssues);
                }
                if (recheck.needs().contains(Recheck.Need.BLOCKERS)) {
                    chain.add(id);
                }
            }
            final Set<String> followed = new LinkedHashSet<>();
            while (!chain.isEmpty()) {
                final String id = chain.poll();
                if (!followed.add(id)) {
                    continue;
                }
                final Issue issue = seen.issue(id);
                for (final IssueRef blocker : issue.blockedBy()) {
                    final String blockerId = seen.idOf(blocker);
                    if (blockerId != null) {
                        blockers.add(blocker);
                        chain.add(blockerId);
                    }
                }
                for (final String blockerId : planned.getOrDefault(id, List.of())) {
                    final Issue blocker = seen.find(blockerId);
                    if (blocker != null) {
                        blockers.add(blocker.ref());
                        chain.add(blockerId);
                    }
                }
            }
        }
        return new Walk(needs, named, blockers, storyIssues, parents);
    }

    /** Adds the issues the board's story names, those only its body names among them. */
    private static void storyIssuesOf(
            final Board board, final String story, final Seen seen, final Set<IssueRef> into) {
        board.story(story)
                .ifPresent(
                        found ->
                                found.issues()
                                        .forEach(
                                                id -> {
                                                    final Issue each = seen.find(id);
                                                    into.add(
                                                            each == null
                                                                    ? new IssueRef(id)
                                                                    : each.ref());
                                                }));
    }

    /**
     * Answers the one view that reads all the rules need.
     *
     * @param rechecks the rules' reads
     * @param seen what the window saw
     * @param planned the blockers the save plans, by the planner's id of the blocked issue
     * @param board the board the store holds, whose stories name their issues
     * @return the view, or empty when the rules need nothing, so nothing is read
     */
    static Optional<View.Issues> view(
            final Collection<Recheck> rechecks,
            final Seen seen,
            final Map<String, List<String>> planned,
            final Board board) {
        final Walk walk = walk(rechecks, seen, planned, board);
        final Set<IssueRef> refs = new LinkedHashSet<>(walk.named());
        refs.addAll(walk.blockers());
        refs.addAll(walk.storyIssues());
        refs.addAll(walk.parents());
        if (walk.needs().isEmpty() || refs.isEmpty()) {
            return Optional.empty();
        }
        final Set<Related> with = EnumSet.noneOf(Related.class);
        if (walk.needs().contains(Recheck.Need.BLOCKERS)) {
            with.add(Related.BLOCKERS);
        }
        if (walk.needs().contains(Recheck.Need.STORY_ISSUES)) {
            with.add(Related.CHILDREN);
        }
        if (walk.needs().contains(Recheck.Need.PARENT)) {
            with.add(Related.PARENT);
        }
        return Optional.of(new View.Issues(List.copyOf(refs), with));
    }
}
