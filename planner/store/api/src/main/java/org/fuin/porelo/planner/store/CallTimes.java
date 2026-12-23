package org.fuin.porelo.planner.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Where the time of one call to the planner went: the waits for its locks, the phases of a write
 * and each call to the forge with its answer's status and duration, said in one line when it ends.
 *
 * <p>A call opens it on its own thread; whatever the call runs on that thread, or on a thread it
 * hands a task to through {@link #carrying(Runnable)}, adds to it, and code run outside any call
 * adds nothing. Only names the code chooses and numbers are kept, so the line holds no token, no
 * item text and no local path.
 */
public final class CallTimes {

    private static final ThreadLocal<@Nullable CallTimes> OPEN = new ThreadLocal<>();

    /** What this thread waited for before its call opened, taken by the next one opened. */
    private static final ThreadLocal<List<Before>> BEFORE = ThreadLocal.withInitial(ArrayList::new);

    /** One wait before a call opened. */
    private record Before(String lock, long nanos) {}

    /** The parts of one line beyond which further forge calls are only counted. */
    static final int MOST_CALLS = 40;

    private final String call;
    private final LongSupplier nanos;
    private final long started;
    private final List<String> locks = new ArrayList<>();
    private final List<String> phases = new ArrayList<>();
    private final List<String> calls = new ArrayList<>();
    private int callsLeftOut;
    private boolean forge;
    private boolean phased;

    private CallTimes(final String call, final LongSupplier nanos, final long before) {
        this.call = call;
        this.nanos = nanos;
        this.started = nanos.getAsLong() - before;
    }

    /**
     * Opens the times of a call on this thread, or answers null when one is open already, so a call
     * made inside another adds to the outer one.
     *
     * @param call what the call is, a name the code chose
     * @return the times opened, which the caller ends with {@link #end()}, or null
     */
    public static @Nullable CallTimes open(final String call) {
        return open(call, System::nanoTime);
    }

    /**
     * Opens the times as {@link #open(String)} does, on the clock given.
     *
     * @param call what the call is, a name the code chose
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     * @return the times opened, which the caller ends with {@link #end()}, or null
     */
    public static @Nullable CallTimes open(final String call, final LongSupplier nanos) {
        if (OPEN.get() != null) {
            return null;
        }
        final List<Before> before = List.copyOf(BEFORE.get());
        BEFORE.remove();
        final CallTimes times =
                new CallTimes(call, nanos, before.stream().mapToLong(Before::nanos).sum());
        before.forEach(wait -> times.locks.add(wait.lock() + " " + millis(wait.nanos())));
        OPEN.set(times);
        return times;
    }

    /**
     * Notes how long a lock was waited for, when a call is open on this thread.
     *
     * @param lock which lock, a name the code chose
     * @param nanos the wait in nanoseconds
     */
    public static void waited(final String lock, final long nanos) {
        CallPhases.locked(nanos);
        noted(lock, nanos);
    }

    /**
     * Notes how long the turn to ask the board's tracker was waited for, apart from every lock.
     *
     * @param nanos the wait in nanoseconds
     */
    public static void waitedForTurn(final long nanos) {
        CallPhases.hadTurn(nanos);
        noted("the board's turn", nanos);
    }

    private static void noted(final String lock, final long nanos) {
        final CallTimes times = OPEN.get();
        if (times != null) {
            synchronized (times) {
                times.locks.add(lock + " " + millis(nanos));
            }
        }
    }

    /**
     * Notes a wait that comes before the lock a call opens its times with: the next call opened on
     * this thread names it and counts it as its own time. A call open already takes it at once.
     *
     * @param what what was waited for, a name the code chose
     * @param nanos the wait in nanoseconds
     */
    public static void waitedBefore(final String what, final long nanos) {
        if (OPEN.get() != null) {
            waited(what, nanos);
            return;
        }
        CallPhases.locked(nanos);
        BEFORE.get().add(new Before(what, nanos));
    }

    /** Forgets the waits no call was opened after, such as one that ended as busy. */
    public static void forgetWaits() {
        BEFORE.remove();
    }

    /**
     * Makes a task that another thread runs for the calling thread's call add to that call's times,
     * so the call's line names every forge call the task makes; a task handed over outside any call
     * is left as it is. The other thread ends the task before the call ends its times.
     *
     * @param given what the other thread runs
     * @return the task to run there
     */
    public static Runnable carrying(final Runnable given) {
        final Runnable task = CallPhases.carrying(given);
        final @Nullable CallTimes times = OPEN.get();
        if (times == null) {
            return task;
        }
        return () -> {
            final @Nullable CallTimes before = OPEN.get();
            OPEN.set(times);
            try {
                task.run();
            } finally {
                if (before == null) {
                    OPEN.remove();
                } else {
                    OPEN.set(before);
                }
            }
        };
    }

    /**
     * Runs one phase of a write and notes its duration, when a call is open on this thread; the
     * phase's failure passes on unchanged.
     *
     * @param phase which phase, a name the code chose
     * @param work the phase
     * @param <T> what the phase answers
     * @return what the phase answered
     */
    public static <T extends @Nullable Object> T phase(final String phase, final Supplier<T> work) {
        final CallTimes times = OPEN.get();
        if (times == null) {
            return work.get();
        }
        final long start = times.nanos.getAsLong();
        boolean ended = false;
        try {
            final T answer = work.get();
            ended = true;
            return answer;
        } finally {
            synchronized (times) {
                times.phased = true;
                times.phases.add(
                        phase
                                + " "
                                + millis(times.nanos.getAsLong() - start)
                                + (ended ? "" : " failed"));
            }
        }
    }

    /**
     * Notes one call to the forge, when a call is open on this thread; never for a request {@link
     * CallPhases#tracker} times, which counts it already.
     *
     * @param what the forge client's method that made it
     * @param status the answer's HTTP status, or 0 when none came
     * @param nanos how long it took, in nanoseconds
     */
    public static void forge(final String what, final int status, final long nanos) {
        CallPhases.requested(what, nanos);
        final CallTimes times = OPEN.get();
        if (times == null) {
            return;
        }
        synchronized (times) {
            times.forge = true;
            if (times.calls.size() >= MOST_CALLS) {
                times.callsLeftOut++;
                return;
            }
            times.calls.add(
                    what + " " + (status == 0 ? "no answer" : status) + " " + millis(nanos));
        }
    }

    /**
     * Closes the times on this thread and answers its line, or null when the call neither ran a
     * write's phase nor called the forge, so a plain read of what is held says nothing.
     *
     * @return the line, or null
     */
    public synchronized @Nullable String end() {
        if (OPEN.get() == this) {
            OPEN.remove();
        }
        if (!forge && !phased) {
            return null;
        }
        final StringBuilder line = new StringBuilder(call);
        line.append(" took ").append(millis(nanos.getAsLong() - started));
        if (!locks.isEmpty()) {
            line.append("; waited for ").append(String.join(", ", locks));
        }
        if (!phases.isEmpty()) {
            line.append("; ").append(String.join(", ", phases));
        }
        line.append("; tracker ");
        if (calls.isEmpty()) {
            line.append("not called");
        } else {
            line.append(calls.size() + callsLeftOut).append(" calls: ");
            line.append(String.join(", ", calls));
            if (callsLeftOut > 0) {
                line.append(", other ").append(callsLeftOut);
            }
        }
        return line.toString();
    }

    private static String millis(final long nanos) {
        return String.format(Locale.ROOT, "%d ms", TimeUnit.NANOSECONDS.toMillis(nanos));
    }
}
