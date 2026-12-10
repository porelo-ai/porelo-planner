package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * A project's velocity samples as last read from Porelo's records of its tasks. A call answers the
 * last samples at once and never waits for Porelo: once they are older than the interval, it starts
 * one read on the executor, and the answer is null until a read ended well.
 */
public final class VelocitySamples
        implements Supplier<@Nullable Map<String, Map<String, List<Double>>>> {

    /** How old the samples may grow before a read of the records is started anew. */
    public static final Duration EVERY = Duration.ofMinutes(5);

    private final Supplier<List<TaskRecord>> records;

    private final Supplier<Board> board;

    private final Clock clock;

    private final Executor executor;

    private final Duration every;

    private final Consumer<String> failed;

    private final AtomicBoolean reading = new AtomicBoolean();

    /** The samples of the last read that ended well, or null before the first. */
    private volatile @Nullable Map<String, Map<String, List<Double>>> samples;

    /** When the last read ended, or null before the first. */
    private volatile @Nullable Instant read;

    /**
     * A cache that reads the records aside.
     *
     * @param records reads the records back to the first task of every issue
     * @param board the board as last read, which says each issue's repository, size and state
     * @param clock the clock the samples' age is measured by
     * @param executor runs each read away from the caller
     * @param every how old the samples may grow before a read is started anew
     * @param failed told why a read failed, once for each failed read
     */
    public VelocitySamples(
            final Supplier<List<TaskRecord>> records,
            final Supplier<Board> board,
            final Clock clock,
            final Executor executor,
            final Duration every,
            final Consumer<String> failed) {
        this.records = records;
        this.board = board;
        this.clock = clock;
        this.executor = executor;
        this.every = every;
        this.failed = failed;
    }

    /**
     * Answers the last samples read, starting a read aside when they are due.
     *
     * @return the samples by repository, then size; null before a read ended well, so a reader
     *     tells samples not read yet from none measured
     */
    @Override
    public @Nullable Map<String, Map<String, List<Double>>> get() {
        final @Nullable Instant last = read;
        if ((last == null || !clock.instant().isBefore(last.plus(every)))
                && reading.compareAndSet(false, true)) {
            try {
                executor.execute(this::refresh);
            } catch (final RejectedExecutionException e) {
                reading.set(false);
                failed.accept("No read of the task records could be started: " + e.getMessage());
            }
        }
        return samples;
    }

    private void refresh() {
        try {
            samples = Velocity.samples(records.get(), board.get());
        } catch (final TaskRecords.Unanswered e) {
            failed.accept(String.valueOf(e.getMessage()));
        } catch (final RuntimeException e) {
            failed.accept(e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            // A failed read waits the interval too, so a Porelo that is down is not asked at once.
            read = clock.instant();
            reading.set(false);
        }
    }
}
