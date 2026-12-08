package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.fuin.porelo.planner.store.AgedHold;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Guards the refresh beside the saves: for what a save used, never for an idle project. */
@Timeout(20)
class HoldRefreshTest {

    private final AtomicLong nanos = new AtomicLong();

    private final AtomicInteger asks = new AtomicInteger();

    private final AtomicInteger drops = new AtomicInteger();

    private volatile RuntimeException failure = new IllegalStateException();

    private volatile boolean failing;

    private final AgedHold<String> hold =
            new AgedHold<>(
                    () -> {
                        asks.incrementAndGet();
                        if (failing) {
                            throw failure;
                        }
                        return "value";
                    },
                    Duration.ofSeconds(30),
                    nanos::get);

    private final List<String> said = new ArrayList<>();

    private final List<Runnable> started = new ArrayList<>();

    private final HoldRefresh refresh =
            new HoldRefresh(
                    List.of(HoldRefresh.Part.of(hold::refreshIn, hold::refresh)),
                    drops::incrementAndGet,
                    started::add,
                    length -> nanos.addAndGet(length.toNanos()),
                    said::add);

    @Test
    void aValueASaveUsedIsAskedAnewOnceAndTheThreadEnds() {
        // Harm: a save waiting for the helper since nobody renewed; or an idle project asking on.
        hold.ask();
        hold.current();
        refresh.used();
        assertThat(started).hasSize(1);
        started.getFirst().run();
        assertThat(asks.get()).as("renewed once, unused since").isEqualTo(2);
        assertThat(nanos.get()).as("at two thirds").isEqualTo(Duration.ofSeconds(20).toNanos());
        refresh.used();
        assertThat(started).as("an idle project starts nothing").hasSize(1);
        hold.current();
        refresh.used();
        assertThat(started).as("the next save starts again").hasSize(2);
    }

    @Test
    void aRefusedLoginDropsWhatIsHeldAsALockDoes() {
        // Harm: Git tells a locked helper only as a refused login, and saves write on past it.
        hold.ask();
        hold.current();
        refresh.used();
        failure = new StoreException.CredentialRefused("example-project");
        failing = true;
        started.getFirst().run();
        assertThat(drops.get()).isPositive();
    }

    @Test
    void anIdleProjectStartsNoThread() {
        // Harm: the helper asked for a project nobody saves in.
        hold.ask();
        refresh.used();
        assertThat(started).isEmpty();
    }

    @Test
    void twoSavesStartOneRefresh() {
        // Harm: two refreshes asking the helper at once.
        hold.ask();
        hold.current();
        refresh.used();
        hold.current();
        refresh.used();
        assertThat(started).hasSize(1);
    }

    @Test
    void aClosedProjectRefreshesNothing() {
        // Harm: the helper asked for a project that was closed.
        hold.ask();
        hold.current();
        refresh.used();
        refresh.close();
        started.getFirst().run();
        assertThat(asks.get()).isEqualTo(1);
        refresh.used();
        assertThat(started).as("none begins").hasSize(1);
    }

    @Test
    void aClosingEndsTheWait() throws Exception {
        // Harm: a thread left waiting for a project that was closed.
        final CountDownLatch waiting = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        final HoldRefresh slow =
                new HoldRefresh(
                        List.of(HoldRefresh.Part.of(hold::refreshIn, hold::refresh)),
                        drops::incrementAndGet,
                        task -> threads.add(Thread.ofVirtual().start(task)),
                        length -> {
                            waiting.countDown();
                            if (!new CountDownLatch(1)
                                    .await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "a latch never counted down was not counted down within 30 s");
                            }
                        });
        hold.ask();
        hold.current();
        slow.used();
        if (!waiting.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("waiting was not counted down within 30 s");
        }
        slow.close();
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("ended").isTrue();
        assertThat(asks.get()).isEqualTo(1);
    }

    @Test
    void aFailedRefreshIsSaidAtDebugWithoutItsWordsAndLeavesWhatIsHeld() {
        // Harm: a helper's words, which may hold a token, in the log; a refused save instead of one
        // that asks for itself.
        failure = new IllegalStateException("invented-token-0123456789");
        failedRefresh();
        assertThat(said).hasSize(1).noneMatch(line -> line.contains("invented"));
        assertThat(drops.get()).isZero();
        assertThat(hold.current()).isEqualTo("value");
    }

    @Test
    void aLockedRefreshDrops() {
        // Harm: a save writing after the refresh that saw the lock.
        failure = new StoreException.VaultLocked("https://github.com");
        failedRefresh();
        assertThat(drops.get()).isEqualTo(1);
    }

    private void failedRefresh() {
        hold.ask();
        hold.current();
        failing = true;
        refresh.used();
        started.getFirst().run();
        assertThat(asks.get()).as("asked once, not again").isEqualTo(2);
        assertThat(said).as("said once").hasSize(1);
    }
}
