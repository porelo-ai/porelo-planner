package org.fuin.porelo.planner.core.plan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.Blockers;
import org.fuin.porelo.planner.core.SearchIndex;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.plan.DraftCheck.Check;
import org.fuin.porelo.planner.core.plan.DraftCheck.Kind;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * Judges every issue of a board as a draft that holds it alone would be, by the draft's own rules,
 * so the person picks what a draft can release.
 */
public final class Candidates {

    /**
     * One issue as a draft could take it.
     *
     * @param issue the issue's id
     * @param estimate its estimate in minutes, or null for none
     * @param built whether it stands in review or later, or is closed
     * @param ready whether a draft could release it together with the blockers its reasons name
     * @param reasons what stands against it, in the order of {@link Kind}
     */
    public record Candidate(
            String issue,
            @Nullable Double estimate,
            boolean built,
            boolean ready,
            List<Check> reasons) {

        /** Keeps the reasons as they are. */
        public Candidate {
            reasons = List.copyOf(reasons);
        }
    }

    private Candidates() {}

    /**
     * The issues of a board, each judged with the first story of the board that holds it or its
     * parent, or with none. An id two issues share stands once, as no draft can name one of them.
     *
     * @param board the board read now
     * @param host this planner's host id
     * @param held the running plan that holds each story, or issue of no story, by its id
     * @param parts what to look for: only the issues are answered in which every part is found, as
     *     a part of a word and without regard to case, in the story's number and title and the
     *     issue's number, title and text together; empty for every issue
     * @return the issues, in the board's order
     */
    public static List<Candidate> of(
            final Board board,
            final String host,
            final Map<String, String> held,
            final Collection<String> parts) {
        final BoardIndex index = BoardIndex.of(board);
        final IssueChecks rules = new IssueChecks(board, host, null, held);
        final Map<String, List<Check>> reasons = new LinkedHashMap<>();
        for (final Issue issue : board.issues()) {
            if (!reasons.containsKey(issue.id())) {
                reasons.put(
                        issue.id(), rules.of(issue.id(), story(index, issue), issue.id()::equals));
            }
        }
        final Set<String> refused = refused(board, reasons);
        final Set<String> found = parts.isEmpty() ? reasons.keySet() : found(board, index, parts);
        final Set<String> built = Blockers.builtStates(board);
        final List<Candidate> candidates = new ArrayList<>();
        reasons.forEach(
                (id, open) -> {
                    if (found.contains(id)) {
                        final @Nullable Issue issue = board.issue(id).orElse(null);
                        candidates.add(
                                new Candidate(
                                        id,
                                        issue == null ? null : issue.estimate(),
                                        issue != null && built.contains(issue.state()),
                                        !refused.contains(id),
                                        open));
                    }
                });
        return List.copyOf(candidates);
    }

    /** The first story of the board that a draft can take the issue with, or null for none. */
    private static @Nullable String story(final BoardIndex index, final Issue issue) {
        final @Nullable String parent = issue.parent();
        return Stream.concat(
                        index.stories(issue.id()).stream(),
                        parent == null ? Stream.empty() : index.stories(parent).stream())
                // An id two stories share names neither, so no draft takes an issue with it.
                .filter(story -> index.storiesById(story.id()).size() == 1)
                .min(index.storyOrder())
                .map(Story::id)
                .orElse(null);
    }

    /**
     * The issues no draft can release, whatever is picked beside them: those something other than a
     * blocker outside stands against, and all that wait for one of them, however far off. A blocker
     * that is part of an issue comes into a draft with that issue too, so it is out of reach only
     * where both are. Walked from the blocker to what waits, so blockers that wait on each other
     * end it.
     */
    private static Set<String> refused(final Board board, final Map<String, List<Check>> reasons) {
        final Set<String> refused = new HashSet<>();
        final Deque<String> pending = new ArrayDeque<>();
        // What waits for a blocker, by the blocker and by the issue it is a part of.
        final Map<String, List<Wait>> waiting = new HashMap<>();
        reasons.forEach(
                (id, open) -> {
                    for (final Check check : open) {
                        final @Nullable String names = check.names();
                        if (check.kind() != Kind.DEPENDENCY_OUTSIDE || names == null) {
                            pending.add(id);
                            continue;
                        }
                        final @Nullable String whole =
                                board.issue(names).map(Issue::parent).orElse(null);
                        final Wait wait = new Wait(id, names, whole);
                        for (final String by :
                                whole == null ? List.of(names) : List.of(names, whole)) {
                            waiting.computeIfAbsent(by, key -> new ArrayList<>()).add(wait);
                            if (!reasons.containsKey(by)) {
                                pending.add(by);
                            }
                        }
                    }
                });
        while (!pending.isEmpty()) {
            final String id = pending.remove();
            if (refused.add(id)) {
                for (final Wait wait : waiting.getOrDefault(id, List.of())) {
                    if (refused.contains(wait.blocker())
                            && (wait.whole() == null || refused.contains(wait.whole()))) {
                        pending.add(wait.issue());
                    }
                }
            }
        }
        return refused;
    }

    /** An issue that waits for a blocker outside, with the issue the blocker is a part of. */
    private record Wait(String issue, String blocker, @Nullable String whole) {}

    /**
     * The issues in which every part is found, each beside the first story the board shows it in.
     */
    private static Set<String> found(
            final Board board, final BoardIndex index, final Collection<String> parts) {
        final Map<String, Story> shown = new HashMap<>();
        for (final Story story : board.stories()) {
            story.issues().forEach(id -> shown.putIfAbsent(id, story));
            StoryRules.below(index, story).forEach(id -> shown.putIfAbsent(id, story));
        }
        final List<String> folded = parts.stream().map(SearchIndex::fold).toList();
        final Set<String> found = new HashSet<>();
        for (final Issue issue : board.issues()) {
            final List<String> texts = new ArrayList<>();
            final @Nullable Story story = shown.get(issue.id());
            if (story != null) {
                texts.add(SearchIndex.fold(story.id()));
                texts.add(SearchIndex.fold(story.title()));
            }
            texts.add(SearchIndex.fold(issue.id()));
            texts.add(SearchIndex.fold(issue.title()));
            texts.add(SearchIndex.fold(issue.text()));
            if (folded.stream()
                    .allMatch(part -> texts.stream().anyMatch(text -> text.contains(part)))) {
                found.add(issue.id());
            }
        }
        return found;
    }
}
