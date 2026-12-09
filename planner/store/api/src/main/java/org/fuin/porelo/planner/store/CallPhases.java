package org.fuin.porelo.planner.store;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Where the whole time of one HTTP call went: each moment counts for exactly one {@link Part}, the
 * innermost under way, and whatever none covers is the planner's own work, so the parts add up to
 * the call's time.
 *
 * <p>The call's own thread opens it; what runs on another thread for the call, through {@link
 * #carrying(Runnable)}, counts its requests and its waits of the write pace. The requests of any
 * other thread, such as the one that loads a board, are not in it, only the wait for them. It keeps
 * numbers alone, so its line holds no title, text, token or address.
 */
public final class CallPhases {

    /** A part of a call's time. */
    public enum Part {
        /** Waiting for a lock another call holds. */
        LOCK("lock"),
        /** Waiting for a read of the board another thread makes. */
        BOARD("board wait"),
        /** Porelo's helper that lends the token. */
        TOKEN("token helper"),
        /** Git, asked for the project's files. */
        FILES("files helper"),
        /** Porelo's daemon. */
        PORELO("porelod"),
        /** Reading GitHub before the call's first write. */
        READS_BEFORE("reads before"),
        /** Writing to GitHub. */
        WRITES("writes"),
        /** Waiting for a turn to write. */
        PACE("pace"),
        /** Reading GitHub after the call's first write. */
        READS_AFTER("reads after");

        private final String name;

        Part(final String name) {
            this.name = name;
        }
    }

    /** How the methods of a forge client or of an issues service that write begin. */
    private static final List<String> WRITING =
            List.of(
                    "add",
                    "boardWrite",
                    "changeItems",
                    "close",
                    "comment",
                    "create",
                    "delete",
                    "edit",
                    "execute",
                    "remove",
                    "reopen",
                    "reprioritize",
                    "set",
                    "update");

    private static final ThreadLocal<@Nullable CallPhases> OPEN = new ThreadLocal<>();

    private final LongSupplier nanos;
    private final Thread owner = Thread.currentThread();
    private final long started;
    private final Map<Part, Long> times = new EnumMap<>(Part.class);
    private final Map<Part, Integer> counts = new EnumMap<>(Part.class);
    private final Deque<Part> under = new ArrayDeque<>();
    private long settled;
    private int lanes;
    private int pacing;
    private boolean wrote;

    private CallPhases(final LongSupplier nanos) {
        this.nanos = nanos;
        this.started = nanos.getAsLong();
        this.settled = started;
    }

    /**
     * Opens the phases of a call on this thread.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     * @return the phases, which the caller ends with {@link #end()}
     */
    public static CallPhases open(final LongSupplier nanos) {
        final CallPhases phases = new CallPhases(nanos);
        OPEN.set(phases);
        return phases;
    }

    /**
     * Runs work as one part of the call open on this thread; the work's failure passes on.
     *
     * @param part the part
     * @param work the work
     * @param <T> what it answers
     * @return what it answered
     */
    public static <T extends @Nullable Object> T during(final Part part, final Supplier<T> work) {
        try (Span under = begin(part)) {
            return work.get();
        }
    }

    /** A part under way, ended by closing it. */
    public interface Span extends AutoCloseable {

        @Override
        void close();
    }

    /**
     * Begins one part of the call open on this thread; for work that throws what {@link #during}
     * cannot pass on.
     *
     * @param part the part
     * @return the part under way, closed on this thread when it ends
     */
    public static Span begin(final Part part) {
        final CallPhases phases = OPEN.get();
        if (phases == null) {
            return () -> {};
        }
        phases.enter(part);
        return () -> phases.leave(part);
    }

    /**
     * Takes a wait for a lock that just ended on this thread out of what was under way.
     *
     * @param waited how long it was, in nanoseconds
     */
    static void locked(final long waited) {
        final CallPhases phases = OPEN.get();
        if (phases != null && Thread.currentThread() == phases.owner) {
            synchronized (phases) {
                phases.ended(Part.LOCK, waited);
            }
        }
    }

