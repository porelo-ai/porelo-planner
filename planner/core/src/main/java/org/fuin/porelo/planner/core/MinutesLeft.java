package org.fuin.porelo.planner.core;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * Tells each issue's minutes left: what is expected of it less what it took so far, never below
 * zero, for an issue neither closed nor waiting for review.
 *
 * <p>What is expected is its estimate; without one, the median {@link Velocity} gives its size in
 * its repository, from the repository's own finished issues or the project's; without that, the
 * minutes the project's seed gives the size. An issue without a size and without an estimate has
 * none, as has one whose size is neither measured nor seeded. The medians are read once and hold
 * for any board of the same workflow and finished issues.
 */
public final class MinutesLeft {

    private final Workflow workflow;

    /** What a size takes in a repository that has measured any size, by repository, then size. */
    private final Map<String, Map<String, Double>> byRepository = new HashMap<>();

    /** What a size takes in every other repository. */
    private final Map<String, Double> bySize;

    /**
     * Reads the medians of a board's finished issues.
     *
     * @param board the board
     */
    public MinutesLeft(final Board board) {
        this.workflow = board.workflow();
        final Map<String, Map<String, List<Double>>> samples = Velocity.samples(board);
        final Map<String, Double> seed = board.workflow().seed();
        this.bySize = expected(samples, null, seed);
        for (final String repository : samples.keySet()) {
            byRepository.put(repository, expected(samples, repository, seed));
        }
    }

    /** The minutes expected of each size: its measured median, else the seed's. */
    private static Map<String, Double> expected(
            final Map<String, Map<String, List<Double>>> samples,
            final @Nullable String repository,
            final Map<String, Double> seed) {
        final Map<String, Double> expected = new HashMap<>(seed);
        samples.values().stream()
                .flatMap(sizes -> sizes.keySet().stream())
                .distinct()
                .forEach(
                        size -> {
                            final Double median =
                                    Velocity.figures(samples, repository, size).median();
                            if (median != null) {
                                expected.put(size, median);
                            }
                        });
        return expected;
    }

    /**
     * Whether an issue is one the medians are read from: finished, not rejected, sized and with
     * minutes taken.
     *
     * @param issue the issue
     * @return true for a sample
     */
    public boolean sample(final Issue issue) {
        return Velocity.measured(workflow, issue);
    }

    /**
     * An issue's minutes left.
     *
     * @param issue the issue
     * @return its minutes left, or null when it has none
     */
    public @Nullable Double left(final Issue issue) {
        if (workflow.closed().contains(issue.state()) || issue.state().equals(workflow.review())) {
            return null;
        }
        Double expected = issue.estimate();
        if (expected == null && issue.size() != null) {
            expected = byRepository.getOrDefault(issue.repository(), bySize).get(issue.size());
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
}
