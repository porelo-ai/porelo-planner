package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.jspecify.annotations.Nullable;

/** Notes again and again that the tasks are seen, while porelod's list is followed. */
final class WatchBeats implements AutoCloseable {

    /** How often it is noted, well within {@link ObservedTime#GAP}. */
    static final Duration EVERY = Duration.ofSeconds(30);

    private final BooleanSupplier followed;

    private final ObservedTime observed;

    private final Duration every;

    /** Notes it while the planner runs; guarded by this. */
    private @Nullable Thread beating;

    /**
     * Idle until it is started.
     *
     * @param followed whether porelod's list is followed now
     * @param observed where it is noted
     * @param every how often
     */
    WatchBeats(final BooleanSupplier followed, final ObservedTime observed, final Duration every) {
        this.followed = followed;
        this.observed = observed;
        this.every = every;
    }

    /** Begins to note it. */
    synchronized void start() {
        if (beating == null) {
            beating = Thread.ofVirtual().name("watch-beats").start(this::beat);
        }
    }

    private void beat() {
        try {
            while (true) {
                if (followed.getAsBoolean()) {
                    observed.seen();
                }
                Thread.sleep(every);
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void close() {
        final Thread running = beating;
        if (running != null) {
            running.interrupt();
        }
    }
}
