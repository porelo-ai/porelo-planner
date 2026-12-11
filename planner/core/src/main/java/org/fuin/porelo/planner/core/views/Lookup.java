package org.fuin.porelo.planner.core.views;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.jspecify.annotations.Nullable;

/** What the views derive from the board and the work, each computed once and only when asked. */
final class Lookup {

    /** An open story's issues that stand before its state. */
    record Behind(Story story, List<String> ids, Warning warning) {}

    final Board board;
    final Snapshot snapshot;
    final QueryVisibility visibility;

    private @Nullable Map<String, Issue> byId;
    private @Nullable Map<String, Story> storyOf;
    private @Nullable Map<String, Double> minutesLeft;
    private @Nullable Set<String> done;
    private @Nullable List<Behind> behind;
    private @Nullable Set<String> atWork;

    Lookup(final Board board, final Snapshot snapshot, final QueryVisibility visibility) {
        this.board = board;
        this.snapshot = snapshot;
        this.visibility = visibility;
    }

    /** The issues by id; the first of an id the board holds twice. */
    Map<String, Issue> issues() {
        if (byId == null) {
            final Map<String, Issue> map = new HashMap<>();
            for (final Issue issue : board.issues()) {
                map.putIfAbsent(issue.id(), issue);
            }
            byId = map;
        }
        return byId;
    }

    /** The story that names an issue or its nearest ancestor; the first in board order. */
    @Nullable Story storyOf(final String issue) {
        if (storyOf == null) {
            final Map<String, List<String>> children = new HashMap<>();
            for (final Issue each : board.issues()) {
                if (each.parent() != null) {
                    children.computeIfAbsent(each.parent(), key -> new ArrayList<>())
                            .add(each.id());
                }
            }
            final Map<String, Story> map = new HashMap<>();
            final ArrayDeque<String> pending = new ArrayDeque<>();
            // Every story's own issues first, in board order, then the sub-issues level by level,
            // so an issue a later story names itself is not taken by an earlier story's ancestor.
            for (final Story story : board.stories()) {
                for (final String id : story.issues()) {
                    if (map.putIfAbsent(id, story) == null) {
                        pending.add(id);
                    }
                }
            }
            while (!pending.isEmpty()) {
                final String parent = pending.remove();
                final Story story = map.get(parent);
                for (final String id : children.getOrDefault(parent, List.of())) {
                    if (map.putIfAbsent(id, story) == null) {
                        pending.add(id);
                    }
                }
            }
            storyOf = map;
        }
        return storyOf.get(issue);
    }

    /** The minutes left of each issue that has any. */
    Map<String, Double> minutesLeft() {
        if (minutesLeft == null) {
            minutesLeft = OpenWork.minutesLeft(board);
        }
        return minutesLeft;
    }

    /** The first open blocker of an issue by the code's rule, or null. */
    @Nullable String openBlocker(final Issue issue) {
        final List<String> blockers = openBlockers(issue);
        return blockers.isEmpty() ? null : blockers.getFirst();
    }

    /** The issue's open blockers by the code's rule. */
    List<String> openBlockers(final Issue issue) {
        if (done == null) {
            done = WorkProposal.doneStates(board);
        }
        return WorkProposal.openBlockers(issue, issues()::get, done);
    }

    /** Whether a blocker the board holds is done by the code's rule. */
    boolean blockerDone(final Issue blocker) {
        if (done == null) {
            done = WorkProposal.doneStates(board);
        }
        return done.contains(blocker.state());
    }

    /** Each open story's issues that stand before its state. */
    List<Behind> behind() {
        if (behind == null) {
            final List<Behind> found = new ArrayList<>();
            final var rule =
                    StoryState.of(board.workflow(), List.of(), StoryState.working(board.work()));
            if (rule.isPresent()) {
                for (final Story story : board.stories()) {
                    if (board.workflow().closed().contains(story.state())) {
                        continue;
                    }
                    final List<String> ids = new ArrayList<>();
                    final List<String> states = new ArrayList<>();
                    for (final String id : story.issues()) {
                        final Issue issue = issues().get(id);
                        if (issue != null) {
                            ids.add(id);
                            states.add(issue.state());
                        }
                    }
                    rule.get()
                            .behind(story.state(), ids, states)
                            .ifPresent(
                                    warning ->
                                            found.add(
                                                    new Behind(
                                                            story,
                                                            rule.get()
                                                                    .behindIds(
                                                                            story.state(),
                                                                            ids,
                                                                            states),
                                                            warning)));
                }
            }
            behind = found;
        }
        return behind;
    }

    /** The issues some visible run's offer works now. */
    Set<String> atWork() {
        if (atWork == null) {
            final Set<String> set = new HashSet<>();
            for (final Run run : snapshot.runs().values()) {
                if (!visibility.sees(run)) {
                    continue;
                }
                for (final Offer offer : run.offers()) {
                    if (WorkRun.atWork(run, offer, null)) {
                        set.addAll(offer.binding().issues());
                    }
                }
            }
            atWork = set;
        }
        return atWork;
    }
}
