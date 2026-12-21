package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Counts the changes of any plan of any project on this computer, and wakes the streams that follow
 * them: a plan's event written, or a mock plan changed. It holds no plan; a reader lists the plans
 * again.
 */
public final class PlanChanges implements AutoCloseable {

    /** The longest single wait, so a wait of any length is counted without overflow. */
    private static final Duration LONGEST = Duration.ofDays(1);

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();

    /** The number of the last change; it only grows. Guarded by the lock. */
    private long number;

    /** Set once the planner stops: every stream ends. Guarded by the lock. */
    private boolean closed;

    /** Tells of a change of a plan; it never waits for a stream. */
    public void told() {
        lock.lock();
        try {
            number++;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The number of the last change.
     *
     * @return the number
     */
    public long number() {
        lock.lock();
        try {
            return number;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until a change after {@code seen}, the planner's stop, or {@code within} passes; a wait
     * longer than a day ends after a day.
     *
     * @param seen the number of the last change the caller told
     * @param within the longest wait
     * @return the number of the last change, {@code seen} where none came
     * @throws InterruptedException when the wait is stopped
     */
    public long await(final long seen, final Duration within) throws InterruptedException {
        long left = (within.compareTo(LONGEST) > 0 ? LONGEST : within).toNanos();
        lock.lock();
        try {
            while (!closed && number == seen && left > 0) {
                left = changed.awaitNanos(left);
            }
            return number;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether the planner stopped, after which every stream ends.
     *
     * @return true once closed
     */
    public boolean closed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    /** Ends every stream, as the planner stops. */
    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
