package org.fuin.porelo.planner.store.files;

import org.fuin.porelo.planner.store.CallTimes;

/** Lets one refresh or save of a project touch its clones at a time, across processes too. */
@FunctionalInterface
public interface ProjectLock {

    /** What a wait for this lock is named by in a call's times. */
    String FILES = "the project's files";

    /**
     * Waits for the project and holds it.
     *
     * @return the hold, released when closed
     */
    Held acquire();

    /**
     * Waits for the project at most a while and holds it.
     *
     * @param most how long to wait at most
     * @return the hold, or empty when the project stayed held that long
     */
    default java.util.Optional<Held> acquire(final java.time.Duration most) {
        return java.util.Optional.of(acquire());
    }

    /**
     * Waits for the project as {@link #acquire()} does; a wait there was counts as a lock's in the
     * times of the call open on this thread.
     *
     * @return the hold, released when closed
     */
    default Held acquireTimed() {
        final java.util.Optional<Held> free = acquire(java.time.Duration.ZERO);
        if (free.isPresent()) {
            return free.get();
        }
        final long started = System.nanoTime();
        try {
            return acquire();
        } finally {
            CallTimes.waited(FILES, System.nanoTime() - started);
        }
    }

    /**
     * Waits for the project as {@link #acquire(java.time.Duration)} does; a wait there was, also
     * one that ended without the project, counts as a lock's in the times of the call open on this
     * thread.
     *
     * @param most how long to wait at most
     * @return the hold, or empty when the project stayed held that long
     */
    default java.util.Optional<Held> acquireTimed(final java.time.Duration most) {
        final java.util.Optional<Held> free = acquire(java.time.Duration.ZERO);
        if (free.isPresent()) {
            return free;
        }
        final long started = System.nanoTime();
        try {
            return acquire(most);
        } finally {
            CallTimes.waited(FILES, System.nanoTime() - started);
        }
    }

    /**
     * Says who holds the project now, for a message to the person while a wait goes on.
     *
     * @return the holder in words, never a path, or empty when the lock cannot tell
     */
    default java.util.Optional<String> holder() {
        return java.util.Optional.empty();
    }

    /** A held project. */
    interface Held extends AutoCloseable {
        @Override
        void close();
    }
}
