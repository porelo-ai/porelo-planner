package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An issue's work that one task built and that landed, as the plan's log keeps it: an issue built
 * and reworked by two tasks has two.
 *
 * @param group the key of the issue's group, as its placement named it while it was at work
 * @param issue the built issue's own id
 * @param offer the offer the task was started for
 * @param repository the repository the task worked in
 * @param start when the task started
 * @param end when the task ended, after its start
 */
public record Done(
        String group, String issue, String offer, String repository, Instant start, Instant end) {

    /**
     * Done work on its row of the chart.
     *
     * @param done the work
     * @param lane the lane of the repository its task worked in
     * @param subLane the sub-agent's row, or null for the agent's own
     */
    public record Row(Done done, String lane, @Nullable String subLane) {}

    private record Span(Instant start, Instant end) {

        boolean meets(final Instant from, final Instant to) {
            return start.isBefore(to) && from.isBefore(end);
        }
    }

    /**
     * A plan's done work on the rows of its lanes, in the order it started. The groups at work keep
     * their rows; each done one takes the first row free over its time, the agent's own first.
     *
     * @param plan the plan
     * @return the rows
     */
    public static List<Row> rows(final Plan plan) {
        final Map<String, List<Span>> taken = new HashMap<>();
        for (final Placement placed : plan.placements()) {
            final @Nullable Instant start = placed.start();
            final @Nullable Instant end = placed.end();
            if (start != null
                    && end != null
                    && placed.reason().code().equals(PlanReasons.AT_WORK.code())) {
                taken.computeIfAbsent(row(placed.lane(), placed.subLane()), k -> new ArrayList<>())
                        .add(new Span(start, end));
            }
        }
        final List<Row> rows = new ArrayList<>();
        for (final Done done :
                plan.done().stream()
                        .sorted(
                                Comparator.comparing(Done::start)
                                        .thenComparing(Done::end)
                                        .thenComparing(Done::issue))
                        .toList()) {
            final String lane = plan.bounds().laneOf(done.repository());
            int at = 0;
            while (taken.getOrDefault(row(lane, subLane(at)), List.of()).stream()
                    .anyMatch(span -> span.meets(done.start(), done.end()))) {
                at++;
            }
            taken.computeIfAbsent(row(lane, subLane(at)), k -> new ArrayList<>())
                    .add(new Span(done.start(), done.end()));
            rows.add(new Row(done, lane, subLane(at)));
        }
        return rows;
    }

    private static @Nullable String subLane(final int row) {
        return row == 0 ? null : Placement.SUB_AGENT + row;
    }

    private static String row(final String lane, final @Nullable String subLane) {
        return lane + "\n" + (subLane == null ? "" : subLane);
    }
}
