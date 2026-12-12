package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * What is still open of a story or a whole board: its issues per state, those blocked by an open
 * issue, the sizes and minutes of what is left to build, and what waits for the person's review.
 *
 * <p>An issue is left to build while it stands neither in a closed state nor in the review state:
 * of the states a work rule's work ends in that are neither working nor closed, the one latest in
 * the workflow, where the last work ends. An earlier work's end, such as an analysis's, waits for
 * the person's next step and is left to build. An issue left to build is blocked while an issue it
 * waits on stands on the board and holds it back, neither closed nor in review ({@link
 * WorkProposal#blockerDone}); it then counts as blocked, not under its state. An issue in a state
 * the workflow lacks counts in no state, but in every other figure.
 *
 * @param states each state of the workflow, in order, with the number of its issues that are not
 *     blocked
 * @param blocked the issues left to build that an open issue blocks
 * @param sizes each size of the issues left to build, smallest first, only sizes that occur
 * @param unsized the issues left to build without a size
 * @param left the issues left to build, the blocked ones included
 * @param minutes the minutes left over the issues left to build that have minutes, or null when
 *     none has
 * @param unestimated the issues left to build without minutes
 * @param review the issues waiting for the person's review
 */
public record OpenWork(
        List<Count> states,
        int blocked,
        List<Count> sizes,
        int unsized,
        int left,
        @Nullable Double minutes,
        int unestimated,
        int review) {

    private static final String REJECTED = "Rejected";

    /**
     * A name with its number of issues.
     *
     * @param name a state's or size's name
     * @param issues how many issues
     */
    public record Count(String name, int issues) {}

    /** Copies the lists. */
    public OpenWork {
        states = List.copyOf(states);
        sizes = List.copyOf(sizes);
    }

    /**
     * Counts the open work of one board, its stories and the board as a whole, reading the board
     * once, so a large board costs one pass per story and not one per story and issue.
     */
    public static final class Counter {

        private final Board board;

        private final Map<String, Issue> byId = new HashMap<>();

        private final Map<String, List<String>> children = new HashMap<>();

        private final Set<String> holding = new HashSet<>();

        /** The ids that name two issues or two stories, as {@link Board#twice} tells. */
        private final Set<String> twice = new HashSet<>();

        private final Set<String> review;

        private final Estimates estimates;

        private final Map<String, Double> minutes;

        private @Nullable Tally whole;

        /**
         * Reads a board's issues, the review states and each issue's minutes left.
         *
         * @param board the board
         */
        public Counter(final Board board) {
            this.board = board;
            final Set<String> seenIssues = new HashSet<>();
            final Set<String> seenStories = new HashSet<>();
            for (final Story story : board.stories()) {
                if (!seenStories.add(story.id())) {
                    twice.add(story.id());
                }
            }
            for (final Issue issue : board.issues()) {
                if (!seenIssues.add(issue.id())) {
                    twice.add(issue.id());
                }
                byId.put(issue.id(), issue);
                if (issue.parent() != null) {
                    children.computeIfAbsent(issue.parent(), key -> new ArrayList<>())
                            .add(issue.id());
                }
                if (!WorkProposal.blockerDone(board, issue)) {
                    holding.add(issue.id());
                }
            }
            this.review = reviewStates(board);
            this.estimates = new Estimates(board, review);
            this.minutes = estimates.all(board);
        }

        /**
         * The medians the minutes left were read with, which tell an issue's minutes on a board
         * whose finished issues are the same.
         *
         * @return the estimates
         */
        public Estimates estimates() {
            return estimates;
        }

        /**
         * Whether an id names two issues or two stories of the board.
         *
         * @return true when one does
         */
        public boolean anyTwice() {
            return !twice.isEmpty();
        }

        /**
         * Each issue's minutes left that has any, as {@link OpenWork#minutesLeft(Board)} answers
         * them.
         *
         * @return the minutes left by issue id
         */
        public Map<String, Double> minutes() {
            return minutes;
        }

        /**
         * What is open of one story: the issues it names and their sub-issues, each once; null when
         * the board does not hold every issue its head names, or holds one of its ids twice, so
         * nothing is told as if it did.
         *
         * @param story the story
         * @return the story's open work, or null
         */
        public @Nullable OpenWork story(final Story story) {
            // An id on two issues tells no one issue to count.
            if (!story.issuesWhole() || story.issues().stream().anyMatch(twice::contains)) {
                return null;
            }
            final Set<String> ids = new LinkedHashSet<>();
            final Deque<String> next = new ArrayDeque<>(story.issues());
            while (!next.isEmpty()) {
                final String id = next.pop();
                if (byId.containsKey(id) && ids.add(id)) {
                    next.addAll(children.getOrDefault(id, List.of()));
                }
            }
            final List<Issue> issues = new ArrayList<>();
            ids.forEach(id -> issues.add(byId.get(id)));
            return count(issues);
        }

        /**
         * What is open of the whole board, every issue it holds counted once, in a story or not.
         *
         * @return the board's open work
         */
        public OpenWork board() {
            return tally().open();
        }

        /**
         * The counts of the whole board, each issue counted once, which a change of a few issues
         * then counts on by taking theirs out and putting them in again.
         *
         * @return the board's counts, a copy
         */
        public Tally tally() {
            Tally counted = whole;
            if (counted == null) {
                counted = countOf(board.issues());
                whole = counted;
            }
            return counted.copy();
        }

        private OpenWork count(final Collection<Issue> issues) {
            return countOf(issues).open();
        }

        private Tally countOf(final Collection<Issue> issues) {
            final Tally tally = new Tally(board.workflow());
            for (final Issue issue : issues) {
                final boolean building = leftToBuild(board, review, issue);
                tally.add(
                        issue,
                        review.contains(issue.state()),
                        building,
                        building
                                && (issue.blockedBy().stream().anyMatch(holding::contains)
                                        || issue.waitsOn().stream().anyMatch(Wait::holds)),
                        building ? minutes.get(issue.id()) : null,
                        1);
            }
            return tally;
        }
    }

    /**
     * Counts of open work that issues are put into and taken out of one at a time, so a board's
     * counts follow a change of a few of its issues without counting the board again.
     */
    public static final class Tally {

        /** The finest part of a minute a figure may hold for the sum to stay exact in any order. */
        private static final double PARTS = 1024;

        /** The largest figure the sum stays exact for, far below a double's whole range. */
        private static final double MOST = 1e9;

        private final List<String> states;

        private final int[] perState;

        private final int[] perSize;

        private int blocked;

        private int unsized;

        private int left;

        private int unestimated;

        private int review;

        private int timed;

        private double minutes;

        private boolean exact = true;

        /**
         * No issue counted yet.
         *
         * @param workflow the workflow whose states are counted
         */
        public Tally(final Workflow workflow) {
            this.states = workflow.states();
            this.perState = new int[states.size()];
            this.perSize = new int[Fields.SIZES.size()];
        }

        private Tally(final Tally other) {
            this.states = other.states;
            this.perState = other.perState.clone();
            this.perSize = other.perSize.clone();
            this.blocked = other.blocked;
            this.unsized = other.unsized;
            this.left = other.left;
            this.unestimated = other.unestimated;
            this.review = other.review;
            this.timed = other.timed;
            this.minutes = other.minutes;
            this.exact = other.exact;
        }

        /**
         * The same counts, to be changed apart from these.
         *
         * @return the copy
         */
        public Tally copy() {
            return new Tally(this);
        }

        /**
         * Whether the minutes summed are exact whatever order they came in: each a whole number of
         * a 1024th of a minute and small, so a sum taken out and put in again equals one counted
         * anew.
         *
         * @return false once a figure was not
         */
        public boolean exact() {
            return exact;
        }

        /**
         * Counts an issue in or out.
         *
         * @param issue the issue
         * @param waiting whether it waits for the person's review
         * @param building whether it is left to build
         * @param blockedNow whether it is left to build and held back by a blocker or a wait
         * @param own its minutes left, null for none
         * @param sign 1 to count it in, -1 to take it out
         */
        void add(
                final Issue issue,
                final boolean waiting,
                final boolean building,
                final boolean blockedNow,
                final @Nullable Double own,
                final int sign) {
            if (waiting) {
                review += sign;
            }
            // An issue whose wait opened again counts as blocked even while a run works it: the
            // run goes on, but nothing more of it may start until the wait is done.
            if (blockedNow) {
                blocked += sign;
            } else {
                // A state the workflow lacks is shown outside it, not counted here.
                final int at = states.indexOf(issue.state());
                if (at >= 0) {
                    perState[at] += sign;
                }
            }
            if (!building) {
                return;
            }
            left += sign;
            final int size = issue.size() == null ? -1 : Fields.SIZES.indexOf(issue.size());
            if (size < 0) {
                unsized += sign;
            } else {
                perSize[size] += sign;
            }
            if (own == null) {
                unestimated += sign;
            } else {
                minutes += sign * own;
                timed += sign;
                final double parts = own * PARTS;
                if (!(Math.abs(own) < MOST && parts == Math.rint(parts))) {
                    exact = false;
                }
            }
        }

        /**
         * The open work counted.
         *
         * @return the open work
         */
        public OpenWork open() {
            final List<Count> stateCounts = new ArrayList<>();
            for (int at = 0; at < states.size(); at++) {
                // A state named twice is counted at its first place, as a map keyed by it would.
                if (states.indexOf(states.get(at)) == at) {
                    stateCounts.add(new Count(states.get(at), perState[at]));
                }
            }
            final List<Count> sizeCounts = new ArrayList<>();
            for (int at = 0; at < perSize.length; at++) {
                if (perSize[at] > 0) {
                    sizeCounts.add(new Count(Fields.SIZES.get(at), perSize[at]));
                }
            }
            return new OpenWork(
                    stateCounts,
                    blocked,
                    sizeCounts,
                    unsized,
                    left,
                    timed > 0 ? minutes : null,
                    unestimated,
                    review);
        }
    }

    /**
     * Counts open work through a board's index, reading only the issues asked about: a story's, or
     * one issue's part in the board's counts, as {@link Counter} counts them over the whole board.
     */
    public static final class Indexed {

        private final Board board;

        private final BoardIndex index;

        private final Estimates estimates;

        private final Set<String> review;

        /**
         * Counts through a board's index.
         *
         * @param board the board
         * @param index its index
         * @param estimates the minutes' medians, read from a board with the same finished issues
         */
        public Indexed(final Board board, final BoardIndex index, final Estimates estimates) {
            this.board = board;
            this.index = index;
            this.estimates = estimates;
            this.review = reviewStates(board);
        }

        /**
         * An issue's minutes left, as {@link Counter#minutes()} tells them by its id: the last of
         * its issues that has any.
         *
         * @param id the issue's id
         * @return its minutes left, or null
         */
        public @Nullable Double minutes(final String id) {
            Double found = null;
            for (final Issue copy : index.issues(id)) {
                final Double own = estimates.left(copy);
                if (own != null) {
                    found = own;
                }
            }
            return found;
        }

        /**
         * What is open of one story, as {@link Counter#story(Story)} answers it.
         *
         * @param story the story, of the board
         * @return the story's open work, or null
         */
        public @Nullable OpenWork story(final Story story) {
            if (!story.issuesWhole() || story.issues().stream().anyMatch(this::twice)) {
                return null;
            }
            final Set<String> ids = new LinkedHashSet<>();
            final Deque<String> next = new ArrayDeque<>(story.issues());
            while (!next.isEmpty()) {
                final String id = next.pop();
                if (!index.issues(id).isEmpty() && ids.add(id)) {
                    index.children(id).forEach(child -> next.add(child.id()));
                }
            }
            final Tally tally = new Tally(board.workflow());
            for (final String id : ids) {
                tally(tally, index.issues(id).getLast(), 1);
            }
            return tally.open();
        }

        /**
         * Counts one issue of the board in or out of counts, as the board's counts hold it.
         *
         * @param tally the counts
         * @param issue the issue, of the board
         * @param sign 1 to count it in, -1 to take it out
         */
        public void tally(final Tally tally, final Issue issue, final int sign) {
            final boolean building = leftToBuild(board, review, issue);
            tally.add(
                    issue,
                    review.contains(issue.state()),
                    building,
                    building
                            && (issue.blockedBy().stream().anyMatch(this::holding)
                                    || issue.waitsOn().stream().anyMatch(Wait::holds)),
                    building ? minutes(issue.id()) : null,
                    sign);
        }

        /** Whether an issue of the id holds another back. */
        private boolean holding(final String id) {
            for (final Issue copy : index.issues(id)) {
                if (!WorkProposal.blockerDone(board, copy)) {
                    return true;
                }
            }
            return false;
        }

        /** Whether the id names two issues or two stories. */
        private boolean twice(final String id) {
            return index.issues(id).size() > 1 || index.storiesById(id).size() > 1;
        }
    }

    /**
     * The medians of a board's finished issues, read once, which tell each issue's minutes left as
     * {@link #minutesLeft(Board)} does, on any board of the same workflow, work and finished
     * issues.
     */
    public static final class Estimates {

        private final List<String> closed;

        private final Set<String> review;

        private final Map<String, Double> byRepository = new HashMap<>();

        private final Map<String, Double> bySize = new HashMap<>();

        /**
         * Reads the medians of a board's finished issues.
         *
         * @param board the board
         * @param review the review states, as {@link #reviewStates(Board)} answers
         */
        Estimates(final Board board, final Set<String> review) {
            this.closed = board.workflow().closed();
            this.review = review;
            final Map<String, List<Double>> repositorySamples = new HashMap<>();
            final Map<String, List<Double>> sizeSamples = new HashMap<>();
            for (final Issue issue : board.issues()) {
                if (sample(issue)) {
                    final Double taken = java.util.Objects.requireNonNull(issue.minutes());
                    final String size = java.util.Objects.requireNonNull(issue.size());
                    repositorySamples
                            .computeIfAbsent(
                                    issue.repository() + " " + size, key -> new ArrayList<>())
                            .add(taken);
                    sizeSamples.computeIfAbsent(size, key -> new ArrayList<>()).add(taken);
                }
            }
            repositorySamples.forEach((key, samples) -> byRepository.put(key, median(samples)));
            sizeSamples.forEach((key, samples) -> bySize.put(key, median(samples)));
        }

        /**
         * Whether an issue is one the medians are read from: finished, not rejected, sized and with
         * minutes taken.
         *
         * @param issue the issue
         * @return true for a sample
         */
        public boolean sample(final Issue issue) {
            final Double taken = issue.minutes();
            return taken != null
                    && taken > 0
                    && issue.size() != null
                    && closed.contains(issue.state())
                    && !REJECTED.equals(issue.state());
        }

        /**
         * An issue's minutes left.
         *
         * @param issue the issue
         * @return its minutes left, or null when it has none
         */
        public @Nullable Double left(final Issue issue) {
            if (closed.contains(issue.state()) || review.contains(issue.state())) {
                return null;
            }
            Double expected = issue.estimate();
            if (expected == null && issue.size() != null) {
                expected = byRepository.get(issue.repository() + " " + issue.size());
                if (expected == null) {
                    expected = bySize.get(issue.size());
                }
            }
            if (expected == null) {
                return null;
            }
            final double taken = issue.minutes() == null ? 0 : issue.minutes();
            return Math.max(0, expected - taken);
        }

        /** Each issue's minutes left that has any, by id, in the board's order. */
        Map<String, Double> all(final Board board) {
            final Map<String, Double> left = new LinkedHashMap<>();
            for (final Issue issue : board.issues()) {
                final Double own = left(issue);
                if (own != null) {
                    left.put(issue.id(), own);
                }
            }
            return left;
        }
    }

    /**
     * Each issue's minutes left that has any: what is expected of it less what it took so far,
     * never below zero, for an issue left to build only.
     *
     * <p>What is expected is its estimate; without one, the median minutes of the finished issues
     * of its size in its repository; without those, the median of the finished issues of its size
     * in every repository. An issue without a size and without an estimate has none, as has one
     * whose size is not measured.
     *
     * @param board the board
     * @return the minutes left by issue id
     */
    public static Map<String, Double> minutesLeft(final Board board) {
        return new Estimates(board, reviewStates(board)).all(board);
    }

    /**
     * The review state, alone or none: of the states a work rule's work ends in that are neither
     * working nor closed, the one latest in the workflow, as the window tells review too.
     *
     * @param board the board
     * @return the review state, or none
     */
    public static Set<String> reviewStates(final Board board) {
        final Set<String> ends = new HashSet<>();
        for (final WorkRule rule : board.work().rules().values()) {
            ends.add(rule.done());
        }
        ends.removeAll(board.work().rules().keySet());
        ends.removeAll(board.workflow().closed());
        String last = null;
        for (final String state : board.workflow().states()) {
            if (ends.contains(state)) {
                last = state;
            }
        }
        return last == null ? Set.of() : Set.of(last);
    }

    /**
     * Whether an issue is left to build: neither closed nor waiting for review.
     *
     * @param board the board
     * @param review the review states, as {@link #reviewStates(Board)} answers
     * @param issue the issue
     * @return true when work on it is left
     */
    public static boolean leftToBuild(
            final Board board, final Set<String> review, final Issue issue) {
        return !board.workflow().closed().contains(issue.state())
                && !review.contains(issue.state());
    }

    private static Double median(final List<Double> samples) {
        final List<Double> sorted = new ArrayList<>(samples);
        sorted.sort(Double::compare);
        final int middle = sorted.size() / 2;
        // Halved apart, so two of the largest figures never add up past a double.
        return sorted.size() % 2 == 1
                ? sorted.get(middle)
                : sorted.get(middle - 1) / 2 + sorted.get(middle) / 2;
    }
}
