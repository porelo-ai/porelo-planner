package org.fuin.porelo.planner.app;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.RuleBreach;
import org.fuin.porelo.planner.core.MinutesLeft;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemList;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One events stream's board answers, each frame's laid from the answer before and the stories and
 * issues the frame changed, so serving a change costs the change and not the board.
 *
 * <p>The items a frame changed are found where the two boards' lists of stories and of issues stop
 * holding the same items, from their fronts and from their ends: a store lays a change into lists
 * that keep every other item as it was, so the items between are the change, and a store that reads
 * its board anew still holds equal items there. Only those items are mapped again, with what
 * depends on them: the stories that hold a changed issue or a parent above it, the issues whose
 * story changed and everything under them.
 *
 * <p>The answer is mapped whole for the first board, and whenever what lies beside the items
 * changed or a change cannot be laid exactly: another workflow, work, tracker, repositories or
 * reasons; an id on two items; a finished issue the minutes' medians are read from; a story that
 * comes to know all its issues or no longer does, which changes every issue's rule; and a fault
 * while laying, which is told once at debug. A laid answer equals the whole answer of its board.
 *
 * <p>Not thread-safe: one stream maps its frames in turn.
 */
final class FrameAnswers {

    private static final Logger LOG = LoggerFactory.getLogger(FrameAnswers.class);

    private @Nullable Laid laid;

    /** The frames after the first mapped whole, not laid on the answer before. */
    private int wholeAgain;

    /** Whether a fault while laying a frame was told. */
    private boolean toldFault;

    /**
     * A board's answer, with what its rows changed against the rows of the answer before when they
     * were laid on them; both are null for an answer mapped whole, and one is null where the answer
     * carries the rows before themselves.
     *
     * @param board the answer
     * @param stories what its stories changed against the answer before's
     * @param noStory what its issues in no story changed against the answer before's
     * @param working the board's working issues, as {@link WorkingIssues} finds them
     */
    record Answer(
            org.fuin.porelo.contracts.planner.Board board,
            @Nullable LaidRows<org.fuin.porelo.contracts.planner.Story> stories,
            @Nullable LaidRows<org.fuin.porelo.contracts.planner.Issue> noStory,
            Set<String> working) {

        /**
         * An answer with nothing told of its rows, which are compared with those sent.
         *
         * @param board the answer
         */
        Answer(final org.fuin.porelo.contracts.planner.Board board) {
            this(board, null, null, Set.of());
        }
    }

    /**
     * Maps a board's answer, laid on the answer before when it can be.
     *
     * @param preAnalyses what became of the start of each story's pre-analysis, by story
     */
    Answer board(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final BoardAnswers.Freshness freshness,
            final List<org.fuin.porelo.contracts.planner.PendingSave> pendingSaves,
            final Map<String, PreAnalysisStart> preAnalyses) {
        final Inputs inputs = new Inputs(reasons, tracker, freshness, pendingSaves, preAnalyses);
        final @Nullable Laid before = laid;
        @Nullable Laid next = null;
        if (before != null) {
            try {
                next = before.on(board, inputs);
            } catch (final RuntimeException fault) {
                // A change that fails to lay is mapped whole as any other that cannot be laid.
                if (!toldFault) {
                    toldFault = true;
                    LOG.debug("A frame's change failed to lay and was mapped whole", fault);
                }
            }
            if (next == null) {
                wholeAgain++;
            }
        }
        final Laid mapped = next == null ? whole(board, inputs) : next;
        laid = mapped;
        return new Answer(
                mapped.answer(), mapped.storiesLaid(), mapped.noStoryLaid(), mapped.working());
    }

    /**
     * How many frames after the first were mapped whole rather than laid on the answer before.
     *
     * @return the count
     */
    int wholeAgain() {
        return wholeAgain;
    }

