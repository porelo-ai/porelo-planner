package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * The minutes a repository's finished issues of one size took, read from the board alone: each task
 * adds what it took to the issues it worked, so the figures hold also where its record is gone. The
 * new tokens the issues spent are told by the same rule.
 */
public final class Velocity {

    private static final String REJECTED = "Rejected";

    /** The fewest finished issues of a size whose minutes stand for it. */
    public static final int LEAST = 5;

    private Velocity() {}

    /** Where a size's figures come from. */
    public enum Source {
        /** The repository's own finished issues of the size, at least {@value #LEAST}. */
        REPOSITORY,
        /** Every repository's of the size together, as the repository has too few. */
        PROJECT,
        /** Too few in the whole project: no figure. */
        NONE
    }

    /**
     * A size's figures in a repository or over the project.
     *
     * @param source where the median and the 80th percentile come from
     * @param own the repository's own samples of the size, or the project's for the project
     * @param project the project's samples of the size
     * @param median the median minutes, or null when the source is {@link Source#NONE}
     * @param p80 the 80th percentile, or null when the source is {@link Source#NONE}
     */
    public record Figures(
            Source source, int own, int project, @Nullable Double median, @Nullable Double p80) {}

    /**
     * Answers a size's median and 80th percentile: the repository's own when it has at least
     * {@value #LEAST} samples of it, else the project's when the project has that many, else none.
     *
     * @param samples the sorted samples by repository, then size, as {@link #samples} answers them
     * @param repository the repository, or null for the project's own figures
     * @param size the size
     * @return the figures, with the counts behind them
     */
    public static Figures figures(
            final Map<String, Map<String, List<Double>>> samples,
            final @Nullable String repository,
            final String size) {
        final List<Double> pooled = new ArrayList<>();
        samples.values().forEach(sizes -> pooled.addAll(sizes.getOrDefault(size, List.of())));
        pooled.sort(Comparator.naturalOrder());
        final List<Double> own =
                repository == null
                        ? pooled
                        : samples.getOrDefault(repository, Map.of()).getOrDefault(size, List.of());
        if (repository != null && own.size() >= LEAST) {
            return new Figures(Source.REPOSITORY, own.size(), pooled.size(), median(own), p80(own));
        }
        if (pooled.size() >= LEAST) {
            return new Figures(
                    Source.PROJECT, own.size(), pooled.size(), median(pooled), p80(pooled));
        }
        return new Figures(Source.NONE, own.size(), pooled.size(), null, null);
    }

    /**
     * Groups the minutes each finished, not rejected issue with a size took by repository and size,
     * each list sorted. An issue without minutes above 0 measured nothing and gives no sample.
     *
     * @param board the board with the issues and their minutes
     * @return the sorted samples by repository, then size, in the board's order of first sight
     */
    public static Map<String, Map<String, List<Double>>> samples(final Board board) {
        return samples(board, Issue::minutes);
    }

    /**
     * Groups the new tokens each finished, not rejected issue with a size spent, as {@link
     * #samples(Board)} groups the minutes. An issue whose tokens are unknown gives no sample.
     *
     * @param board the board with the issues and their tokens
     * @return the sorted samples by repository, then size, in the board's order of first sight
     */
    public static Map<String, Map<String, List<Double>>> tokens(final Board board) {
        return samples(board, Issue::tokens);
    }

    private static Map<String, Map<String, List<Double>>> samples(
            final Board board, final Function<Issue, @Nullable Double> figure) {
        final Map<String, Map<String, List<Double>>> samples = new LinkedHashMap<>();
        for (final Issue issue : board.issues()) {
            final Double taken = figure.apply(issue);
            final String size = issue.size();
            if (taken != null
                    && taken > 0
                    && size != null
                    && finished(board.workflow(), issue.state())) {
                samples.computeIfAbsent(issue.repository(), key -> new LinkedHashMap<>())
                        .computeIfAbsent(size, key -> new ArrayList<>())
                        .add(taken);
            }
        }
        samples.values()
                .forEach(
                        sizes ->
                                sizes.values()
                                        .forEach(list -> list.sort(Comparator.naturalOrder())));
        return samples;
    }

    /**
     * The median of sorted samples, the mean of the two middle ones for an even count.
     *
     * @param sorted the samples, ascending and not empty
     * @return the median
     */
    public static double median(final List<Double> sorted) {
        final int middle = sorted.size() / 2;
        return sorted.size() % 2 == 1
                ? sorted.get(middle)
                : sorted.get(middle - 1) / 2 + sorted.get(middle) / 2;
    }

    /**
     * The 80th percentile of sorted samples by the nearest rank: the {@code ceil(0.8 * n)}-th one.
     *
     * @param sorted the samples, ascending and not empty
     * @return the 80th percentile
     */
    public static double p80(final List<Double> sorted) {
        return sorted.get((4 * sorted.size() + 4) / 5 - 1);
    }

    /**
     * Whether an issue's minutes count: it is finished, not rejected, sized and has minutes taken.
     *
     * @param workflow the workflow that says which states are closed
     * @param issue the issue
     * @return true for a sample
     */
    static boolean measured(final Workflow workflow, final Issue issue) {
        final Double taken = issue.minutes();
        return taken != null
                && taken > 0
                && issue.size() != null
                && finished(workflow, issue.state());
    }

    /** Whether a state ended the work with a result. */
    private static boolean finished(final Workflow workflow, final String state) {
        return workflow.closed().contains(state) && !REJECTED.equals(state);
    }
}
