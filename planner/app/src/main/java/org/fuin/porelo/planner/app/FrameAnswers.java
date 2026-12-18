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
import org.fuin.porelo.planner.app.answers.RuleBreach;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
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
 * depends on them: the stories that hold a changed issue or a parent above it, the issues waiting
 * on a changed issue, the issues whose story changed and everything under them. The board's open
 * counts follow by taking the changed issues' counts out and putting them in again. A run that
 * started, changed or ended maps its story again, the issues it names and those its story holds.
 *
 * <p>The answer is mapped whole for the first board, and whenever what lies beside the items
 * changed or a change cannot be laid exactly: another workflow, work, tracker, repositories or
 * reasons; an id on two items; a finished issue the minutes' medians are read from; a story that
 * comes to know all its issues or no longer does, which changes every issue's rule; minutes whose
 * sum would not stay exact; and a fault while laying, which is told once at debug. A laid answer
 * equals the whole answer of its board.
 *
 * <p>Not thread-safe: one stream maps its frames in turn.
 */
final class FrameAnswers {

    private static final Logger LOG = LoggerFactory.getLogger(FrameAnswers.class);

    /** This computer's installation, read for each frame, since it can change under a stream. */
    private final org.fuin.porelo.planner.core.porelo.Installation installation;

    private @Nullable Laid laid;

    /** The frames after the first mapped whole, not laid on the answer before. */
    private int wholeAgain;

    /** Whether a fault while laying a frame was told. */
    private boolean toldFault;

    FrameAnswers() {
        this(org.fuin.porelo.planner.core.porelo.Installation.READY);
    }

    FrameAnswers(final org.fuin.porelo.planner.core.porelo.Installation installation) {
        this.installation = installation;
    }

    /**
     * A board's answer, with what its rows changed against the rows of the answer before when they
     * were laid on them; both are null for an answer mapped whole, and one is null where the answer
     * carries the rows before themselves.
     *
     * @param board the answer
     * @param stories what its stories changed against the answer before's
     * @param noStory what its issues in no story changed against the answer before's
     */
    record Answer(
            org.fuin.porelo.planner.app.answers.Board board,
            @Nullable LaidRows<org.fuin.porelo.planner.app.answers.Story> stories,
            @Nullable LaidRows<org.fuin.porelo.planner.app.answers.Issue> noStory) {

        /**
         * An answer with nothing told of its rows, which are compared with those sent.
         *
         * @param board the answer
         */
        Answer(final org.fuin.porelo.planner.app.answers.Board board) {
            this(board, null, null);
        }
    }

