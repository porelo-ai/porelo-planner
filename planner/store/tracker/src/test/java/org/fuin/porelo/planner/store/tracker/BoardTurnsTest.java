package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.CallPhases;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Guards who is asked of a board's tracker next, and that no wait inside a turn ends in none. */
@Timeout(60)
class BoardTurnsTest {

    private final AtomicLong clock = new AtomicLong();

    private final List<String> ran = Collections.synchronizedList(new ArrayList<>());

    private final List<Thread> threads = new ArrayList<>();

    private BoardTurns turns = new BoardTurns(1, clock::get);

    @AfterEach
    void everyThreadEnds() throws InterruptedException {
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(20));
            assertThat(thread.isAlive()).as("%s still waits", thread.getName()).isFalse();
        }
    }

    /** A turn held until it is released. */
    private final class Held {

        private final CountDownLatch has = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        Held(final BoardTurns.Rank rank, final String name) throws InterruptedException {
            start(
                    name,
                    rank,
                    () -> {
                        has.countDown();
                        await(release);
                    });
            await(has);
        }
    }

    private Thread start(final String name, final BoardTurns.Rank rank, final Runnable work) {
        final Thread thread =
                Thread.ofPlatform()
                        .name(name)
                        .start(
                                () ->
                                        turns.turn(
                                                rank,
                                                () -> {
                                                    ran.add(name);
                                                    work.run();
                                                    return null;
                                                }));
        threads.add(thread);
        return thread;
    }

    /** Starts one and returns once it waits for its turn. */
    private Thread waits(final String name, final BoardTurns.Rank rank)
            throws InterruptedException {
        final Thread thread = start(name, rank, () -> {});
        while (thread.getState() != Thread.State.WAITING) {
            assertThat(thread.isAlive()).as("%s waits for its turn", name).isTrue();
            Thread.sleep(1);
        }
        return thread;
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(20, TimeUnit.SECONDS)).as("released in time").isTrue();
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private void ended() throws InterruptedException {
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(20));
        }
    }

    @Test
    void theSavesGoInTheirOrderBeforeAReadAndThePollLast() throws Exception {
        // Harm: a save stands behind a look for changes that nobody waits for.
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        waits("poll", BoardTurns.Rank.POLL);
        waits("reload", BoardTurns.Rank.CALLER);
        waits("first save", BoardTurns.Rank.SAVE);
        waits("second save", BoardTurns.Rank.SAVE);

        held.release.countDown();
        ended();

        assertThat(ran)
                .as("who was asked after whom")
                .containsExactly("under way", "first save", "second save", "reload", "poll");
    }

    @Test
    void aPollPutOffForAMinuteGoesBeforeTheSaves() throws Exception {
        // Harm: under a steady stream of saves no change made elsewhere is ever seen.
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        waits("poll", BoardTurns.Rank.POLL);
        waits("save", BoardTurns.Rank.SAVE);
        clock.addAndGet(BoardTurns.READ_WITHIN.toNanos());

        held.release.countDown();
        ended();

        assertThat(ran).as("who was asked after whom").containsExactly("under way", "poll", "save");
    }

    @Test
    void aReadingOfManyPagesOlderThanAMinuteHasEverySecondTurnUnderManySaves() throws Exception {
        // Harm: under a steady stream of saves a whole board's read is put off anew at each page,
        // so a reload never ends; or its pages put the saves off instead.
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        final Thread reading =
                Thread.ofPlatform()
                        .name("reading")
                        .start(
                                () ->
                                        turns.reading(
                                                () -> {
                                                    clock.addAndGet(
                                                            BoardTurns.READ_WITHIN.toNanos());
                                                    for (int page = 1; page <= 2; page++) {
                                                        final String name = "page " + page;
                                                        turns.turn(
                                                                BoardTurns.Rank.CALLER,
                                                                () -> ran.add(name));
                                                    }
                                                    return null;
                                                }));
        threads.add(reading);
        while (reading.getState() != Thread.State.WAITING) {
            assertThat(reading.isAlive()).as("the first page waits").isTrue();
            Thread.sleep(1);
        }
        waits("first save", BoardTurns.Rank.SAVE);
        waits("second save", BoardTurns.Rank.SAVE);

        held.release.countDown();
        ended();

        assertThat(ran)
                .as("who was asked after whom")
                .startsWith("under way", "page 1", "first save")
                .contains("page 2", "second save");
    }

    @Test
    void aSaveThatWaitsForAnotherThreadsReadGivesItsTurnUpAndIsNextAgain() throws Exception {
        // Harm: a save that keeps its turn while it waits for a read that needs one stands for
        // ever, and the board with it; one that lost its place is overtaken half done.
        final CountDownLatch readMayGo = new CountDownLatch(1);
        final CountDownLatch saveWaits = new CountDownLatch(1);
        final Held[] other = new Held[1];
        final Thread save =
                start(
                        "save",
                        BoardTurns.Rank.SAVE,
                        () ->
                                turns.aside(
                                        () -> {
                                            saveWaits.countDown();
                                            await(readMayGo);
                                            return null;
                                        }));
        await(saveWaits);
        other[0] = new Held(BoardTurns.Rank.CALLER, "the read");
        waits("later save", BoardTurns.Rank.SAVE);
        readMayGo.countDown();
        while (save.getState() != Thread.State.WAITING) {
            Thread.sleep(1);
        }
        final List<String> back = Collections.synchronizedList(new ArrayList<>());
        assertThat(save.isAlive()).as("the save waits for its turn back").isTrue();
        assertThat(back).isEmpty();

        other[0].release.countDown();
        ended();

        assertThat(ran).containsExactly("save", "the read", "later save");
    }

    @Test
    void theWaitForATurnStandsInTheLineOfTheOneWhoWaited() throws Exception {
        // Harm: a save's line hides that it stood behind the tracker's other work.
        final Held other = new Held(BoardTurns.Rank.SAVE, "other save");
        final AtomicReference<String> line = new AtomicReference<>("");
        final Thread save =
                Thread.ofPlatform()
                        .name("save")
                        .start(
                                () -> {
                                    final CallPhases phases = CallPhases.open(clock::get);
                                    turns.turn(BoardTurns.Rank.SAVE, () -> "written");
                                    line.set(phases.end());
                                });
        threads.add(save);
        while (save.getState() != Thread.State.WAITING) {
            assertThat(save.isAlive()).as("the save waits for its turn").isTrue();
            Thread.sleep(1);
        }

        clock.addAndGet(TimeUnit.SECONDS.toNanos(3));
        other.release.countDown();
        ended();

        assertThat(line.get()).contains("board turn 1 in 3000000 us").endsWith("not named 0 us");
    }

    @Test
    void aTurnInsideATurnIsTheSameOneAndAFailureEndsIt() {
        // Harm: a save's own read waits for the save itself.
        assertThatThrownBy(
                        () ->
                                turns.turn(
                                        BoardTurns.Rank.SAVE,
                                        () ->
                                                turns.turn(
                                                        BoardTurns.Rank.CALLER,
                                                        () -> {
                                                            throw new IllegalStateException("no");
                                                        })))
                .hasMessage("no");

        assertThat(turns.<String>turn(BoardTurns.Rank.POLL, () -> "free"))
                .as("the board after a save that failed")
                .isEqualTo("free");
    }

    @Test
    void aWaitThatIsInterruptedAsksNothingAndLeavesTheOthersTheirTurn() throws Exception {
        // Harm: a stop waits for a board's whole queue, or one that left blocks all behind it.
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        final List<Throwable> told = Collections.synchronizedList(new ArrayList<>());
        final Thread stopped =
                Thread.ofPlatform()
                        .name("stopped")
                        .start(
                                () -> {
                                    try {
                                        turns.turn(BoardTurns.Rank.SAVE, () -> ran.add("stopped"));
                                    } catch (final TrackerException e) {
                                        told.add(e);
                                    }
                                });
        threads.add(stopped);
        while (stopped.getState() != Thread.State.WAITING) {
            Thread.sleep(1);
        }
        waits("save", BoardTurns.Rank.SAVE);
        stopped.interrupt();
        stopped.join(TimeUnit.SECONDS.toMillis(20));

        assertThat(told).as("what the stopped one is told while the turn is held").hasSize(1);
        held.release.countDown();
        ended();
        assertThat(ran).containsExactly("under way", "save");
    }

    @Test
    void asManySavesAsTheSettingSaysShareATurnAndNoReadJoinsThem() throws Exception {
        // Harm: the setting changes nothing, or lets a read between two saves of one turn.
        turns = new BoardTurns(2, clock::get);
        final Held first = new Held(BoardTurns.Rank.SAVE, "first");
        final Held second = new Held(BoardTurns.Rank.SAVE, "second");
        waits("reload", BoardTurns.Rank.CALLER);
        waits("third", BoardTurns.Rank.SAVE);
        assertThat(ran).as("who shares the turn").containsExactly("first", "second");

        first.release.countDown();
        second.release.countDown();
        ended();

        assertThat(ran).containsExactly("first", "second", "third", "reload");
    }
}
