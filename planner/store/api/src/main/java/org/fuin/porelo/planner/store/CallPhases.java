package org.fuin.porelo.planner.store;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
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
 * other thread, such as the one that loads a board, are not in it, only the wait for them. The
 * tracker summary gives the read and write parts' wall time and each operation's cumulative
 * duration, including overlapping calls on lent threads; it is detail of the parts, not another
 * part to add to them. It keeps code-chosen names and numbers alone, so its line holds no title,
 * text, token or address.
 */
public final class CallPhases {

    /** A part of a call's time. */
    public enum Part {
        /** Waiting for a lock another call holds. */
        LOCK("lock"),
        /** Waiting for the turn to ask the board's tracker. */
        TURN("board turn"),
        /** Waiting for a read of the board another thread makes. */
        BOARD("board wait"),
        /** Porelo's helper that lends the token. */
        TOKEN("token helper"),
        /** Git, asked for the project's files. */
        FILES("files helper"),
        /** Porelo's daemon. */
        PORELO("porelod"),
        /** Reading the tracker before the call's first write. */
        READS_BEFORE("reads before"),
        /** Writing to the tracker. */
        WRITES("writes"),
        /** Waiting for a turn to write. */
        PACE("pace"),
        /** Reading the tracker after the call's first write. */
        READS_AFTER("reads after");

        private final String name;

        Part(final String name) {
            this.name = name;
        }

        /**
         * Answers the part's name as a trace and a measure carry it.
         *
         * @return the name, its words joined by an underscore
         */
        public String key() {
            return name.replace(' ', '_');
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

    /** Further distinct operation names are folded into one other entry. */
    private static final int MOST_OPERATIONS = 16;

    /** What an operation is named by in the line; any other name is folded into the other entry. */
    private static final java.util.regex.Pattern OPERATION =
            java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");

    /** The entry further and unnamed operations are folded into. */
    private static final String OTHER = "other";

    private final LongSupplier nanos;
    private final Thread owner = Thread.currentThread();
    private final long started;
    private final Map<Part, Long> times = new EnumMap<>(Part.class);
    private final Map<Part, Integer> counts = new EnumMap<>(Part.class);
    private final Deque<Part> under = new ArrayDeque<>();
    private final Deque<Traces.Step> steps = new ArrayDeque<>();
    private final Map<String, Operation> operations = new LinkedHashMap<>();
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

    /**
     * Times one tracker operation, including a failure, on this call's monotonic clock.
     *
     * @param operation the code-chosen operation name, never anything from an item or an answer
     * @param work the tracker call, whose answer or failure passes on unchanged
     * @param <T> what the tracker answers
     * @return what the tracker answered
     */
    public static <T extends @Nullable Object> T tracker(
            final String operation, final Supplier<T> work) {
        final CallPhases phases = OPEN.get();
        if (phases == null) {
            return work.get();
        }
        final long start = phases.nanos.getAsLong();
        try {
            return work.get();
        } finally {
            requested(operation, phases.nanos.getAsLong() - start);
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
        ended(waited, Part.LOCK);
    }

    /**
     * Takes a wait for the board's turn that just ended on this thread out of what was under way.
     *
     * @param waited how long it was, in nanoseconds
     */
    static void hadTurn(final long waited) {
        ended(waited, Part.TURN);
    }

    private static void ended(final long waited, final Part part) {
        final CallPhases phases = OPEN.get();
        if (phases != null && Thread.currentThread() == phases.owner) {
            synchronized (phases) {
                phases.ended(part, waited);
            }
            Traces.took(part.key(), waited);
        }
    }

    /**
     * Counts a tracker request that just ended: a write, or a read before or after the call's first
     * write. A write on a thread beside the call's own counts, its time being the lanes'. Each
     * request is counted once, by {@link #tracker} or by {@link CallTimes#forge}, never by both: a
     * forge call made within a tracker operation would count twice.
     *
     * @param what the code-chosen operation, optionally after its client type's name and a point
     * @param took how long it took, in nanoseconds
     */
    static void requested(final String what, final long took) {
        final CallPhases phases = OPEN.get();
        if (phases == null) {
            return;
        }
        final String method = what.substring(what.lastIndexOf('.') + 1);
        synchronized (phases) {
            final String name =
                    OPERATION.matcher(method).matches()
                                    && !OTHER.equals(method)
                                    && (phases.operations.containsKey(method)
                                            || phases.operations.size() < MOST_OPERATIONS)
                            ? method
                            : OTHER;
            phases.operations.computeIfAbsent(name, key -> new Operation()).add(took);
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
            return Traces.carrying(task);
        }
        final Runnable traced = Traces.carrying(task);
        return () -> {
            final @Nullable CallPhases before = OPEN.get();
            OPEN.set(phases);
            phases.lanes(1);
            try {
                traced.run();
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
        final long trackerTime =
                times.getOrDefault(Part.READS_BEFORE, 0L)
                        + times.getOrDefault(Part.WRITES, 0L)
                        + times.getOrDefault(Part.READS_AFTER, 0L);
        long trackerCalls = 0;
        for (final Operation operation : operations.values()) {
            trackerCalls += operation.count;
        }
        line.append(", tracker ")
                .append(trackerCalls)
                .append(" calls ")
                .append(micros(trackerTime))
                .append(" us");
        if (!operations.isEmpty()) {
            line.append(" [");
            boolean first = true;
            for (final Map.Entry<String, Operation> entry : operations.entrySet()) {
                if (!first) {
                    line.append(", ");
                }
                final Operation operation = entry.getValue();
                line.append(entry.getKey())
                        .append(' ')
                        .append(operation.count)
                        .append(" calls ")
                        .append(micros(operation.nanos))
                        .append(" us");
                first = false;
            }
            line.append(']');
        }
        // Each part is cut to whole microseconds, so what they leave is never negative.
        return line.append(", own work ").append(whole - named).append(" us").toString();
    }

    /**
     * Answers how long each part took, once the phases have ended.
     *
     * @return the time in nanoseconds of each part the call had
     */
    public synchronized Map<Part, Long> times() {
        return Map.copyOf(times);
    }

    private static long micros(final long nanos) {
        return TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    /** A tracker operation's totals, guarded by its call's monitor. */
    private static final class Operation {

        private long count;
        private long nanos;

        private void add(final long took) {
            count++;
            nanos += Math.max(0, took);
        }
    }

    private synchronized void enter(final Part part) {
        settle();
        counts.merge(part, 1, Integer::sum);
        if (Thread.currentThread() == owner) {
            under.push(part);
            final Traces.Step step = Traces.begin(Traces.Kind.PART, part.key());
            step.says(Traces.Fact.PART, part.key());
            steps.push(step);
        } else if (part == Part.PACE) {
            pacing++;
        }
    }

    private synchronized void leave(final Part part) {
        settle();
        if (Thread.currentThread() == owner) {
            under.pop();
            steps.pop().close();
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
