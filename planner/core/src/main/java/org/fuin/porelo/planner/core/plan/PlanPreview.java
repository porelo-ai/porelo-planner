package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A plan as given inputs would place it, computed over a copy and never written: the plan with its
 * placements and forecasts, the groups that moved against the running plan, and its critical path.
 *
 * @param plan the plan as the inputs would place it, at the running plan's revision
 * @param moved the groups placed in both whose lane, start or end differs, in the preview's order
 * @param critical the groups the placements flag as on the critical path, in the order they end
 */
public record PlanPreview(Plan plan, List<Moved> moved, List<String> critical) {

    /** Keeps the lists. */
    public PlanPreview {
        moved = List.copyOf(moved);
        critical = List.copyOf(critical);
    }

    /**
     * A group the inputs move.
     *
     * @param group the group
     * @param from where the running plan places it
     * @param to where the inputs would place it
     */
    public record Moved(String group, Placement from, Placement to) {}

    /**
     * The preview of a plan placed as it runs and as the inputs would place it.
     *
     * @param running the plan as it runs, placed at the preview's time
     * @param previewed the plan as the inputs would place it
     * @return the preview
     */
    public static PlanPreview of(final Plan running, final Plan previewed) {
        return new PlanPreview(
                previewed,
                moved(running.placements(), previewed.placements()),
                critical(previewed.placements()));
    }

    /**
     * The groups placed in both whose lane, start or end differs, in the order of {@code after}.
     *
     * @param before the placements as they stand
     * @param after the placements as the inputs would give them
     * @return the groups moved
     */
    public static List<Moved> moved(final List<Placement> before, final List<Placement> after) {
        final Map<String, Placement> then = new LinkedHashMap<>();
        before.forEach(placement -> then.put(placement.group(), placement));
        final List<Moved> moved = new ArrayList<>();
        for (final Placement placement : after) {
            final @Nullable Placement was = then.get(placement.group());
            if (was != null
                    && (!was.lane().equals(placement.lane())
                            || !Objects.equals(was.start(), placement.start())
                            || !Objects.equals(was.end(), placement.end()))) {
                moved.add(new Moved(placement.group(), was, placement));
            }
        }
        return moved;
    }

    /**
     * The critical path as the placements flag it, in the order its groups end, the one ending last
     * at the end; the scheduler alone decides which groups lie on it.
     *
     * @param placements the placements
     * @return the path's groups, from the one ending first to the one ending last
     */
    public static List<String> critical(final List<Placement> placements) {
        return placements.stream()
                .filter(Placement::critical)
                .sorted(
                        Comparator.comparing(
                                        Placement::end,
                                        Comparator.nullsLast(Comparator.<Instant>naturalOrder()))
                                .thenComparingInt(Placement::order))
                .map(Placement::group)
                .toList();
    }
}
