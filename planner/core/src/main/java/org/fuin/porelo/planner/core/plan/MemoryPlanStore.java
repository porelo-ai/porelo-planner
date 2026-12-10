package org.fuin.porelo.planner.core.plan;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * A plan's files in memory, for the mock mode and the tests, with the checks of the store on disk:
 * lines follow one another without a gap, each at most {@link #MOST_EVENT} bytes, a plan at most
 * {@link #MOST_PLAN} bytes, and nothing above {@code taken} is dropped. Its age is not judged, as
 * nothing in memory outlives the planner.
 */
public final class MemoryPlanStore implements PlanStore {

    private final List<Line> lines = new ArrayList<>();
    private byte @Nullable [] plan;
    private long oldest;
    private long bytes;
    private long last;

    @Override
    public synchronized Opened open() {
        final byte[] kept = plan;
        return new Opened(kept == null ? null : kept.clone(), oldest, last());
    }

    @Override
    public synchronized void append(final List<Line> appended) {
        long expected = last() + 1;
        for (final Line line : appended) {
            if (line.revision() != expected) {
                throw new IllegalArgumentException(
                        "The revision " + line.revision() + " does not follow " + (expected - 1));
            }
            if (size(line) > MOST_EVENT) {
                throw new IllegalArgumentException(
                        "An event's line is over " + MOST_EVENT + " bytes");
            }
            expected++;
        }
        for (final Line line : appended) {
            if (lines.isEmpty()) {
                oldest = line.revision();
            }
            lines.add(line);
            bytes += size(line);
            last = line.revision();
        }
    }

    @Override
    public synchronized void replacePlan(final byte[] replaced) {
        if (replaced.length > MOST_PLAN) {
            throw new Unavailable("The plan's file would be over " + MOST_PLAN + " bytes");
        }
        plan = replaced.clone();
    }

    @Override
    public synchronized Page read(final long since, final int most) {
        if (!lines.isEmpty() && since < oldest) {
            throw new Gone(oldest);
        }
        final List<Line> page = new ArrayList<>();
        int taken = 0;
        for (final Line line : lines) {
            if (line.revision() < since) {
                continue;
            }
            if (!page.isEmpty() && taken + size(line) > most) {
                return new Page(page, line.revision());
            }
            page.add(line);
            taken += size(line);
        }
        return new Page(page, null);
    }

    @Override
    public synchronized long drop(final long taken, final Instant now, final Retention retention) {
        while (!lines.isEmpty()
                && lines.get(0).revision() <= taken
                && (lines.size() > retention.entries() || bytes > retention.bytes())) {
            bytes -= size(lines.remove(0));
        }
        oldest = lines.isEmpty() ? 0 : lines.get(0).revision();
        return oldest;
    }

    private long last() {
        return last;
    }

    private static int size(final Line line) {
        return line.line().getBytes(StandardCharsets.UTF_8).length;
    }
}
