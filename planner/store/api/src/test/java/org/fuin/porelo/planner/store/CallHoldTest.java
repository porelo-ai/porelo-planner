package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Guards what one call holds: Porelo's helper is asked once per value within a call, never for a
 * value kept past the call's end, and a refusal is asked again.
 */
class CallHoldTest {

    @Test
    void aValueHeldLongerThanTenSecondsIsFetchedAnew() {
        // Harm: a call that waited for a lock answered from a token or files read before the
        // person locked the vault or changed the files.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final AtomicLong nanos = new AtomicLong(1_000L);
        final CallHold hold = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            assertThat(CallHold.held("settings", fetch)).isEqualTo("value-1");
            nanos.addAndGet(TimeUnit.SECONDS.toNanos(10));
            assertThat(CallHold.held("settings", fetch))
                    .as("ten seconds old, still held")
                    .isEqualTo("value-1");
            nanos.addAndGet(1);
            assertThat(CallHold.held("settings", fetch))
                    .as("older than ten seconds, fetched anew")
                    .isEqualTo("value-2");
            assertThat(CallHold.held("settings", fetch))
                    .as("the new value held from its own fetch")
                    .isEqualTo("value-2");
        } finally {
            hold.close();
        }
    }

    @Test
    void aValueIsFetchedOnceWithinACall() {
        // Harm: every forge call of a save waits almost a second for the helper again.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(CallHold.held("settings", fetch)).isEqualTo("value-1");
            assertThat(CallHold.held("settings", fetch))
                    .as("the second ask answered from the call")
                    .isEqualTo("value-1");
            assertThat(CallHold.held("other", fetch))
                    .as("another key fetched for itself")
                    .isEqualTo("value-2");
        } finally {
            hold.close();
        }
        assertThat(fetches.get()).as("one fetch per key").isEqualTo(2);
    }

    @Test
    void aClosedCallForgetsEveryValue() {
        // Harm: a token or project files held past the call that asked for them.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final CallHold first = Objects.requireNonNull(CallHold.open());
        CallHold.held("settings", fetch);
        first.close();

        assertThat(CallHold.held("settings", fetch))
                .as("outside a call the value is fetched anew")
                .isEqualTo("value-2");
        final CallHold second = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(CallHold.held("settings", fetch))
                    .as("the next call starts with nothing held")
                    .isEqualTo("value-3");
        } finally {
            second.close();
        }
    }

    @Test
    void aCallInsideAnotherAddsToTheOuterOne() {
        // Harm: an inner save's end forgetting what the outer call still uses, or asking again.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final CallHold outer = Objects.requireNonNull(CallHold.open());
        try {
            CallHold.held("settings", fetch);
            assertThat(CallHold.open()).as("no second hold while one is open").isNull();
            assertThat(CallHold.held("settings", fetch))
                    .as("the inner ask answered from the outer call")
                    .isEqualTo("value-1");
        } finally {
            outer.close();
        }
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void workRunOutsideTheCallAsksAnewAndLeavesTheCallOpen() {
        // Harm: a reload or poll made within a call answered by the call, so a lock is not seen.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            CallHold.held("settings", fetch);
            assertThat(CallHold.outside(() -> CallHold.held("settings", fetch)))
                    .as("asked anew")
                    .isEqualTo("value-2");
            assertThat(CallHold.held("settings", fetch)).as("still held").isEqualTo("value-1");
        } finally {
            hold.close();
        }
    }

    @Test
    void onlyAWaitLongerThanTheBoundStartsTheCallsValuesAnew() {
        // Harm: a call that waited behind another writer saving under values from before; or every
        // save, which all take the lock, asking again.
        final AtomicInteger fetches = new AtomicInteger();
        final Supplier<String> fetch = () -> "value-" + fetches.incrementAndGet();
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            CallHold.held("settings", fetch);
            CallHold.waited(CallHold.LONG_WAIT.toNanos());
            assertThat(CallHold.held("settings", fetch)).as("held").isEqualTo("value-1");
            CallHold.waited(CallHold.LONG_WAIT.toNanos() + 1);
            assertThat(CallHold.held("settings", fetch)).as("anew").isEqualTo("value-2");
        } finally {
            hold.close();
        }
    }

    @Test
    void theTokensHandedOutAreGoneWithTheCallAndInNoTextForm() {
        // Harm: a token kept past its call, or shown by a log line of the hold.
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            CallHold.handed("invented-token");
            assertThat(CallHold.handedOut()).containsExactly("invented-token");
            assertThat(hold.toString()).doesNotContain("invented-token");
        } finally {
            hold.close();
        }
        assertThat(hold.tokens()).as("kept by the closed call").isEmpty();
        assertThat(CallHold.handedOut()).as("after the call").isEmpty();
        final CallHold next = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(CallHold.handedOut()).as("the next call").isEmpty();
        } finally {
            next.close();
        }
    }

    @Test
    void theTokensOfWorkOutsideACallEndWithItOutsideAndAreKeptByTheCallAround() {
        // Harm: a read's token left in its words, or kept on a thread that serves others next.
        CallHold.outside(
                () -> {
                    CallHold.handed("invented-outer");
                    CallHold.outside(
                            () -> {
                                assertThat(CallHold.handedOut()).as("its own").isEmpty();
                                CallHold.handed("invented-inner");
                                return CallHold.noting(() -> true);
                            });
                    assertThat(CallHold.handedOut())
                            .as("the work around")
                            .containsExactly("invented-outer", "invented-inner");
                    return true;
                });
        assertThat(CallHold.handedOut()).as("after the work").isEmpty();
        CallHold.handed("invented-unscoped");
        assertThat(CallHold.handedOut()).as("outside any work").isEmpty();

        final CallHold call = Objects.requireNonNull(CallHold.open());
        try {
            CallHold.outside(
                    () -> {
                        CallHold.handed("invented-read");
                        assertThat(CallHold.isOpen()).as("outside the call").isFalse();
                        return true;
                    });
            assertThat(CallHold.handedOut()).as("the call").containsExactly("invented-read");
        } finally {
            call.close();
        }
        assertThat(CallHold.handedOut()).as("after the call").isEmpty();
    }
}
