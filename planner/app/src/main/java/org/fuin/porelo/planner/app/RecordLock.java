package org.fuin.porelo.planner.app;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The lock of one project's work record: whoever waits has it in the order of coming, as it is
 * handed on and never left for whoever is quickest, and a close ends every wait at once. The thread
 * that has it may take it again.
 */
final class RecordLock {

    /** Guards the fields below for a few instructions at a time, never while someone works. */
    private final ReentrantLock guard = new ReentrantLock();

    private final Deque<Waiter> waiting = new ArrayDeque<>();

    private @Nullable Thread owner;

    private int holds;

    private boolean closed;

    /** A thread that waits; its marks are guarded by the lock's guard. */
    private static final class Waiter {
        private final Thread thread;
        private final Condition told;
        private boolean given;
        private boolean refused;

        Waiter(final Thread thread, final Condition told) {
            this.thread = thread;
            this.told = told;
        }
    }

    /**
     * Takes the lock when it is free or this thread's own already, and waits for nobody.
     *
     * @return false when another thread has it, or when it was closed and is not this thread's own
     */
    boolean takeNow() {
        guard.lock();
        try {
            return own() || !closed && free();
        } finally {
            guard.unlock();
        }
    }

    /**
     * Takes the lock, waiting behind whoever asked before.
     *
     * @return false once the lock is closed and is not this thread's own
     * @throws InterruptedException when the thread is interrupted while it waits
     */
    boolean take() throws InterruptedException {
        guard.lockInterruptibly();
        try {
            if (own()) {
                return true;
            }
            if (closed) {
                return false;
            }
            return free() || waited(Long.MAX_VALUE);
        } finally {
            guard.unlock();
        }
    }

    /**
     * Refuses the lock from now on to everyone who waits and everyone who comes, but to a closer.
     */
    void close() {
        guard.lock();
        try {
            closed = true;
            for (final Waiter waiter : waiting) {
                waiter.refused = true;
                waiter.told.signal();
            }
            waiting.clear();
        } finally {
            guard.unlock();
        }
    }

    /**
     * Takes the lock for a close, also once it is closed.
     *
     * @param nanos the longest wait
     * @return false when whoever has it did not let go of it in that time
     * @throws InterruptedException when the thread is interrupted while it waits
     */
    boolean takeToClose(final long nanos) throws InterruptedException {
        guard.lockInterruptibly();
        try {
            return own() || free() || waited(nanos);
        } finally {
            guard.unlock();
        }
    }

    /** Lets go of the lock once, and hands it to the first who waits after the last time. */
    void release() {
        guard.lock();
        try {
            if (!mine()) {
                throw new IllegalMonitorStateException("The thread does not have the lock.");
            }
            holds--;
            if (holds == 0) {
                handOn();
            }
        } finally {
            guard.unlock();
        }
    }

    /** Whether this thread has the lock. */
    boolean heldByMe() {
        guard.lock();
        try {
            return mine();
        } finally {
            guard.unlock();
        }
    }

    /** Whether any thread has the lock. */
    boolean held() {
        guard.lock();
        try {
            return owner != null;
        } finally {
            guard.unlock();
        }
    }

    /** Whether the thread waits for the lock. */
    boolean awaitedBy(final Thread thread) {
        guard.lock();
        try {
            return waiting.stream().anyMatch(waiter -> waiter.thread == thread);
        } finally {
            guard.unlock();
        }
    }

    private boolean mine() {
        return owner == Thread.currentThread();
    }

    private boolean own() {
        if (!mine()) {
            return false;
        }
        holds++;
        return true;
    }

    private boolean free() {
        if (owner != null) {
            return false;
        }
        owner = Thread.currentThread();
        holds = 1;
        return true;
    }

    private void handOn() {
        final Waiter next = waiting.poll();
        if (next == null) {
            owner = null;
            return;
        }
        owner = next.thread;
        holds = 1;
        next.given = true;
        next.told.signal();
    }

    private boolean waited(final long nanos) throws InterruptedException {
        final Waiter waiter = new Waiter(Thread.currentThread(), guard.newCondition());
        waiting.add(waiter);
        long left = nanos;
        try {
            while (!waiter.given && !waiter.refused && left > 0) {
                left = waiter.told.awaitNanos(left);
            }
        } catch (final InterruptedException interrupted) {
            if (waiter.given) {
                // It was handed over right then; whoever comes next must not wait for this one.
                handOn();
            }
            throw interrupted;
        } finally {
            waiting.remove(waiter);
        }
        return waiter.given;
    }
}
