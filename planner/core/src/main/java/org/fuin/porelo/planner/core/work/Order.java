package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The work call saves its offers without entering work or changing the revision.
 *
 * @param revision the board's revision
 * @param tasks the offers
 * @param analysis the analysis the Start made in place of offers, or null for a stage's work
 */
public record Order(String revision, List<Offered> tasks, @Nullable String analysis) {
    /** Keeps the returned offer set immutable. */
    public Order {
        tasks = List.copyOf(tasks);
    }

    /**
     * The offers of a stage's work.
     *
     * @param revision the board's revision
     * @param tasks the offers
     */
    public Order(final String revision, final List<Offered> tasks) {
        this(revision, tasks, null);
    }
}
