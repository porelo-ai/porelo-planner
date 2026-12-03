package org.fuin.porelo.planner.store;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * One value of a source, held in memory for at most a bound counted from the start of the ask that
 * gave it, such as the person's token for a forge or a project's files.
 *
 * <p>The source is asked by one caller at a time. An ask begun before a {@link #drop()} answers its
 * own caller but holds nothing, so a value from before the drop never comes back. Its text form
 * names no value.
 *
 * @param <T> the value's type
 */
public final class AgedHold<T extends Object> {

    private final Supplier<T> source;

    private final Duration bound;

    private final LongSupplier nanos;

    /** Held while the source is asked; never by a drop, which waits for no ask. */
    private final ReentrantLock asking = new ReentrantLock();

    private final Object state = new Object();

    private @Nullable Held<T> held;

    private long drops;

    /** Whether the value was taken since the last ask began. */
    private boolean used;

    private boolean closed;

    /**
     * Makes a hold of nothing yet.
     *
     * @param source gives the value
     * @param bound how old a value held may be
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    public AgedHold(final Supplier<T> source, final Duration bound, final LongSupplier nanos) {
        this.source = source;
        this.bound = bound;
        this.nanos = nanos;
    }

    /**
     * Takes the value held, for a save.
     *
     * @return the value, or null when none is held or it is older than the bound
     */
    public @Nullable T current() {
        synchronized (state) {
            final Held<T> known = standing();
            if (known == null) {
                return null;
            }
            used = true;
            return known.value();
        }
    }

    /**
     * Asks the source, whatever is held, and holds its answer unless a drop came meanwhile; an ask
     * that fails leaves what is held.
     *
     * @return the source's answer
     */
    public T ask() {
        asking.lock();
        try {
            final long before;
            final long begun;
            synchronized (state) {
                before = drops;
                begun = nanos.getAsLong();
                used = false;
            }
            final T value = source.get();
            synchronized (state) {
                if (!closed && drops == before) {
                    held = new Held<>(value, begun);
                }
            }
            return value;
        } finally {
            asking.unlock();
        }
    }

    /** Forgets the value held, and keeps the answer of an ask under way from being held. */
    public void drop() {
        synchronized (state) {
            drops++;
            held = null;
            used = false;
        }
    }

    /** Drops the value; from now on every ask reaches the source and holds nothing. */
    public void close() {
        synchronized (state) {
            // Once, so a call's own value stands after the closing.
            if (!closed) {
                closed = true;
                drop();
            }
        }
    }

    /**
     * Tells how often the value was dropped, so a value kept elsewhere is told from one of before.
     *
     * @return the count
     */
    public long drops() {
        synchronized (state) {
            return drops;
        }
    }

    /**
     * Tells when the value is asked anew beside the saves: at two thirds of the bound, and only if
     * it was taken since its last ask, so an idle project asks nobody.
     *
     * @return the time left, zero when it is due, or null when there is nothing to ask for
     */
    public @Nullable Duration refreshIn() {
        synchronized (state) {
            final Held<T> known = standing();
            if (known == null || !used) {
                return null;
            }
            final Duration due = bound.multipliedBy(2).dividedBy(3);
            final Duration left = due.minusNanos(nanos.getAsLong() - known.begun());
            return left.isNegative() ? Duration.ZERO : left;
        }
    }

    /** Asks the source anew if that is due, once for callers that come together. */
    public void refresh() {
        asking.lock();
        try {
            final Duration left = refreshIn();
            if (left != null && left.isZero()) {
                ask();
            }
        } finally {
            asking.unlock();
        }
    }

    private @Nullable Held<T> standing() {
        final Held<T> known = held;
        if (known != null && nanos.getAsLong() - known.begun() > bound.toNanos()) {
            held = null;
            return null;
        }
        return known;
    }

    /** Names no value, which may be a token. */
    @Override
    public String toString() {
        return "AgedHold[bound=" + bound + "]";
    }

    /** A value and when the ask that gave it began. */
    private record Held<T>(T value, long begun) {

        /** Names no value, which may be a token. */
        @Override
        public String toString() {
            return "Held[begun=" + begun + "]";
        }
    }
}
