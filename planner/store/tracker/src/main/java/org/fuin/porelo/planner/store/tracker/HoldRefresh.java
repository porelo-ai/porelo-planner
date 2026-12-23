package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks anew, beside a project's saves, for what they take from a hold, before it ends. One thread
 * at a time does so, started by a save and ended once nothing is left that a save used since its
 * last ask, so an idle project asks nobody.
 */
final class HoldRefresh {

    private static final Logger LOG = LoggerFactory.getLogger(HoldRefresh.class);

    /** One value held. */
    interface Part {

        /** The time until it is asked anew, zero when due, or null when nothing is to be asked. */
        @Nullable Duration refreshIn();

        /** Asks anew if that is due. */
        void refresh();

        /** A part of two functions. */
        static Part of(final Supplier<@Nullable Duration> in, final Runnable refresh) {
            return new Part() {
                @Override
                public @Nullable Duration refreshIn() {
                    return in.get();
                }

                @Override
                public void refresh() {
                    refresh.run();
                }
            };
        }
    }

    /** Waits. */
    @FunctionalInterface
    interface Pause {

        /** Waits the length given. */
        void sleep(Duration length) throws InterruptedException;
    }

    private final List<Part> parts;

    private final Runnable locked;

    private final Executor threads;

    private final Pause pause;

    /** Takes a line for the log, at debug. */
    private final Consumer<String> debug;

    private boolean running;

    private boolean closed;

    private @Nullable Thread thread;

    /**
     * Makes a refresh that runs no thread yet.
     *
     * @param parts what is asked anew
     * @param locked drops what is held, told when a refresh finds the vault locked or the login
     *     refused
     * @param threads runs the refresh on a thread of its own
     * @param pause waits
     */
    HoldRefresh(
            final List<Part> parts,
            final Runnable locked,
            final Executor threads,
            final Pause pause) {
        this(parts, locked, threads, pause, LOG::debug);
    }

    /** Makes a refresh that says its failures to the taker given. */
    HoldRefresh(
            final List<Part> parts,
            final Runnable locked,
            final Executor threads,
            final Pause pause,
            final Consumer<String> debug) {
        this.debug = debug;
        this.parts = List.copyOf(parts);
        this.locked = locked;
        this.threads = threads;
        this.pause = pause;
    }

    /** Says a save used what is held, so its refresh is waited for unless one is already. */
    void used() {
        synchronized (this) {
            if (closed || running || next() == null) {
                return;
            }
            running = true;
        }
        threads.execute(this::run);
    }

    /** Ends the refresh; none begins any more. */
    synchronized void close() {
        closed = true;
        final Thread refreshing = thread;
        if (refreshing != null) {
            refreshing.interrupt();
        }
    }

    private void run() {
        synchronized (this) {
            thread = Thread.currentThread();
        }
        try {
            for (Duration wait = more(); wait != null; wait = more()) {
                if (!wait.isZero()) {
                    pause.sleep(wait);
                }
                Traces.passing("planner.hold", () -> parts.forEach(this::refreshed)).run();
            }
        } catch (final InterruptedException closing) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                // A successor may run already, begun once this one had nothing left.
                if (thread == Thread.currentThread()) {
                    running = false;
                    thread = null;
                }
            }
        }
    }

    /** The wait for the next refresh, or null when the thread ends. */
    private synchronized @Nullable Duration more() {
        final Duration wait = closed ? null : next();
        if (wait == null) {
            // Said under the lock, so a save that comes now starts a thread of its own.
            running = false;
            thread = null;
        }
        return wait;
    }

    private @Nullable Duration next() {
        Duration next = null;
        for (final Part part : parts) {
            final Duration in = part.refreshIn();
            if (in != null && (next == null || in.compareTo(next) < 0)) {
                next = in;
            }
        }
        return next;
    }

    private void refreshed(final Part part) {
        synchronized (this) {
            if (closed) {
                return;
            }
        }
        try {
            part.refresh();
        } catch (final StoreException.VaultLocked e) {
            locked.run();
            debug.accept("What the saves use is not asked anew: the vault is locked");
        } catch (final StoreException.CredentialRefused e) {
            // Git runs the helper itself and tells a locked vault only as a refused login.
            locked.run();
            debug.accept("What the saves use is not asked anew: the login was refused");
        } catch (final RuntimeException e) {
            // Its words may be a helper's or Git's; the next save asks for itself.
            debug.accept("What the saves use could not be asked anew: " + e.getClass().getName());
        }
    }
}
