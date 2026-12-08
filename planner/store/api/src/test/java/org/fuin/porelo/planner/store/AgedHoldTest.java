package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Guards what is held across calls: never past its bound, and never again after a drop. */
@Timeout(20)
class AgedHoldTest {

    private static final Duration BOUND = Duration.ofSeconds(30);

    private final AtomicLong nanos = new AtomicLong(1_000L);

    private final AtomicInteger asks = new AtomicInteger();

    private final AgedHold<String> hold =
            new AgedHold<>(() -> "value-" + asks.incrementAndGet(), BOUND, nanos::get);

    @Test
    void aValueIsHeldForTheBoundFromTheStartOfItsAsk() {
        // Harm: a slow helper's answer lengthening how long a locked vault still lets writes by.
        final AgedHold<String> slow =
                new AgedHold<>(
                        () -> {
                            nanos.addAndGet(Duration.ofSeconds(8).toNanos());
                            return "value";
                        },
                        BOUND,
                        nanos::get);
        slow.ask();
        nanos.addAndGet(Duration.ofSeconds(22).toNanos());
        assertThat(slow.current()).as("30 seconds after the ask began").isEqualTo("value");
        nanos.addAndGet(1);
        assertThat(slow.current()).as("older than the bound").isNull();
    }

    @Test
    void anAskAlwaysReachesTheSourceAndRenews() {
        // Harm: a poll answered from what a save held.
        hold.ask();
        assertThat(hold.ask()).isEqualTo("value-2");
        assertThat(hold.current()).isEqualTo("value-2");
    }

    @Test
    void anAskThatFailsHoldsNothingNew() {
        // Harm: a failure answered for the bound.
        final AgedHold<String> failing =
                new AgedHold<>(
                        () -> {
                            throw new IllegalStateException("echo marker");
                        },
                        BOUND,
                        nanos::get);
        assertThatThrownBy(failing::ask).isInstanceOf(IllegalStateException.class);
        assertThat(failing.current()).isNull();
    }

    @Test
    void anAskBegunBeforeADropAnswersItsCallerAndHoldsNothing() throws Exception {
        // Harm: a token from before a lock put back by an ask that was under way.
        whileAsking(AgedHold::drop);
    }

    @Test
    void anAskBegunBeforeAClosingHoldsNothing() throws Exception {
        // Harm: a token held after the project or the planner was closed.
        whileAsking(AgedHold::close);
    }

    private void whileAsking(final java.util.function.Consumer<AgedHold<String>> end)
            throws Exception {
        final CountDownLatch asking = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AgedHold<String> slow =
                new AgedHold<>(
                        () -> {
                            asking.countDown();
                            await(go);
                            return "before";
                        },
                        BOUND,
                        nanos::get);
        final CompletableFuture<String> asked = CompletableFuture.supplyAsync(slow::ask);
        await(asking);
        end.accept(slow);
        go.countDown();
        assertThat(asked.get(10, TimeUnit.SECONDS)).as("its own caller").isEqualTo("before");
        assertThat(slow.current()).as("nothing held").isNull();
    }

    @Test
    void theSourceIsAskedByOneCallerAtATime() throws Exception {
        // Harm: two helpers run at once, and the older answer held over the newer.
        final AtomicInteger within = new AtomicInteger();
        final AtomicInteger most = new AtomicInteger();
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AgedHold<String> slow =
                new AgedHold<>(
                        () -> {
                            most.accumulateAndGet(within.incrementAndGet(), Math::max);
                            first.countDown();
                            await(go);
                            within.decrementAndGet();
                            return "value";
                        },
                        BOUND,
                        nanos::get);
        final Thread one = Thread.ofPlatform().start(slow::ask);
        await(first);
        final Thread two = Thread.ofPlatform().start(slow::ask);
        while (two.getState() != Thread.State.WAITING && within.get() < 2) {
            // Ends as the second caller waits for the first, or is let in beside it.
            Thread.onSpinWait();
        }
        go.countDown();
        if (!one.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("one did not end within 30 s");
        }
        if (!two.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("two did not end within 30 s");
        }
        assertThat(most.get()).as("asks at once").isEqualTo(1);
    }

    @Test
    void aClosedHoldOnlyPassesAsksThrough() {
        // Harm: a token held by a planner that stops.
        hold.ask();
        hold.close();
        assertThat(hold.current()).as("dropped").isNull();
        assertThat(hold.ask()).as("passed through").isEqualTo("value-2");
        assertThat(hold.current()).as("not held").isNull();
    }

    @Test
    void aRefreshIsDueAtTwoThirdsOfTheBoundAndOnlyForAValueUsedSinceItsAsk() {
        // Harm: the helper asked again and again for a project nobody saves in.
        hold.ask();
        assertThat(hold.refreshIn()).as("unused").isNull();
        hold.refresh();
        assertThat(asks.get()).as("no ask while unused").isEqualTo(1);
        hold.current();
        assertThat(hold.refreshIn()).isEqualTo(Duration.ofSeconds(20));
        hold.refresh();
        assertThat(asks.get()).as("not due yet").isEqualTo(1);
        nanos.addAndGet(Duration.ofSeconds(20).toNanos());
        assertThat(hold.refreshIn()).isEqualTo(Duration.ZERO);
        hold.refresh();
        hold.refresh();
        assertThat(asks.get()).as("asked once").isEqualTo(2);
        assertThat(hold.refreshIn()).as("unused since").isNull();
    }

    @Test
    void theTextFormNamesNoValue() {
        // Harm: a token in a log line that names the hold.
        hold.ask();
        assertThat(hold.toString()).doesNotContain("value-1");
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("waited too long");
            }
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
