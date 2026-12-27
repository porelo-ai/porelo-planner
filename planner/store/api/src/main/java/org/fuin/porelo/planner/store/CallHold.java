package org.fuin.porelo.planner.store;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * What one call to the planner asked once and uses again while it runs where nothing is held across
 * calls, such as the person's token for a forge after it was dropped, so a call that writes several
 * times asks Porelo's helper once for each.
 *
 * <p>A call opens it on its own thread; whatever the call runs on that thread is answered from it,
 * and code run outside any call, or on another thread, asks anew every time. An open hold also says
 * that the thread saves: only then are the token and the project's files taken from what {@link
 * TokenHold} and the store hold across calls, each for at most its bound. Closing it forgets every
 * value; the tokens handed out in the call are kept until then, to be scrubbed from a failure's
 * words, and stand in no log and no text form. A value held longer than {@link #LONGEST}, or than
 * the bound it is held under across calls, is fetched anew, and a call that waited longer than
 * {@link #LONG_WAIT} for the record's lock starts anew with its own values.
 */
public final class CallHold {

    private static final ThreadLocal<@Nullable CallHold> OPEN = new ThreadLocal<>();

    /** The tokens handed out to work outside any call, for scrubbing alone. */
    private static final ThreadLocal<@Nullable Set<String>> NOTED = new ThreadLocal<>();

    /** How long a value is answered from the call before it is fetched anew. */
    public static final Duration LONGEST = Duration.ofSeconds(10);

    /** How long a call waits for the record's lock before its own values are fetched anew. */
    public static final Duration LONG_WAIT = Duration.ofSeconds(1);

    /** The tokens handed out in the call, for scrubbing alone. */
    private final Set<String> handed = new LinkedHashSet<>();

    private final Map<Object, Object> once = new HashMap<>();

    private final Map<Object, Held> values = new HashMap<>();

    private final LongSupplier nanos;

    private CallHold(final LongSupplier nanos) {
        this.nanos = nanos;
    }

    /**
     * Opens the hold of a call on this thread, or answers null when one is open already, so a call
     * made inside another adds to the outer one.
     *
     * @return the hold opened, which the caller ends with {@link #close()}, or null
     */
    public static @Nullable CallHold open() {
        return open(System::nanoTime);
    }

    /**
     * Opens the hold of a call on this thread as {@link #open()} does, its values' ages read from
     * the clock given.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     * @return the hold opened, which the caller ends with {@link #close()}, or null
     */
    public static @Nullable CallHold open(final LongSupplier nanos) {
        if (OPEN.get() != null) {
            return null;
        }
        final CallHold hold = new CallHold(nanos);
        OPEN.set(hold);
        return hold;
    }

    /**
     * Tells whether a call's hold is open on this thread, so it saves or is a call that can.
     *
     * @return whether one is open
     */
    public static boolean isOpen() {
        return OPEN.get() != null;
    }

    /**
     * Runs work as outside any call, so a poll or a read made within one asks anew. The tokens
     * handed out to the work are kept until it ends, to be scrubbed from its failure's words, and
     * then for the call or the work around it, whose failure may hold them too.
     *
     * @param work the work
     * @param <T> what it answers
     * @return its answer
     */
    public static <T extends @Nullable Object> T outside(final Supplier<T> work) {
        final CallHold hold = OPEN.get();
        final Set<String> around = NOTED.get();
        final Set<String> noted = new LinkedHashSet<>();
        OPEN.remove();
        NOTED.set(noted);
        try {
            return work.get();
        } finally {
            if (around == null) {
                NOTED.remove();
            } else {
                around.addAll(noted);
                NOTED.set(around);
            }
            if (hold != null) {
                hold.handed.addAll(noted);
                OPEN.set(hold);
            }
            noted.clear();
        }
    }

    /**
     * Runs work with its tokens kept for scrubbing as {@link #outside} keeps them, in the call or
     * the work open on this thread already, or else outside any.
     *
     * @param work the work
     * @param <T> what it answers
     * @return its answer
     */
    public static <T extends @Nullable Object> T noting(final Supplier<T> work) {
        return OPEN.get() != null || NOTED.get() != null ? work.get() : outside(work);
    }

    /**
     * Says the call open on this thread waited for a record's lock; one that waited longer than
     * {@link #LONG_WAIT} fetches its own values anew.
     *
     * @param nanos the wait in nanoseconds
     */
    public static void waited(final long nanos) {
        if (nanos > LONG_WAIT.toNanos()) {
            restart();
        }
    }

    /** Forgets the values of the call open on this thread, so each is fetched anew. */
    static void restart() {
        final CallHold hold = OPEN.get();
        if (hold != null) {
            hold.values.clear();
        }
    }

    /**
     * Keeps a token handed out in the call, or the work outside one, on this thread, to be scrubbed
     * from a failure's words; also one handed out on another thread whose answer this one is given.
     *
     * @param token the token
     */
    public static void handed(final String token) {
        final CallHold hold = OPEN.get();
        final Set<String> noted = NOTED.get();
        if (hold != null) {
            hold.handed.add(token);
        } else if (noted != null) {
            noted.add(token);
        }
    }

    /**
     * The tokens handed out in the call open on this thread, or in the work run outside one, to be
     * scrubbed from a failure's words.
     *
     * @return the tokens, empty when none were handed out or kept
     */
    public static List<String> handedOut() {
        final CallHold hold = OPEN.get();
        if (hold != null) {
            return hold.tokens();
        }
        final Set<String> noted = NOTED.get();
        return noted == null ? List.of() : List.copyOf(noted);
    }

    /**
     * Answers the value held under the key as {@link #held(Object, Duration, Supplier)} does,
     * bounded by {@link #LONGEST} alone.
     *
     * @param key what the value is, equal only to the key of the same value
     * @param fetch asks for the value
     * @param <T> the value's type
     * @return the value
     */
    public static <T> T held(final Object key, final Supplier<T> fetch) {
        return held(key, null, fetch);
    }

    /**
     * Answers the value held under the key in the call open on this thread, or fetches it and holds
     * it there; with no call open, or a value held longer than {@link #LONGEST} or begun to be
     * fetched longer ago than the bound, it fetches anew. A fetch that fails holds nothing, so the
     * next ask tries again.
     *
     * @param key what the value is, equal only to the key of the same value
     * @param bound how old the value may be, counted from the start of its fetch, or null for no
     *     bound of its own
     * @param fetch asks for the value
     * @param <T> the value's type
     * @return the value
     */
    public static <T> T held(
            final Object key, final @Nullable Duration bound, final Supplier<T> fetch) {
        final CallHold hold = OPEN.get();
        if (hold == null) {
            return fetch.get();
        }
        final Held known = hold.values.get(key);
        final long now = hold.nanos.getAsLong();
        if (known != null
                && now - known.at() <= LONGEST.toNanos()
                && (bound == null || now - known.begun() <= bound.toNanos())) {
            @SuppressWarnings("unchecked")
            final T value = (T) known.value();
            return value;
        }
        hold.values.remove(key);
        final T fetched = fetch.get();
        hold.values.put(key, new Held(fetched, now, hold.nanos.getAsLong()));
        return fetched;
    }

    /**
     * Answers the value asked for under the key in the call open on this thread, or fetches it and
     * keeps it until the call ends, however long that takes: for what does not change while a call
     * runs, such as whose token it is. With no call open it fetches anew, and a fetch that fails
     * keeps nothing.
     *
     * @param key what the value is, equal only to the key of the same value; it may hold a token,
     *     never shown
     * @param fetch asks for the value
     * @param <T> the value's type
     * @return the value
     */
    public static <T> T once(final Object key, final Supplier<T> fetch) {
        final CallHold hold = OPEN.get();
        if (hold == null) {
            return fetch.get();
        }
        final Object known = hold.once.get(key);
        if (known != null) {
            @SuppressWarnings("unchecked")
            final T value = (T) known;
            return value;
        }
        final T fetched = fetch.get();
        hold.once.put(key, fetched);
        return fetched;
    }

    /** Drops what the call open on this thread holds under the key, if anything. */
    static void forget(final Object key) {
        final CallHold hold = OPEN.get();
        if (hold != null) {
            hold.values.remove(key);
        }
    }

    /** The tokens handed out, until the call is closed. */
    List<String> tokens() {
        return List.copyOf(handed);
    }

    /** Forgets every value held and ends the call's hold on this thread. */
    public void close() {
        if (OPEN.get() == this) {
            OPEN.remove();
        }
        values.clear();
        once.clear();
        handed.clear();
    }

    /** A value, when its fetch began and when it ended, on the hold's clock. */
    private record Held(Object value, long begun, long at) {

        /** Names no value, which may be a token. */
        @Override
        public String toString() {
            return "Held[at=" + at + "]";
        }
    }
}
