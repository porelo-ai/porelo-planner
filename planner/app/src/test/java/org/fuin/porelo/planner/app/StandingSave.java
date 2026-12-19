package org.fuin.porelo.planner.app;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * One save stopped on its way to the tracker, and what another call does beside it. A call that
 * waits is seen at what its own thread waits for, never by time, and a queued save at what the
 * project's worker waits for. The limits here only end a broken test.
 */
final class StandingSave implements AutoCloseable {

    static final String GOES_ON = "goes on";
    static final String RECORD = "waits for the work record";
    static final String SAVE = "waits for the save in flight";
    static final String WORKER = "waits for the worker's save";
    static final String CALL = "waits for the board's call under way";

    /** What a save waits for that comes after another of its names. */
    static final String TURN = "waits for its turn";

    /** How long a held save stands at most, beside as many calls as a test sends. */
    private static final long LIMIT_SECONDS = 60;

    /** How long one call takes at most to be seen waiting, and to end after that. */
    private static final long EACH_SECONDS = 60;

    /** Where a save is held. */
    enum Hold {
        /** As it is handed to the store: judged and unfinished, with nothing asked of the board. */
        BEFORE_ITS_CALL,
        /** As its first write stands at the tracker unanswered. */
        AT_ITS_CALL
    }

    private final WritePathRig rig;
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CompletableFuture<Void> ended = new CompletableFuture<>();
    private volatile @Nullable Thread holder;
    private volatile String method = "";

    /**
     * Starts a save on a thread of its own and waits until it is held.
     *
     * @param rig the rig, which no other save uses yet
     * @param hold where it is held
     * @param save the save
     */
    StandingSave(final WritePathRig rig, final Hold hold, final WritePathRig.Call save)
            throws Exception {
        this.rig = rig;
        final AtomicBoolean first = new AtomicBoolean(true);
        rig.atSave =
                name -> {
                    if (first.get()) {
                        method = name;
                        if (hold == Hold.BEFORE_ITS_CALL && first.compareAndSet(true, false)) {
                            stand();
                        }
                    }
                };
        rig.tracker.gate(
                request -> {
                    if (hold == Hold.AT_ITS_CALL
                            && request.write()
                            && first.compareAndSet(true, false)) {
                        stand();
                    }
                });
        started(save, ended).start();
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (!reached.await(5, TimeUnit.MILLISECONDS)) {
            if (ended.isDone()) {
                ended.get();
                throw new AssertionError("The save ended without reaching its hold");
            }
            if (System.nanoTime() > end) {
                throw new AssertionError("The save did not reach its hold");
            }
        }
    }

    private void stand() {
        holder = Thread.currentThread();
        reached.countDown();
        try {
            if (!released.await(LIMIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("The save was never released");
            }
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        } finally {
            holder = null;
        }
    }

    /** The store's method the held save was handed to. */
    String method() {
        return method;
    }

    /** Whether the held save ended. */
    boolean ended() {
        return ended.isDone();
    }

    /** Releases the save and waits for its end; fails when it was refused. */
    @Override
    public void close() throws Exception {
        released.countDown();
        ended.get(LIMIT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Sends a call while the save stands and answers what it does; a call that waits then sees the
     * save released and has to end.
     *
     * @param call the call
     * @param refusable whether a call that waited may be refused once the save ended; one that goes
     *     on never may, since nothing beside it gives a reason
     * @return what it does
     */
    String beside(final WritePathRig.Call call, final boolean refusable) throws Exception {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        final Thread thread = started(call, done);
        thread.start();
        final String seen = seen(rig, thread, done, this);
        if (!seen.equals(GOES_ON)) {
            close();
        }
        try {
            done.get(EACH_SECONDS, TimeUnit.SECONDS);
        } catch (final ExecutionException refused) {
            if (!refusable || seen.equals(GOES_ON)) {
                throw refused;
            }
        }
        return seen;
    }

    /**
     * Waits until a call ended or is seen waiting.
     *
     * @param rig the rig
     * @param thread the thread the call runs on
     * @param done completed at the call's end
     * @param standing the save held beside it, or null for none
     * @return what it does
     */
    static String seen(
            final WritePathRig rig,
            final Thread thread,
            final CompletableFuture<Void> done,
            final @Nullable StandingSave standing)
            throws Exception {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(EACH_SECONDS);
        while (true) {
            if (done.isDone()) {
                return GOES_ON;
            }
            Thread writes = thread;
            if (inside(thread, ".WritePathRig", "ended")) {
                // The call was answered; its save is the worker's.
                writes = rig.worker();
                if (standing != null && writes.equals(standing.holder)) {
                    return WORKER;
                }
            }
            final String waits = at(rig, writes);
            if (waits != null) {
                return waits;
            }
            if (System.nanoTime() > end) {
                throw new AssertionError(
                        "Neither ended nor seen waiting: " + List.of(writes.getStackTrace()));
            }
            Thread.sleep(1);
        }
    }

    /** What a thread waits for, or null when it is at none of the known places. */
    private static @Nullable String at(final WritePathRig rig, final Thread thread) {
        if (rig.records.awaited(WritePathRig.PROJECT, thread)) {
            return RECORD;
        }
        if (rig.tracker.awaited(thread) || waitsForTheBoard(thread)) {
            return CALL;
        }
        if (inside(thread, ".WorkRecord$", "awaitEnded")) {
            return SAVE;
        }
        if (waitsForItsTurn(thread)) {
            return TURN;
        }
        // The worker sleeps beside a group in its queue only while the group may not start. It is
        // asked in this order: one that wrote the group and sleeps again left it saved.
        return inside(thread, ".CommandRunner", "work") && rig.queuedStill() ? TURN : null;
    }

    /** Whether a thread waits for the one turn of the board that is under way. */
    static boolean waitsForTheBoard(final Thread thread) {
        return thread.getState() == Thread.State.WAITING
                && Arrays.stream(thread.getStackTrace())
                        .anyMatch(
                                frame ->
                                        frame.getClassName().endsWith(".BoardTurns")
                                                && frame.getMethodName().equals("await"));
    }

    /** Whether a thread waits in the table of saves, behind one that came before. */
    static boolean waitsForItsTurn(final Thread thread) {
        return inside(thread, ".CommandRunner", "awaitTurn");
    }

    /** Whether a thread waits, for a time at most, inside a method of a class. */
    private static boolean inside(final Thread thread, final String type, final String method) {
        return thread.getState() == Thread.State.TIMED_WAITING
                && Arrays.stream(thread.getStackTrace())
                        .anyMatch(
                                frame ->
                                        frame.getMethodName().equals(method)
                                                && (frame.getClassName().endsWith(type)
                                                        || type.endsWith("$")
                                                                && frame.getClassName()
                                                                        .contains(type)));
    }

    /** A thread that makes a call and tells its end. */
    static Thread started(final WritePathRig.Call call, final CompletableFuture<Void> ended) {
        return new Thread(
                () -> {
                    try {
                        call.run();
                        ended.complete(null);
                    } catch (final Throwable e) {
                        ended.completeExceptionally(e);
                    }
                });
    }
}
