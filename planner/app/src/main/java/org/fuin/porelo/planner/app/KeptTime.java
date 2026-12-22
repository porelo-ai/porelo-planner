package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.PlannerAbsence;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * The time the planner last ran, kept alone in a file of the state directory: written again and
 * again while it runs and at a clean stop, and read once at the start, so the plans learn how long
 * the planner was away. Without the file, or with one that cannot be read, no absence is known.
 */
final class KeptTime implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(KeptTime.class);

    /** The file's name in the state directory. */
    static final String FILE = "last-ran";

    /** How often the time is written, before the factor {@code polling}. */
    static final Duration EVERY = Duration.ofMinutes(1);

    /** The most the file may hold: one time and its line end, with room to spare. */
    private static final int MOST = 64;

    private final @Nullable PrivateFiles files;

    private final Map<String, String> environment;

    private final String base;

    private final Clock clock;

    private final Duration every;

    private final @Nullable PlannerAbsence absence;

    /** Writes the time while the planner runs; guarded by this. */
    private @Nullable Thread writer;

    /** Whether the last write failed, so one that goes on failing fills no log; guarded by this. */
    private boolean failing;

    /**
     * Reads the time the planner before this one last ran.
     *
     * @param files the platform's private files, or null to keep nothing
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     * @param clock the time source
     * @param every how often the time is written
     */
    KeptTime(
            final @Nullable PrivateFiles files,
            final Map<String, String> environment,
            final String base,
            final Clock clock,
            final Duration every) {
        this.files = files;
        this.environment = environment;
        this.base = base;
        this.clock = clock;
        this.every = every;
        this.absence = files == null ? null : before(files, clock.instant());
    }

    /**
     * The time the planner did not run before this start.
     *
     * @return the time, or null where none is known or a clock set back leaves none
     */
    @Nullable PlannerAbsence absence() {
        return absence;
    }

    private @Nullable PlannerAbsence before(final PrivateFiles own, final Instant now) {
        try {
            final Path file = file(own);
            final DurableFile durable = new DurableFile(own);
            durable.removeLeftovers(file);
            final byte @Nullable [] kept = durable.read(file, MOST);
            if (kept == null) {
                return null;
            }
            final Instant last = Instant.parse(new String(kept, UTF_8).strip());
            return now.isAfter(last) ? new PlannerAbsence(last, now) : null;
        } catch (final IOException | RuntimeException unread) {
            LOG.warn(
                    "When the planner last ran cannot be read, so no plan is told how long it was"
                            + " away: {}",
                    unread.toString());
            return null;
        }
    }

    /** Begins to write the time; the first time only after a while, so a failing start keeps it. */
    @Override
    public synchronized void start() {
        if (files == null || writer != null) {
            return;
        }
        writer =
                Thread.ofVirtual()
                        .name("last-ran")
                        .start(
                                () -> {
                                    try {
                                        while (true) {
                                            Thread.sleep(every);
                                            keep(Thread.currentThread());
                                        }
                                    } catch (final InterruptedException stopped) {
                                        Thread.currentThread().interrupt();
                                    }
                                });
    }

    /** Writes the time a last time. */
    @Override
    public synchronized void stop() {
        final @Nullable Thread running = writer;
        if (running != null) {
            keep(running);
            writer = null;
            running.interrupt();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return writer != null;
    }

    /** Writes the time now, unless another writer took over or the planner stops. */
    private synchronized void keep(final Thread by) {
        final @Nullable PrivateFiles own = files;
        if (own == null || writer != by) {
            return;
        }
        try {
            new DurableFile(own)
                    .write(
                            file(own),
                            (clock.instant().truncatedTo(ChronoUnit.SECONDS) + "\n")
                                    .getBytes(UTF_8));
            failing = false;
        } catch (final IOException | RuntimeException unwritten) {
            if (!failing) {
                LOG.warn(
                        "When the planner last ran cannot be kept, so a later start may tell a"
                                + " longer absence: {}",
                        unwritten.toString());
            }
            failing = true;
        }
    }

    private Path file(final PrivateFiles own) {
        return own.directories(
                        base.isBlank()
                                ? own.base(PrivateFiles.Kind.STATE, environment)
                                : Path.of(base),
                        true,
                        PrivateFiles.Kind.STATE,
                        own.steps(PrivateFiles.Kind.STATE))
                .resolve(FILE);
    }
}