    /** Maps a board's answer, laid on the answer before when it can be. */
    Answer board(
            final TaskHelds.Counts held,
            final Board board,
            final Snapshot snapshot,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final WorkViews.Freshness freshness,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final @Nullable String plan,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed) {
        final Inputs inputs =
                new Inputs(
                        held,
                        snapshot,
                        reasons,
                        tracker,
                        freshness,
                        pendingSaves,
                        plan,
                        placed,
                        installation.read());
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
        return new Answer(mapped.answer(), mapped.storiesLaid(), mapped.noStoryLaid());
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
        final OpenWork.Counter counter = new OpenWork.Counter(board);
        final org.fuin.porelo.planner.app.answers.Board answer =
                WorkViews.boardOf(
                        inputs.held(),
                        board,
                        inputs.snapshot(),
                        inputs.reasons(),
                        inputs.tracker(),
                        inputs.freshness(),
                        inputs.pendingSaves(),
                        inputs.plan(),
                        inputs.placed(),
                        counter,
                        inputs.installation());
        int notWhole = 0;
        for (final Story story : board.stories()) {
            if (!story.issuesWhole()) {
                notWhole++;
            }
        }
        final OpenWork.Tally tally = counter.tally();
        final List<org.fuin.porelo.planner.app.answers.UnlistedIssue> unlisted = answer.unlisted();
        final List<RuleBreach> rules = answer.rules();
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
                counter.estimates(),
                tally,
                notWhole,
                !counter.anyTwice() && tally.exact());
    }

    /** What an answer is mapped with beside its board. */
    private record Inputs(
            TaskHelds.Counts held,
            Snapshot snapshot,
            boolean reasons,
            org.fuin.porelo.planner.store.Tracker tracker,
            WorkViews.Freshness freshness,
            List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            @Nullable String plan,
            List<org.fuin.porelo.planner.core.plan.Placement> placed,
            org.fuin.porelo.planner.core.porelo.Installation.Fact installation) {}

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
            org.fuin.porelo.planner.app.answers.Board answer,
            Inputs inputs,
            ItemList<org.fuin.porelo.planner.app.answers.Story> stories,
            ItemList<org.fuin.porelo.planner.app.answers.Issue> noStory,
            @Nullable LaidRows<org.fuin.porelo.planner.app.answers.Story> storiesLaid,
            @Nullable LaidRows<org.fuin.porelo.planner.app.answers.Issue> noStoryLaid,
            List<org.fuin.porelo.planner.app.answers.UnlistedIssue> unlisted,
            List<RuleBreach> rules,
            OpenWork.Estimates estimates,
            OpenWork.Tally tally,
            int notWhole,
            boolean layable) {

        /** The answer of the board laid on this one, or null when it is to be mapped whole. */
        @Nullable Laid on(final Board now, final Inputs inputs) {
            if (!layable
                    || inputs.reasons() != this.inputs.reasons()
                    || !inputs.tracker().equals(this.inputs.tracker())
                    || !now.workflow().equals(board.workflow())
                    || !now.work().equals(board.work())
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

        private static final RuleBreach.RuleEnum BELOW_ISSUE =
                RuleBreach.RuleEnum.fromValue(StoryRules.Rule.STORY_PRIORITY_BELOW_ISSUE.spelled());

        private final Laid last;

        private final Board before;

        private final Board now;

        private final Inputs inputs;

        private final BoardIndex was;

        private final BoardIndex is;

        private final OpenWork.Indexed openBefore;

        private final OpenWork.Indexed openNow;

        private final StoryRules.Indexed rulesBefore;

        private final StoryRules.Indexed rulesNow;

        private Layer(final Laid last, final Board now, final Inputs inputs) {
            this.last = last;
            this.before = last.board();
            this.now = now;
            this.inputs = inputs;
            this.was = BoardIndex.of(before);
            this.is = BoardIndex.of(now);
            this.openBefore = new OpenWork.Indexed(before, was, last.estimates());
            this.openNow = new OpenWork.Indexed(now, is, last.estimates());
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
            // An issue's answer reads the stories holding it or its parent, and the runs.
            final Set<String> answered = new LinkedHashSet<>(changedIssues);
            for (final String id : listed) {
                answered.add(id);
                was.children(id).forEach(child -> answered.add(child.id()));
                is.children(id).forEach(child -> answered.add(child.id()));
            }
            final Set<String> runStories = new LinkedHashSet<>();
            for (final Map.Entry<String, Run> run : inputs.snapshot().runs().entrySet()) {
                runStories.add(run.getKey());
                named(run.getValue(), runStories, answered);
            }
            // The board's answer reads the record of the work through its runs alone: a run that
            // started, changed or ended changes its story's answer, the issues it names, and
            // whether each issue its story holds, or holds the parent of, stands beside a run.
            final Map<String, Run> runsWas = last.inputs().snapshot().runs();
            final Map<String, Run> runsIs = inputs.snapshot().runs();
            if (runsWas != runsIs && !runsWas.equals(runsIs)) {
                final Set<String> keys = new LinkedHashSet<>(runsWas.keySet());
                keys.addAll(runsIs.keySet());
                for (final String key : keys) {
                    final @Nullable Run old = runsWas.get(key);
                    final @Nullable Run fresh = runsIs.get(key);
                    if (Objects.equals(old, fresh)) {
                        continue;
                    }
                    final Set<String> stories = new LinkedHashSet<>(List.of(key));
                    if (old != null) {
                        named(old, stories, answered);
                    }
                    if (fresh != null) {
                        named(fresh, stories, answered);
                    }
                    runStories.addAll(stories);
                    for (final String story : stories) {
                        for (final Story held : is.storiesById(story)) {
                            for (final String id : held.issues()) {
                                answered.add(id);
                                is.children(id).forEach(child -> answered.add(child.id()));
                            }
                        }
                    }
                }
            }
            // An issue's open counts read whether its blockers hold it back.
            final Set<String> counted = new LinkedHashSet<>(changedIssues);
            for (final String id : changedIssues) {
                was.blocking(id).forEach(waiting -> counted.add(waiting.id()));
                is.blocking(id).forEach(waiting -> counted.add(waiting.id()));
            }
            final OpenWork.Tally tally = last.tally().copy();
            for (final String id : counted) {
                was.issues(id).forEach(issue -> openBefore.tally(tally, issue, -1));
                is.issues(id).forEach(issue -> openNow.tally(tally, issue, 1));
            }
            if (!tally.exact()) {
                return null;
            }
            final Set<String> touching = new LinkedHashSet<>(counted);
            touching.addAll(answered);
            final Set<String> storiesAgain = new LinkedHashSet<>(changedStories);
            storiesAgain.addAll(StoryRules.holding(before, touching));
            storiesAgain.addAll(StoryRules.holding(now, touching));
            storiesAgain.addAll(runStories);

            final Rows<org.fuin.porelo.planner.app.answers.Story> stories =
                    stories(storyWindow, storiesWas, storiesAgain);
            final Set<String> noStoryAgain = new LinkedHashSet<>(changedIssues);
            noStoryAgain.addAll(resettled);
            noStoryAgain.addAll(answered);
            noStoryAgain.addAll(issuesWas.keySet());
            noStoryAgain.addAll(issuesIs.keySet());
            final Rows<org.fuin.porelo.planner.app.answers.Issue> noStory =
                    noStory(noStoryAgain, answered);
            // A story ranked moves its breach among the others too.
            final List<RuleBreach> rules =
                    storiesAgain.isEmpty() && noStoryAgain.isEmpty() && storyWindow.empty()
                            ? last.rules()
                            : rules(storiesAgain, noStoryAgain, notWhole);
            final List<org.fuin.porelo.planner.app.answers.UnlistedIssue> unlisted =
                    now.unlisted() == before.unlisted() || now.unlisted().equals(before.unlisted())
                            ? last.unlisted()
                            : now.unlisted().stream().map(WorkViews::unlistedIssue).toList();
            final org.fuin.porelo.planner.app.answers.Board answer =
                    WorkViews.board(
                            WorkViews.workflowOf(
                                    now,
                                    inputs.reasons(),
                                    inputs.tracker(),
                                    inputs.freshness(),
                                    inputs.installation()),
                            now,
                            inputs.reasons(),
                            stories.answer(),
                            unlisted,
                            WorkViews.open(tally.open()),
                            rules,
                            inputs.pendingSaves(),
                            noStory.answer(),
                            inputs.plan());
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
                    tally,
                    notWhole,
                    true);
        }

        /** Adds a run's story to the stories given and the issues it names to the issues given. */
        private static void named(
                final Run run, final Set<String> stories, final Set<String> issues) {
            stories.add(run.story());
            issues.addAll(run.places().keySet());
            issues.addAll(run.issues().keySet());
            issues.addAll(run.heldBack());
            for (final Offer offer : run.offers()) {
                issues.addAll(offer.binding().issues());
            }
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
        private Rows<org.fuin.porelo.planner.app.answers.Story> stories(
                final Window window, final Map<String, Story> storiesWas, final Set<String> again) {
            ItemList<org.fuin.porelo.planner.app.answers.Story> rows = last.stories();
            final Map<String, org.fuin.porelo.planner.app.answers.Story> sent = new HashMap<>();
            final List<String> idsWas = new ArrayList<>();
            for (int at = window.from(); at < window.toBefore(); at++) {
                final org.fuin.porelo.planner.app.answers.Story row = rows.get(at);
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
                final org.fuin.porelo.planner.app.answers.Story row = sent.get(story.id());
                final org.fuin.porelo.planner.app.answers.Story laid =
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
                final org.fuin.porelo.planner.app.answers.Story laid = story(found.getFirst());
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
            final List<org.fuin.porelo.planner.app.answers.Story> changedRows = new ArrayList<>();
            final ItemList<org.fuin.porelo.planner.app.answers.Story> laidRows = rows;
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
        private org.fuin.porelo.planner.app.answers.Story story(final Story story) {
            final Map<String, Double> minutes = new HashMap<>();
            final List<String> shown = new ArrayList<>(story.issues());
            // The story shows its issues' sub-issues too, each with its own minutes.
            shown.addAll(WorkViews.below(is, story));
            for (final String id : shown) {
                final Double own = openNow.minutes(id);
                if (own != null) {
                    minutes.put(id, own);
                }
            }
            return WorkViews.story(
                    inputs.held(),
                    inputs.placed(),
                    now,
                    story,
                    inputs.snapshot(),
                    minutes,
                    openNow.story(story),
                    rulesNow.leastPriority(story).orElse(null));
        }

        /** An issue's answer on the board now, as the issues in no story show it. */
        private org.fuin.porelo.planner.app.answers.Issue issue(final Issue issue) {
            final Double own = openNow.minutes(issue.id());
            return WorkAnswers.issue(
                    now,
                    issue,
                    inputs.snapshot(),
                    own == null ? Map.of() : Map.of(issue.id(), own));
        }

        /**
         * The place of an issue in no story on a board: by its state's place in the workflow, then
         * by its place among the board's issues.
         */
        private static long place(final Board board, final BoardIndex index, final String id) {
            final Issue issue = index.issues(id).getFirst();
            return (long) WorkViews.place(board, issue.state()) * Integer.MAX_VALUE
                    + index.place(issue);
        }

        /** The first index whose row does not come before the place given. */
        private static int lowerBound(
                final List<org.fuin.porelo.planner.app.answers.Issue> rows,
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
        private Rows<org.fuin.porelo.planner.app.answers.Issue> noStory(
                final Set<String> again, final Set<String> answered) {
            ItemList<org.fuin.porelo.planner.app.answers.Issue> rows = last.noStory();
            final Map<String, Integer> stood = new HashMap<>();
            final Map<String, org.fuin.porelo.planner.app.answers.Issue> sent = new HashMap<>();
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
                final org.fuin.porelo.planner.app.answers.Issue row = sent.get(id);
                final org.fuin.porelo.planner.app.answers.Issue laid =
                        row != null && !answered.contains(id) ? row : issue(issue);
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
            final List<org.fuin.porelo.planner.app.answers.Issue> changedRows = new ArrayList<>();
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
         * The rules' breaches: those of the stories and issues mapped again judged anew, in the
         * board's order, the others as they were.
         */
        private List<RuleBreach> rules(
                final Set<String> stories, final Set<String> issues, final int notWhole) {
            final List<RuleBreach> ofStories = new ArrayList<>();
            final List<RuleBreach> ofIssues = new ArrayList<>();
            for (final RuleBreach breach : last.rules()) {
                if (breach.rule() == BELOW_ISSUE) {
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
                    rulesNow.belowIssue(found.getFirst())
                            .map(WorkViews::ruleBreach)
                            .ifPresent(ofStories::add);
                }
            }
            ofStories.sort(
                    Comparator.comparingInt(
                            breach -> is.place(is.storiesById(breach.item()).getFirst())));
            if (notWhole > 0) {
                // A story whose issues are not all known may name any issue: none is in no story.
                ofIssues.clear();
            } else {
                for (final String id : issues) {
                    final List<Issue> found = is.issues(id);
                    if (found.size() == 1) {
                        rulesNow.inNoStory(found.getFirst())
                                .map(WorkViews::ruleBreach)
                                .ifPresent(ofIssues::add);
                    }
                }
                ofIssues.sort(
                        Comparator.comparingInt(
                                breach -> is.place(is.issues(breach.item()).getFirst())));
            }
            final List<RuleBreach> all = new ArrayList<>(ofStories);
            all.addAll(ofIssues);
            return List.copyOf(all);
        }
    }
}
