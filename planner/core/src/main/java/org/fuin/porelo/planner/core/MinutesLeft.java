package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.WorkRule;
import org.jspecify.annotations.Nullable;

/**
 * Tells each issue's minutes left: what is expected of it less what it took so far, never below
 * zero, for an issue neither closed nor waiting for review.
 *
 * <p>What is expected is its estimate; without one, the median minutes of the finished issues of
 * its size in its repository; without those, the median of the finished issues of its size in every
 * repository. An issue without a size and without an estimate has none, as has one whose size is
 * not measured. The medians are read once and hold for any board of the same workflow and finished
 * issues.
 */
public final class MinutesLeft {

    private static final String REJECTED = "Rejected";

    private final List<String> closed;

    private final Set<String> review;

    private final Map<String, Double> byRepository = new HashMap<>();

    private final Map<String, Double> bySize = new HashMap<>();

    /**
     * Reads the medians of a board's finished issues.
     *
     * @param board the board
     */
    public MinutesLeft(final Board board) {
        this.closed = board.workflow().closed();
        this.review = reviewStates(board);
        final Map<String, List<Double>> repositorySamples = new HashMap<>();
        final Map<String, List<Double>> sizeSamples = new HashMap<>();
        for (final Issue issue : board.issues()) {
            if (sample(issue)) {
                final Double taken = java.util.Objects.requireNonNull(issue.minutes());
                final String size = java.util.Objects.requireNonNull(issue.size());
                repositorySamples
                        .computeIfAbsent(issue.repository() + " " + size, key -> new ArrayList<>())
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

    /**
     * The minutes left of each issue that has any, in the board's order.
     *
     * @param board a board with the same finished issues
     * @return the minutes left by issue id
     */
    public Map<String, Double> all(final Board board) {
        final Map<String, Double> left = new LinkedHashMap<>();
        for (final Issue issue : board.issues()) {
            final Double own = left(issue);
            if (own != null) {
                left.put(issue.id(), own);
            }
        }
        return left;
    }

    /**
     * An issue's minutes left by its id, as {@link #all(Board)} holds them: the last of the issues
     * of that id that has any.
     *
     * @param index a board's index
     * @param id the issue's id
     * @return its minutes left, or null
     */
    public @Nullable Double left(final BoardIndex index, final String id) {
        Double found = null;
        for (final Issue copy : index.issues(id)) {
            final Double own = left(copy);
            if (own != null) {
                found = own;
            }
        }
        return found;
    }

    /**
     * Each issue's minutes left that has any.
     *
     * @param board the board
     * @return the minutes left by issue id
     */
    public static Map<String, Double> of(final Board board) {
        return new MinutesLeft(board).all(board);
    }

    /**
     * The review state, alone or none: of the states a work rule's work ends in that are neither
     * working nor closed, the one latest in the workflow, as the window tells review too.
     *
     * @param board the board
     * @return the review state, or none
     */
    private static Set<String> reviewStates(final Board board) {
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
