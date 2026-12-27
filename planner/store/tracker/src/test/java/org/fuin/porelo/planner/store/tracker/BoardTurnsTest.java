package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.SaveOrder;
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

    /** Starts a save that may share its turn, and returns once it waits for it. */
    private void ready(final String name, final BoardTurns.Share share, final Runnable work)
            throws InterruptedException {
        final Thread thread =
                Thread.ofPlatform()
                        .name(name)
                        .start(
                                () ->
                                        turns.save(
                                                share,
                                                () -> {
                                                    ran.add(name);
                                                    work.run();
                                                    return null;
                                                }));
        threads.add(thread);
        while (thread.getState() != Thread.State.WAITING) {
            assertThat(thread.isAlive()).as("%s waits for its turn", name).isTrue();
            Thread.sleep(1);
        }
    }

    private static BoardTurns.Share share(
            final int commands, final Set<String> written, final Set<String> read) {
        return new BoardTurns.Share(false, commands, new SaveOrder.Names(written, read));
    }

    private static BoardTurns.Share of(final String item) {
        return share(1, Set.of(item), Set.of());
    }

    /** Which saves had a turn together, turn by turn, of those given in the order they came. */
    private List<Set<String>> together(final Map<String, BoardTurns.Share> saves) throws Exception {
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        final Map<Object, Set<String>> turn =
                Collections.synchronizedMap(new java.util.LinkedHashMap<>());
        for (final Map.Entry<String, BoardTurns.Share> each : saves.entrySet()) {
            ready(
                    each.getKey(),
                    each.getValue(),
                    () -> {
                        final JoinedSaves with = turns.joined();
                        turn.computeIfAbsent(
                                        with == null ? each.getKey() : with,
                                        none -> Collections.synchronizedSet(new TreeSet<>()))
                                .add(each.getKey());
                    });
        }
        held.release.countDown();
        ended();
        return List.copyOf(turn.values());
    }

    private static Map<String, BoardTurns.Share> inOrder(final Object... namesAndShares) {
        final Map<String, BoardTurns.Share> saves = new java.util.LinkedHashMap<>();
        for (int at = 0; at < namesAndShares.length; at += 2) {
            saves.put((String) namesAndShares[at], (BoardTurns.Share) namesAndShares[at + 1]);
        }
        return saves;
    }

    @Test
    void asManyReadySavesAsTheSettingSaysHaveTheNextTurnAndNoReadJoinsThem() throws Exception {
        // Harm: the setting changes nothing, or lets a read between two saves of one turn.
        turns = new BoardTurns(2, clock::get);
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        final CountDownLatch both = new CountDownLatch(2);
        final Runnable meets =
                () -> {
                    both.countDown();
                    await(both);
                };
        waits("reload", BoardTurns.Rank.CALLER);
        ready("first", of("a"), meets);
        ready("second", of("b"), meets);
        ready("third", of("c"), () -> {});

        held.release.countDown();
        ended();

        assertThat(ran).startsWith("under way").endsWith("third", "reload");
        assertThat(ran.subList(1, 3)).containsExactlyInAnyOrder("first", "second");
    }

    @Test
    void savesOfWhichOneWritesWhatTheOtherTouchesHaveNoTurnTogether() throws Exception {
        // Harm: a rule is judged on a story whose issue moves in the same call, or the later of
        // two saves of one issue overtakes the first.
        turns = new BoardTurns(4, clock::get);
        assertThat(
                        together(
                                inOrder(
                                        "a", share(1, Set.of("i1"), Set.of("s1")),
                                        "writes what a reads", of("s1"),
                                        "behind that one", of("s1"),
                                        "reads the same", share(1, Set.of("i2"), Set.of("i9")),
                                        "other", of("i3"))))
                .containsExactly(
                        Set.of("a", "reads the same", "other"),
                        Set.of("writes what a reads"),
                        Set.of("behind that one"));
    }

    @Test
    void aSaveThatGoesAloneAndOneTooLargeShareNoTurn() throws Exception {
        // Harm: a create shares its fate with others, or a call grows past the measured size.
        turns = new BoardTurns(4, clock::get);
        assertThat(
                        together(
                                inOrder(
                                        "one", of("i1"),
                                        "create",
                                                new BoardTurns.Share(
                                                        true,
                                                        1,
                                                        new SaveOrder.Names(
                                                                Set.of("made:x"), Set.of())),
                                        "large",
                                                share(
                                                        BoardTurns.COMMANDS_PER_TURN,
                                                        Set.of("i2"),
                                                        Set.of()),
                                        "small", of("i3"))))
                .containsExactly(Set.of("one", "small"), Set.of("create"), Set.of("large"));
    }

    @Test
    void aPollPutOffForAMinuteGoesBetweenTwoTurnsOfSharedSaves() throws Exception {
        // Harm: under a steady stream of saves that share turns no change is ever seen.
        turns = new BoardTurns(2, clock::get);
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        waits("poll", BoardTurns.Rank.POLL);
        ready("first", of("a"), () -> clock.addAndGet(BoardTurns.READ_WITHIN.toNanos()));
        ready("second", of("b"), () -> {});
        ready("third", of("c"), () -> {});

        held.release.countDown();
        ended();

        assertThat(ran).endsWith("poll", "third");
    }

    @Test
    void aSaveThatGivesItsTurnUpKeepsNoOtherOfItWaiting() throws Exception {
        // Harm: a save that waits for the adapter's cache keeps the others of its turn for ever.
        turns = new BoardTurns(2, clock::get);
        final Held held = new Held(BoardTurns.Rank.SAVE, "under way");
        final CountDownLatch otherEnded = new CountDownLatch(1);
        ready(
                "aside",
                of("a"),
                () -> {
                    turns.aside(
                            () -> {
                                await(otherEnded);
                                return null;
                            });
                    assertThat(turns.joined()).as("goes on alone").isNull();
                    ran.add("aside back");
                });
        ready(
                "other",
                of("b"),
                () -> {
                    java.util.Objects.requireNonNull(turns.joined()).read(() -> "answered");
                    otherEnded.countDown();
                });

        held.release.countDown();
        ended();

        assertThat(ran).endsWith("aside back").contains("other");
    }
}
