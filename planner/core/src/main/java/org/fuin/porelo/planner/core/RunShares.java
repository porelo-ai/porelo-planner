package org.fuin.porelo.planner.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Shares what the last run of an ended task took among the issues it worked.
 *
 * <p>An issue the run's calls name gets the union of those calls' intervals within the run, scaled
 * down where parallel issues add up to more than the run lasted; the rest is split evenly among
 * every issue the task worked. Tokens are shared as the minutes are, since Porelo counts them for
 * the whole task alone.
 */
public final class RunShares {

    private RunShares() {}

    /**
     * One issue's share of a run.
     *
     * @param issue the issue's name as Porelo recorded it, in lower case
     * @param minutes its minutes, or null where the run's start is not known
     * @param from where its part of the run starts, 0 for the first issue
     * @param to where its part ends, 1 for the last issue
     */
    public record Share(String issue, @Nullable Double minutes, double from, double to) {}

    /**
     * The shares of a record's last run.
     *
     * <p>A record names the task's first start and its last end, with the pauses between its runs
     * in between, so a later run is measured from its own first call.
     *
     * @param record the record
     * @return the share of each issue, none while the task runs or where it names no issue
     */
    public static List<Share> of(final TaskRecord record) {
        final Instant ended = record.endedAt();
        if (ended == null) {
            return List.of();
        }
        final Set<String> issues = new LinkedHashSet<>();
        record.issues().forEach(issue -> issues.add(folded(issue)));
        final TaskRecord.Runs runs = record.runs();
        final int run = runs == null ? 1 : runs.count();
        final List<TaskRecord.Call> calls =
                record.calls().stream()
                        .filter(call -> run == 1 || Integer.valueOf(run).equals(call.run()))
                        .toList();
        calls.stream()
                .map(TaskRecord.Call::issue)
                .filter(java.util.Objects::nonNull)
                .forEach(issue -> issues.add(folded(issue)));
        if (issues.isEmpty()) {
            return List.of();
        }
        final Instant started =
                run == 1
                        ? record.startedAt()
                        : calls.stream()
                                .map(TaskRecord.Call::start)
                                .min(Comparator.naturalOrder())
                                .filter(start -> !start.isAfter(ended))
                                .orElse(null);
        return shares(issues, calls, started, ended);
    }

    private static List<Share> shares(
            final Set<String> issues,
            final List<TaskRecord.Call> calls,
            final @Nullable Instant started,
            final Instant ended) {
        final double total = started == null ? 0 : between(started, ended);
        final Map<String, Double> spans = new LinkedHashMap<>();
        if (started != null) {
            for (final String issue : issues) {
                final List<Instant[]> intervals = new ArrayList<>();
                for (final TaskRecord.Call call : calls) {
                    if (call.issue() != null && folded(call.issue()).equals(issue)) {
                        final Instant[] cut = within(call, started, ended);
                        if (cut != null) {
                            intervals.add(cut);
                        }
                    }
                }
                spans.put(issue, intervals.isEmpty() ? 0 : union(intervals));
            }
        }
        final double spanned = spans.values().stream().mapToDouble(Double::doubleValue).sum();
        // Parallel sub-agents may add up to more than the run lasted; it gives no more.
        final double scale = spanned > total ? total / spanned : 1;
        final double rest = Math.max(0, total - spanned * scale) / issues.size();
        final List<Share> shares = new ArrayList<>();
        double from = 0;
        int at = 0;
        for (final String issue : issues) {
            at++;
            final double minutes = spans.getOrDefault(issue, 0.0) * scale + rest;
            final double part = total > 0 ? minutes / total : 1.0 / issues.size();
            // The last one ends at 1 exactly, so no token is lost to the rounding of a sum.
            final double to = at == issues.size() ? 1 : Math.clamp(from + part, from, 1);
            shares.add(new Share(issue, started == null ? null : minutes, from, to));
            from = to;
        }
        return List.copyOf(shares);
    }

    /** A recorded name as it is compared: a tracker takes a mention in any case. */
    static String folded(final String issue) {
        return issue.toLowerCase(Locale.ROOT);
    }

    /** A call's interval cut to its run's, or null when it has no end or lies outside. */
    private static Instant @Nullable [] within(
            final TaskRecord.Call call, final Instant started, final Instant ended) {
        final Instant end = call.end();
        if (end == null) {
            return null;
        }
        final Instant from = call.start().isBefore(started) ? started : call.start();
        final Instant to = end.isAfter(ended) ? ended : end;
        return from.isBefore(to) ? new Instant[] {from, to} : null;
    }

    /** The minutes the intervals cover together, each moment once. */
    private static double union(final List<Instant[]> intervals) {
        intervals.sort(Comparator.comparing(interval -> interval[0]));
        double covered = 0;
        Instant from = intervals.getFirst()[0];
        Instant to = intervals.getFirst()[1];
        for (final Instant[] interval : intervals.subList(1, intervals.size())) {
            if (interval[0].isAfter(to)) {
                covered += between(from, to);
                from = interval[0];
                to = interval[1];
            } else if (interval[1].isAfter(to)) {
                to = interval[1];
            }
        }
        return covered + between(from, to);
    }

    private static double between(final Instant from, final Instant to) {
        final Duration duration = Duration.between(from, to);
        return duration.getSeconds() / 60.0 + duration.getNano() / 60e9;
    }
}