    /**
     * Counts a request to GitHub that just ended: a write, or a read before or after the call's
     * first write. A write on a thread beside the call's own counts, its time being the lanes'.
     *
     * @param what the forge client's method, after its type's name and a point
     * @param took how long it took, in nanoseconds
     */
    static void requested(final String what, final long took) {
        final CallPhases phases = OPEN.get();
        if (phases == null) {
            return;
        }
        final String method = what.substring(what.lastIndexOf('.') + 1);
        synchronized (phases) {
            final Part part;
            if (WRITING.stream().anyMatch(method::startsWith)) {
                phases.wrote = true;
                part = Part.WRITES;
            } else {
                part = phases.wrote ? Part.READS_AFTER : Part.READS_BEFORE;
            }
            if (Thread.currentThread() == phases.owner) {
                phases.ended(part, took);
            } else {
                phases.counts.merge(part, 1, Integer::sum);
            }
        }
    }

    /**
     * Makes a task another thread runs for this thread's call count for it.
     *
     * @param task the task
     * @return the task to run there
     */
    static Runnable carrying(final Runnable task) {
        final CallPhases phases = OPEN.get();
        if (phases == null) {
            return task;
        }
        return () -> {
            final @Nullable CallPhases before = OPEN.get();
            OPEN.set(phases);
            phases.lanes(1);
            try {
                task.run();
            } finally {
                phases.lanes(-1);
                if (before == null) {
                    OPEN.remove();
                } else {
                    OPEN.set(before);
                }
            }
        };
    }

    /**
     * Ends the call's phases and answers their line, every time in microseconds, so the parts and
     * the planner's own work add up to the whole exactly.
     *
     * @return the line's numbers
     */
    public synchronized String end() {
        if (OPEN.get() == this) {
            OPEN.remove();
        }
        settle();
        final long whole = micros(settled - started);
        final StringBuilder line = new StringBuilder("took ").append(whole).append(" us");
        long named = 0;
        for (final Part part : Part.values()) {
            final long time = micros(times.getOrDefault(part, 0L));
            named += time;
            line.append(
                    String.format(
                            Locale.ROOT,
                            ", %s %d in %d us",
                            part.name,
                            counts.getOrDefault(part, 0),
                            time));
        }
        // Each part is cut to whole microseconds, so what they leave is never negative.
        return line.append(", own work ").append(whole - named).append(" us").toString();
    }

    private static long micros(final long nanos) {
        return TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private synchronized void enter(final Part part) {
        settle();
        counts.merge(part, 1, Integer::sum);
        if (Thread.currentThread() == owner) {
            under.push(part);
        } else if (part == Part.PACE) {
            pacing++;
        }
    }

    private synchronized void leave(final Part part) {
        settle();
        if (Thread.currentThread() == owner) {
            under.pop();
        } else if (part == Part.PACE) {
            pacing--;
        }
    }

    private synchronized void lanes(final int change) {
        settle();
        lanes += change;
    }

    /** Counts a part that just ended, never longer than what is not settled yet. */
    private void ended(final Part part, final long took) {
        final long now = nanos.getAsLong();
        final long time = Math.max(0, Math.min(took, now - settled));
        settleUntil(now - time);
        times.merge(part, time, Long::sum);
        settled = now;
        counts.merge(part, 1, Integer::sum);
    }

    private void settle() {
        settleUntil(nanos.getAsLong());
    }

    /** Gives the time since the last change to what was under way. */
    private void settleUntil(final long now) {
        final long time = Math.max(0, now - settled);
        final Part top = under.peek();
        if (top != null) {
            times.merge(top, time, Long::sum);
        } else if (lanes > 0) {
            // Lanes side by side wait for the pace only while none of them does anything else.
            times.merge(pacing == lanes ? Part.PACE : Part.WRITES, time, Long::sum);
        }
        settled = Math.max(settled, now);
    }
}
