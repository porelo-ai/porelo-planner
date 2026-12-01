package org.fuin.porelo.planner.store;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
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
 * failure's words.
 */
public final class CallHold {

    private static final ThreadLocal<@Nullable CallHold> OPEN = new ThreadLocal<>();

    private final Map<Object, Object> values = new HashMap<>();

    private CallHold() {}

    /**
     * Opens the hold of a call on this thread, or answers null when one is open already, so a call
     * made inside another adds to the outer one.
     *
     * @return the hold opened, which the caller ends with {@link #close()}, or null
     */
    public static @Nullable CallHold open() {
        if (OPEN.get() != null) {
            return null;
        }
        final CallHold hold = new CallHold();
        OPEN.set(hold);
        return hold;
    }

    /**
     * Answers the value held under the key in the call open on this thread, or fetches it and holds
     * it there; with no call open it fetches every time. A fetch that fails holds nothing, so the
     * next ask tries again.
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
        @SuppressWarnings("unchecked")
        final T known = (T) hold.values.get(key);
        if (known != null) {
            return known;
        }
        final T fetched = fetch.get();
        hold.values.put(key, fetched);
        return fetched;
    }

    /**
     * The tokens of a source, each asked once per forge origin within the call open on this thread
     * and anew outside any call; a fresh ask or a refusal drops the token held for its origin.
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
            refused(origin);
            return token(origin);
        }

        @Override
        public void refused(final URI origin) {
            forget(new TokenKey(source, origin));
            source.refused(origin);
        }
    }
}
