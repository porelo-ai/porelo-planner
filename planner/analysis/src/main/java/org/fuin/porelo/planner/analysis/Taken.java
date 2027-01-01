package org.fuin.porelo.planner.analysis;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What the project's finished issues took, which an estimate is made on.
 *
 * @param sizes what the finished issues of each size took, by repository, in the sizes' order; a
 *     size nothing is measured of may be left out
 * @param nearest the finished issue most like an issue, by that issue's id; none where no finished
 *     issue is like it
 */
public record Taken(Map<String, List<Size>> sizes, Map<String, Nearest> nearest) {

    /** Keeps the maps as they are. */
    public Taken {
        sizes = Map.copyOf(sizes);
        nearest = Map.copyOf(nearest);
    }

    /**
     * What the finished issues of a size took.
     *
     * @param size the size
     * @param minutes their minutes, or null where too few are measured
     * @param tokens their new tokens, or null where too few are measured
     */
    public record Size(String size, @Nullable Figures minutes, @Nullable Figures tokens) {}

    /**
     * The middle and the upper end of what was measured.
     *
     * @param own whether they come from the repository's own issues, rather than the whole
     *     project's
     * @param issues from how many issues
     * @param median the median
     * @param p80 the 80th percentile
     */
    public record Figures(boolean own, int issues, double median, double p80) {}

    /**
     * A finished issue an estimate can be held against.
     *
     * @param id its id
     * @param title its title
     * @param size its size, or null
     * @param minutes the minutes it took, or null where unknown
     * @param tokens the new tokens it spent, or null where unknown
     */
    public record Nearest(
            String id,
            String title,
            @Nullable String size,
            @Nullable Double minutes,
            @Nullable Double tokens) {}
}