    /** A change found not to lie as the answer before holds it, which is mapped whole instead. */
    private static final class NotLaid extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private NotLaid() {
            super(null, null, false, false);
        }
    }

    private static Laid whole(final Board board, final Inputs inputs) {
        // Held by the board's lists, so the store's next board, laid from them, lays its index too.
        BoardIndex.of(board);
        final MinutesLeft estimates = new MinutesLeft(board);
        final org.fuin.porelo.contracts.planner.Board answer =
                BoardAnswers.boardOf(
                        board,
                        inputs.reasons(),
                        inputs.tracker(),
                        inputs.freshness(),
                        inputs.pendingSaves(),
                        estimates.all(board),
                        inputs.preAnalyses());
        int notWhole = 0;
        for (final Story story : board.stories()) {
            if (!story.issuesWhole()) {
                notWhole++;
            }
        }
        final List<org.fuin.porelo.contracts.planner.UnlistedIssue> unlisted = answer.unlisted();
        final List<RuleBreach> rules = answer.rules();
        final Set<String> working = new HashSet<>();
        return new Laid(
                board,
                answer,
                inputs,
                ItemList.of(answer.stories()),
                ItemList.of(answer.noStory()),
                null,
                null,
                unlisted == null ? List.of() : unlisted,
                rules == null ? List.of() : rules,
                estimates,
                notWhole,
                !anyTwice(board, working),
                Set.copyOf(working));
    }

    /**
     * Whether an id names two issues or two stories of the board; the one walk it takes gathers the
     * board's working issues too.
     */
    private static boolean anyTwice(final Board board, final Set<String> working) {
        final Set<String> stories = new HashSet<>();
        final Set<String> issues = new HashSet<>();
        boolean twice = false;
        for (final Story story : board.stories()) {
            twice |= !stories.add(story.id());
        }
        for (final Issue issue : board.issues()) {
            twice |= !issues.add(issue.id());
            if (WorkingIssues.working(board, issue)) {
                working.add(issue.id());
            }
        }
        return twice;
    }

    /** What an answer is mapped with beside its board. */
    private record Inputs(
            boolean reasons,
            org.fuin.porelo.planner.store.Tracker tracker,
            BoardAnswers.Freshness freshness,
            List<org.fuin.porelo.contracts.planner.PendingSave> pendingSaves,
            Map<String, PreAnalysisStart> preAnalyses) {}

    /** Where two lists stop holding the same items: the same before, the same after. */
    private record Window(int from, int toBefore, int toNow) {

        static <T> Window of(final List<T> before, final List<T> now) {
            int from = 0;
            final Iterator<T> was = before.iterator();
            final Iterator<T> is = now.iterator();
            while (was.hasNext() && is.hasNext() && same(was.next(), is.next())) {
                from++;
            }
            int last = 0;
            while (last < before.size() - from
                    && last < now.size() - from
                    && same(before.get(before.size() - 1 - last), now.get(now.size() - 1 - last))) {
                last++;
            }
            return new Window(from, before.size() - last, now.size() - last);
        }

        boolean empty() {
            return from == toBefore && from == toNow;
        }

        private static boolean same(final Object was, final Object is) {
            return was == is || was.equals(is);
        }
    }

    /** The items of a window by id, or null when it holds an id twice. */
    private static <T> @Nullable Map<String, T> byId(
            final List<T> items, final int from, final int to, final Function<T, String> id) {
        final Map<String, T> found = new LinkedHashMap<>();
        for (int at = from; at < to; at++) {
            final T item = items.get(at);
            if (found.put(id.apply(item), item) != null) {
                return null;
            }
        }
        return found;
    }

    /** The answer last mapped, with what the next is laid on. */
    private record Laid(
            Board board,
            org.fuin.porelo.contracts.planner.Board answer,
            Inputs inputs,
            ItemList<org.fuin.porelo.contracts.planner.Story> stories,
            ItemList<org.fuin.porelo.contracts.planner.Issue> noStory,
            @Nullable LaidRows<org.fuin.porelo.contracts.planner.Story> storiesLaid,
            @Nullable LaidRows<org.fuin.porelo.contracts.planner.Issue> noStoryLaid,
            List<org.fuin.porelo.contracts.planner.UnlistedIssue> unlisted,
            List<RuleBreach> rules,
            MinutesLeft estimates,
            int notWhole,
            boolean layable,
            Set<String> working) {

        /** The answer of the board laid on this one, or null when it is to be mapped whole. */
        @Nullable Laid on(final Board now, final Inputs inputs) {
            if (!layable
                    || inputs.reasons() != this.inputs.reasons()
                    || !inputs.tracker().equals(this.inputs.tracker())
                    || !now.workflow().equals(board.workflow())
                    || !now.repositories().equals(board.repositories())) {
                return null;
            }
            try {
                return new Layer(this, now, inputs).lay();
            } catch (final NotLaid e) {
                return null;
            }
        }
    }

    /** One frame laid on the answer before. */
    private static final class Layer {

        /** The rules a story breaks; every other is an issue's. */
        private static final Set<String> OF_STORIES =
                java.util.Arrays.stream(StoryRules.Rule.values())
                        .filter(StoryRules.Rule::ofStory)
                        .map(rule -> rule.spelled())
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());

        private final Laid last;

        private final Board before;

        private final Board now;

        private final Inputs inputs;

        private final BoardIndex was;

        private final BoardIndex is;

        private final StoryRules.Indexed rulesBefore;

        private final StoryRules.Indexed rulesNow;

        private Layer(final Laid last, final Board now, final Inputs inputs) {
            this.last = last;
            this.before = last.board();
            this.now = now;
            this.inputs = inputs;
            this.was = BoardIndex.of(before);
            this.is = BoardIndex.of(now);
            this.rulesBefore = new StoryRules.Indexed(before, was);
            this.rulesNow = new StoryRules.Indexed(now, is);
        }

        @Nullable Laid lay() {
            final Window storyWindow = Window.of(before.stories(), now.stories());
            final Window issueWindow = Window.of(before.issues(), now.issues());
            final Map<String, Story> storiesWas =
                    byId(before.stories(), storyWindow.from(), storyWindow.toBefore(), Story::id);
            final Map<String, Story> storiesIs =
                    byId(now.stories(), storyWindow.from(), storyWindow.toNow(), Story::id);
            final Map<String, Issue> issuesWas =
                    byId(before.issues(), issueWindow.from(), issueWindow.toBefore(), Issue::id);
            final Map<String, Issue> issuesIs =
                    byId(now.issues(), issueWindow.from(), issueWindow.toNow(), Issue::id);
            if (storiesWas == null || storiesIs == null || issuesWas == null || issuesIs == null) {
                return null;
            }
            // An id on two items maps as no single item does; the whole mapping tells it.
            for (final String id : storiesIs.keySet()) {
                if (is.storiesById(id).size() != 1) {
                    return null;
                }
            }
            for (final String id : issuesIs.keySet()) {
                if (is.issues(id).size() != 1) {
                    return null;
                }
            }
            final Set<String> changedStories = changed(storiesWas, storiesIs);
            final Set<String> changedIssues = changed(issuesWas, issuesIs);
            for (final String id : changedIssues) {
                final Issue old = issuesWas.get(id);
                final Issue fresh = issuesIs.get(id);
                // A finished issue's minutes move the medians every issue's minutes are read by.
                if ((old != null && last.estimates().sample(old))
                        || (fresh != null && last.estimates().sample(fresh))) {
                    return null;
                }
            }
            int notWhole = last.notWhole();
            // The issues a changed story takes in or gives up stand in a story or not anew.
            final Set<String> listed = new LinkedHashSet<>();
            for (final String id : changedStories) {
                final Story old = storiesWas.get(id);
                final Story fresh = storiesIs.get(id);
                if (old != null && !old.issuesWhole()) {
                    notWhole--;
                }
                if (fresh != null && !fresh.issuesWhole()) {
                    notWhole++;
                }
                final Set<String> oldIssues = old == null ? Set.of() : new HashSet<>(old.issues());
                final Set<String> freshIssues =
                        fresh == null ? Set.of() : new HashSet<>(fresh.issues());
                for (final String issue : oldIssues) {
                    if (!freshIssues.contains(issue)) {
                        listed.add(issue);
                    }
                }
                for (final String issue : freshIssues) {
                    if (!oldIssues.contains(issue)) {
                        listed.add(issue);
                    }
                }
            }
            // A story that comes to know all its issues, or no longer does, turns every issue's
            // rule of standing in no story on or off.
            if ((notWhole > 0) != (last.notWhole() > 0)) {
                return null;
            }
            // An issue put on, taken off or moved under another parent moves all below it too.
            final Set<String> moved = new LinkedHashSet<>(listed);
            for (final String id : changedIssues) {
                final Issue old = issuesWas.get(id);
                final Issue fresh = issuesIs.get(id);
                if (old == null || fresh == null || !Objects.equals(old.parent(), fresh.parent())) {
                    moved.add(id);
                }
            }
            final Set<String> resettled = new LinkedHashSet<>(moved);
            for (final String id : moved) {
                below(was, id, resettled);
                below(is, id, resettled);
            }
            final Set<String> storiesAgain = new LinkedHashSet<>(changedStories);
            storiesAgain.addAll(StoryRules.holding(before, changedIssues));
            storiesAgain.addAll(StoryRules.holding(now, changedIssues));
            // A start that went on changes its story's row though the story itself stays.
            final Set<String> started = new LinkedHashSet<>(last.inputs().preAnalyses().keySet());
            started.addAll(inputs.preAnalyses().keySet());
            started.removeIf(
                    id ->
                            Objects.equals(
                                    last.inputs().preAnalyses().get(id),
                                    inputs.preAnalyses().get(id)));
            storiesAgain.addAll(started);

            final Rows<org.fuin.porelo.contracts.planner.Story> stories =
                    stories(storyWindow, storiesWas, storiesAgain);
            final Set<String> noStoryAgain = new LinkedHashSet<>(changedIssues);
            noStoryAgain.addAll(resettled);
            noStoryAgain.addAll(issuesWas.keySet());
            noStoryAgain.addAll(issuesIs.keySet());
            final Rows<org.fuin.porelo.contracts.planner.Issue> noStory =
                    noStory(noStoryAgain, changedIssues);
            // A story ranked moves its breach among the others too.
            final List<RuleBreach> rules =
                    storiesAgain.isEmpty() && noStoryAgain.isEmpty() && storyWindow.empty()
                            ? last.rules()
                            : rules(
                                    storiesAgain,
                                    judgedAgain(noStoryAgain, changedIssues, issuesWas, issuesIs),
                                    notWhole);
            final List<org.fuin.porelo.contracts.planner.UnlistedIssue> unlisted =
                    now.unlisted() == before.unlisted() || now.unlisted().equals(before.unlisted())
                            ? last.unlisted()
                            : now.unlisted().stream().map(BoardViews::unlistedIssue).toList();
            final org.fuin.porelo.contracts.planner.Board answer =
                    BoardAnswers.board(
                            BoardAnswers.workflowOf(
                                    now, inputs.reasons(), inputs.tracker(), inputs.freshness()),
                            now,
                            inputs.reasons(),
                            stories.answer(),
                            unlisted,
                            rules,
                            inputs.pendingSaves(),
                            noStory.answer());
            return new Laid(
                    now,
                    answer,
                    inputs,
                    stories.rows(),
                    noStory.rows(),
                    stories.laid(),
                    noStory.laid(),
                    unlisted,
                    rules,
                    last.estimates(),
                    notWhole,
                    true,
                    WorkingIssues.laid(last.working(), now, is, changedIssues));
        }

        /**
         * The issues whose breaches are judged again: those mapped again, and those whose breach a
         * changed issue makes or takes though they are as they were, which are the issues waiting
         * on it and its parent before and now.
         */
        private Set<String> judgedAgain(
                final Set<String> mapped,
                final Set<String> changedIssues,
                final Map<String, Issue> issuesWas,
                final Map<String, Issue> issuesIs) {
            final Set<String> judged = new LinkedHashSet<>(mapped);
            for (final String id : changedIssues) {
                is.blocking(id).forEach(waiting -> judged.add(waiting.id()));
                for (final @Nullable Issue issue :
                        java.util.Arrays.asList(issuesWas.get(id), issuesIs.get(id))) {
                    final @Nullable String parent = issue == null ? null : issue.parent();
                    if (parent != null) {
                        judged.add(parent);
                    }
                }
            }
            return judged;
        }

        /** The ids whose items differ between two windows, or stand in one of them alone. */
        private static <T> Set<String> changed(final Map<String, T> was, final Map<String, T> is) {
            final Set<String> changed = new LinkedHashSet<>();
            was.forEach(
                    (id, item) -> {
                        if (!item.equals(is.get(id))) {
                            changed.add(id);
                        }
                    });
            is.forEach(
                    (id, item) -> {
                        if (!item.equals(was.get(id))) {
                            changed.add(id);
                        }
                    });
            return changed;
        }

        /** Adds the issues below an issue on a board, at any depth. */
        private static void below(final BoardIndex index, final String id, final Set<String> into) {
            final ArrayDeque<String> pending = new ArrayDeque<>(List.of(id));
            final Set<String> seen = new HashSet<>();
            while (!pending.isEmpty()) {
                final String at = pending.remove();
                if (!seen.add(at)) {
                    continue;
                }
                for (final Issue child : index.children(at)) {
                    into.add(child.id());
                    pending.add(child.id());
                }
            }
        }

        /**
         * Rows laid: the list the answer carries, the list the next frame is laid on, and what they
         * changed against the rows sent before, null when the answer carries those rows themselves.
         */
        private record Rows<T>(List<T> answer, ItemList<T> rows, @Nullable LaidRows<T> laid) {}

        /** The stories' rows: the window's laid anew, and each story to map again outside it. */
        private Rows<org.fuin.porelo.contracts.planner.Story> stories(
                final Window window, final Map<String, Story> storiesWas, final Set<String> again) {
            ItemList<org.fuin.porelo.contracts.planner.Story> rows = last.stories();
            final Map<String, org.fuin.porelo.contracts.planner.Story> sent = new HashMap<>();
            final List<String> idsWas = new ArrayList<>();
            for (int at = window.from(); at < window.toBefore(); at++) {
                final org.fuin.porelo.contracts.planner.Story row = rows.get(at);
                sent.put(row.id(), row);
                idsWas.add(row.id());
            }
            for (int at = window.from(); at < window.toBefore(); at++) {
                rows = rows.without(window.from());
            }
            final Set<String> changed = new HashSet<>();
            final List<String> idsIs = new ArrayList<>();
            for (int at = window.from(); at < window.toNow(); at++) {
                final Story story = now.stories().get(at);
                final org.fuin.porelo.contracts.planner.Story row = sent.get(story.id());
                final org.fuin.porelo.contracts.planner.Story laid =
                        row != null
                                        && !again.contains(story.id())
                                        && story.equals(storiesWas.get(story.id()))
                                ? row
                                : story(story);
                if (!laid.equals(row)) {
                    changed.add(story.id());
                }
                rows = rows.inserted(at, laid);
                idsIs.add(story.id());
            }
            final Set<String> inWindow = new HashSet<>(idsIs);
            for (final String id : again) {
                final List<Story> found = is.storiesById(id);
                if (found.size() != 1 || inWindow.contains(id)) {
                    continue;
                }
                final int at = is.place(found.getFirst());
                final org.fuin.porelo.contracts.planner.Story laid = story(found.getFirst());
                if (!laid.equals(rows.get(at))) {
                    rows = rows.with(at, laid);
                    changed.add(id);
                }
            }
            // Unchanged, the answer carries the list sent before itself, which tells the stream so.
            if (changed.isEmpty() && idsWas.equals(idsIs)) {
                return new Rows<>(last.answer().stories(), rows, null);
            }
            final Set<String> stay = new HashSet<>(idsIs);
            final List<String> removed = idsWas.stream().filter(id -> !stay.contains(id)).toList();
            final List<org.fuin.porelo.contracts.planner.Story> changedRows = new ArrayList<>();
            final ItemList<org.fuin.porelo.contracts.planner.Story> laidRows = rows;
            changed.stream()
                    .map(id -> is.place(is.storiesById(id).getFirst()))
                    .sorted()
                    .forEach(at -> changedRows.add(laidRows.get(at)));
            return new Rows<>(
                    rows,
                    rows,
                    new LaidRows<>(
                            last.answer().stories(), changedRows, removed, !idsWas.equals(idsIs)));
        }

        /** A story's answer on the board now. */
        private org.fuin.porelo.contracts.planner.Story story(final Story story) {
            final Map<String, Double> minutes = new HashMap<>();
            final List<String> shown = new ArrayList<>(story.issues());
            // The story shows its issues' sub-issues too, each with its own minutes.
            shown.addAll(BoardViews.below(is, story));
            for (final String id : shown) {
                final Double own = last.estimates().left(is, id);
                if (own != null) {
                    minutes.put(id, own);
                }
            }
            return BoardViews.story(
                    now,
                    story,
                    minutes,
                    rulesNow.leastPriority(story).orElse(null),
                    inputs.preAnalyses().get(story.id()));
        }

        /** An issue's answer on the board now, as the issues in no story show it. */
        private org.fuin.porelo.contracts.planner.Issue issue(final Issue issue) {
            final Double own = last.estimates().left(is, issue.id());
            return BoardViews.issue(issue, own == null ? Map.of() : Map.of(issue.id(), own));
        }

        /**
         * The place of an issue in no story on a board: by its state's place in the workflow, then
         * by its place among the board's issues.
         */
        private static long place(final Board board, final BoardIndex index, final String id) {
            final Issue issue = index.issues(id).getFirst();
            return (long) BoardViews.place(board, issue.state()) * Integer.MAX_VALUE
                    + index.place(issue);
        }

        /** The first index whose row does not come before the place given. */
        private static int lowerBound(
                final List<org.fuin.porelo.contracts.planner.Issue> rows,
                final long place,
                final Board board,
                final BoardIndex index) {
            int low = 0;
            int high = rows.size();
            while (low < high) {
                final int middle = (low + high) >>> 1;
                if (place(board, index, rows.get(middle).id()) < place) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low;
        }

        /**
         * The rows of the issues in no story: each to show again taken out where it stood and put
         * in where it stands now, the others keeping their order.
         */
        private Rows<org.fuin.porelo.contracts.planner.Issue> noStory(
                final Set<String> again, final Set<String> changedIssues) {
            ItemList<org.fuin.porelo.contracts.planner.Issue> rows = last.noStory();
            final Map<String, Integer> stood = new HashMap<>();
            final Map<String, org.fuin.porelo.contracts.planner.Issue> sent = new HashMap<>();
            for (final String id : again) {
                if (was.issues(id).size() == 1 && !rulesBefore.inStories(id)) {
                    final int at = lowerBound(rows, place(before, was, id), before, was);
                    if (at >= rows.size() || !rows.get(at).id().equals(id)) {
                        throw new NotLaid();
                    }
                    stood.put(id, at);
                    sent.put(id, rows.get(at));
                }
            }
            final List<Integer> out = new ArrayList<>(stood.values());
            out.sort(Comparator.reverseOrder());
            for (final int at : out) {
                rows = rows.without(at);
            }
            final List<String> added = new ArrayList<>();
            final Set<String> stands = new LinkedHashSet<>();
            final Set<String> changed = new HashSet<>();
            for (final String id : again) {
                if (is.issues(id).size() != 1 || rulesNow.inStories(id)) {
                    continue;
                }
                final Issue issue = is.issues(id).getFirst();
                final org.fuin.porelo.contracts.planner.Issue row = sent.get(id);
                final org.fuin.porelo.contracts.planner.Issue laid =
                        row != null && !changedIssues.contains(id) ? row : issue(issue);
                if (!laid.equals(row)) {
                    changed.add(id);
                }
                if (row == null) {
                    added.add(id);
                }
                rows = rows.inserted(lowerBound(rows, place(now, is, id), now, is), laid);
                stands.add(id);
            }
            final List<String> removed = new ArrayList<>();
            sent.keySet().stream()
                    .filter(id -> !stands.contains(id))
                    .sorted(Comparator.comparingInt(id -> Objects.requireNonNull(stood.get(id))))
                    .forEach(removed::add);
            boolean reordered = !added.isEmpty() || !removed.isEmpty();
            final Map<Integer, String> at = new java.util.TreeMap<>();
            for (final String id : stands) {
                final int found = lowerBound(rows, place(now, is, id), now, is);
                at.put(found, id);
                if (!Objects.equals(stood.get(id), found)) {
                    reordered = true;
                }
            }
            // Unchanged, the answer carries the list sent before itself, which tells the stream so.
            if (changed.isEmpty() && !reordered) {
                return new Rows<>(last.answer().noStory(), rows, null);
            }
            final List<org.fuin.porelo.contracts.planner.Issue> changedRows = new ArrayList<>();
            for (final Map.Entry<Integer, String> row : at.entrySet()) {
                if (changed.contains(row.getValue())) {
                    changedRows.add(rows.get(row.getKey()));
                }
            }
            return new Rows<>(
                    rows,
                    rows,
                    new LaidRows<>(last.answer().noStory(), changedRows, removed, reordered));
        }

        /**
         * The rules' breaches: those of the stories and issues given judged anew, in the board's
         * order, the others as they were.
         */
        private List<RuleBreach> rules(
                final Set<String> stories, final Set<String> issues, final int notWhole) {
            final List<RuleBreach> ofStories = new ArrayList<>();
            final List<RuleBreach> ofIssues = new ArrayList<>();
            for (final RuleBreach breach : last.rules()) {
                if (OF_STORIES.contains(breach.rule())) {
                    if (!stories.contains(breach.item())) {
                        ofStories.add(breach);
                    }
                } else if (!issues.contains(breach.item())) {
                    ofIssues.add(breach);
                }
            }
            for (final String id : stories) {
                final List<Story> found = is.storiesById(id);
                if (found.size() == 1) {
                    rulesNow.ofStory(found.getFirst()).stream()
                            .map(BoardAnswers::ruleBreach)
                            .forEach(ofStories::add);
                }
            }
            // Sorted stably, so an item's breaches keep the rules' order.
            ofStories.sort(
                    Comparator.comparingInt(
                            breach -> is.place(is.storiesById(breach.item()).getFirst())));
            for (final String id : issues) {
                final List<Issue> found = is.issues(id);
                if (found.size() == 1) {
                    rulesNow.ofIssue(found.getFirst(), notWhole == 0).stream()
                            .map(BoardAnswers::ruleBreach)
                            .forEach(ofIssues::add);
                }
            }
            ofIssues.sort(
                    Comparator.comparingInt(
                            breach -> is.place(is.issues(breach.item()).getFirst())));
            final List<RuleBreach> all = new ArrayList<>(ofStories);
            all.addAll(ofIssues);
            return List.copyOf(all);
        }
    }
}
