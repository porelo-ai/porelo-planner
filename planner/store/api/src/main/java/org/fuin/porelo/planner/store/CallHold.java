package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * What one call to the planner asked once and uses again while it runs, such as the person's token
 * for a forge and the project's files, so a call that writes several times asks Porelo's helper
 * once for each.
 *
 * <p>A call opens it on its own thread; whatever the call runs on that thread is answered from it,
 * and code run outside any call, or on another thread, asks anew every time. Closing it forgets
 * every value, so nothing it held outlives the call: no value is kept in a field, a log or a
 * failure's words. A value held longer than {@link #LONGEST} is fetched anew, so a call that waited
 * for a lock reads the token and the files as they stand after the wait.
 */
public final class CallHold {

    private static final ThreadLocal<@Nullable CallHold> OPEN = new ThreadLocal<>();

    /** How long a value is answered from the call before it is fetched anew. */
    public static final Duration LONGEST = Duration.ofSeconds(10);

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
     * Answers the value held under the key in the call open on this thread, or fetches it and holds
     * it there; with no call open, or a value held longer than {@link #LONGEST}, it fetches anew. A
     * fetch that fails holds nothing, so the next ask tries again.
     *
     * @param key what the value is, equal only to the key of the same value
     * @param fetch asks for the value
     * @param <T> the value's type
     * @return the value
     */
    public static <T> T held(final Object key, final Supplier<T> fetch) {
        final CallHold hold = OPEN.get();
        if (hold == null) {
            return fetch.get();
        }
        final Held known = hold.values.get(key);
        if (known != null && hold.nanos.getAsLong() - known.at() <= LONGEST.toNanos()) {
            @SuppressWarnings("unchecked")
            final T value = (T) known.value();
            return value;
        }
        hold.values.remove(key);
        final T fetched = fetch.get();
        hold.values.put(key, new Held(fetched, hold.nanos.getAsLong()));
        return fetched;
    }

    /**
     * The tokens of a source, each asked at most once per {@link #LONGEST} and forge origin within
     * the call open on this thread and anew outside any call; a fresh ask or a refusal drops the
     * token held for its origin.
     *
     * @param source where the tokens come from
     * @return the tokens, held for the length of a call
     */
    public static TokenSource tokens(final TokenSource source) {
        return new HeldTokens(source);
    }

    /** Drops what the call open on this thread holds under the key, if anything. */
    private static void forget(final Object key) {
        final CallHold hold = OPEN.get();
        if (hold != null) {
            hold.values.remove(key);
        }
    }

    /** Forgets every value held and ends the call's hold on this thread. */
    public void close() {
        if (OPEN.get() == this) {
            OPEN.remove();
        }
        values.clear();
    }

    /** A value and when its fetch ended, on the hold's clock. */
    private record Held(Object value, long at) {

        /** Names no value, which may be a token. */
        @Override
        public String toString() {
            return "Held[at=" + at + "]";
        }
    }

    /** One source's token for one forge. */
    private record TokenKey(TokenSource source, URI origin) {}

    /** A source's tokens, held for the call open on the asking thread. */
    private static final class HeldTokens implements TokenSource {

        private final TokenSource source;

        HeldTokens(final TokenSource source) {
            this.source = source;
        }

        @Override
        public String token(final URI origin) {
            return held(new TokenKey(source, origin), () -> source.token(origin));
        }

        @Override
        public String fresh(final URI origin) {
            // Only the held value goes: a check of the vault tells the source of no refusal.
            forget(new TokenKey(source, origin));
            return token(origin);
        }

        @Override
        public void refused(final URI origin) {
            forget(new TokenKey(source, origin));
            source.refused(origin);
        }
    }
}
