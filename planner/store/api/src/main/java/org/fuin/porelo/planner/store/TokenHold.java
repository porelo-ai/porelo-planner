package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The tokens of a source, one per forge, held in memory across the saves of the process for at most
 * a bound, so a save asks Porelo's helper for none.
 *
 * <p>Only a call with a {@link CallHold} open takes a token held; a poll, a look and a read ask the
 * source, and their answer renews what is held. Any answer that the vault is locked drops every
 * forge's token at once. So after the vault is locked a save can still write for at most the bound.
 */
public final class TokenHold implements TokenSource, AutoCloseable {

    private final TokenSource source;

    private final Duration bound;

    private final LongSupplier nanos;

    private final Map<URI, AgedHold<String>> holds = new ConcurrentHashMap<>();

    private volatile boolean closed;

    /**
     * Makes a hold of no token yet.
     *
     * @param source where the tokens come from
     * @param bound how old a token held may be, counted from the start of its ask
     */
    public TokenHold(final TokenSource source, final Duration bound) {
        this(source, bound, System::nanoTime);
    }

    /**
     * Makes a hold of no token yet with its own clock.
     *
     * @param source where the tokens come from
     * @param bound how old a token held may be, counted from the start of its ask
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    public TokenHold(final TokenSource source, final Duration bound, final LongSupplier nanos) {
        this.source = source;
        this.bound = bound;
        this.nanos = nanos;
    }

    /**
     * How old a token held may be.
     *
     * @return the bound
     */
    public Duration bound() {
        return bound;
    }

    @Override
    public String token(final URI origin) {
        final AgedHold<String> hold = hold(origin);
        if (!CallHold.isOpen()) {
            final String asked = ask(hold);
            CallHold.handed(asked);
            return asked;
        }
        final String known = hold.current();
        final String token =
                known != null
                        ? known
                        : CallHold.held(
                                new TokenKey(this, origin, hold.drops()), bound, () -> ask(hold));
        CallHold.handed(token);
        return token;
    }

    @Override
    public String fresh(final URI origin) {
        final AgedHold<String> hold = hold(origin);
        CallHold.forget(new TokenKey(this, origin, hold.drops()));
        final String token;
        try {
            token = ask(hold);
        } catch (final RuntimeException e) {
            // Not lent now, whatever the reason: the next save asks for itself.
            hold.drop();
            throw e;
        }
        CallHold.handed(token);
        return token;
    }

    @Override
    public void refused(final URI origin) {
        hold(origin).drop();
        source.refused(origin);
    }

    @Override
    public void locked() {
        dropAll();
    }

    @Override
    public void dropped() {
        dropAll();
    }

    @Override
    public @Nullable Duration refreshIn(final URI origin) {
        return hold(origin).refreshIn();
    }

    @Override
    public void refresh(final URI origin) {
        try {
            hold(origin).refresh();
        } catch (final StoreException.VaultLocked locked) {
            dropAll();
            throw locked;
        }
    }

    /** Drops every token; from now on every ask reaches the source and holds nothing. */
    @Override
    public void close() {
        closed = true;
        holds.values().forEach(AgedHold::close);
    }

    private String ask(final AgedHold<String> hold) {
        try {
            return hold.ask();
        } catch (final StoreException.VaultLocked locked) {
            dropAll();
            throw locked;
        }
    }

    private void dropAll() {
        holds.values().forEach(AgedHold::drop);
    }

    private AgedHold<String> hold(final URI origin) {
        final AgedHold<String> known = holds.get(origin);
        if (known != null) {
            return known;
        }
        final AgedHold<String> hold =
                holds.computeIfAbsent(
                        origin, key -> new AgedHold<>(() -> source.token(key), bound, nanos));
        if (closed) {
            // Made while or after the planner stopped, which closed only those it knew.
            hold.close();
        }
        return hold;
    }

    /** Names no token. */
    @Override
    public String toString() {
        return "TokenHold[bound=" + bound + "]";
    }

    /** One forge's token since its last drop. */
    private record TokenKey(TokenHold hold, URI origin, long drops) {}
}
