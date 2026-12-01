package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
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

    private static final URI GITHUB = URI.create("https://github.com");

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
    void aFreshAskTellsTheSourceNoRefusal() {
        // Harm: a check of the vault's state taken by the source as the forge refusing its token.
        final AtomicInteger refusals = new AtomicInteger();
        final TokenSource tokens =
                CallHold.tokens(
                        new TokenSource() {
                            @Override
                            public String token(final URI origin) {
                                return "invented-token";
                            }

                            @Override
                            public void refused(final URI origin) {
                                refusals.incrementAndGet();
                            }
                        });
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            tokens.token(GITHUB);
            tokens.fresh(GITHUB);
        } finally {
            hold.close();
        }
        assertThat(refusals.get()).as("no refusal passed on").isZero();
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
    void aFetchThatFailsIsAskedAgain() {
        // Harm: a locked vault's refusal answered for the rest of a call the person unlocked in.
        final AtomicInteger fetches = new AtomicInteger();
        final TokenSource source =
                origin -> {
                    if (fetches.incrementAndGet() == 1) {
                        throw new StoreException.NoForgeAccess(origin.toString(), null);
                    }
                    return "invented-token";
                };
        final TokenSource tokens = CallHold.tokens(source);
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            assertThatThrownBy(() -> tokens.token(GITHUB))
                    .isInstanceOf(StoreException.NoForgeAccess.class);
            assertThat(tokens.token(GITHUB)).as("asked again").isEqualTo("invented-token");
            assertThat(tokens.token(GITHUB)).as("then held").isEqualTo("invented-token");
        } finally {
            hold.close();
        }
        assertThat(fetches.get()).as("the refusal and one token").isEqualTo(2);
    }

    @Test
    void aFreshAskReachesTheSourceAndTellsAVaultLockedWithinTheCall() {
        // Harm: a vault locked while a call runs told by the token the call held before the lock.
        final AtomicInteger fetches = new AtomicInteger();
        final TokenSource tokens =
                CallHold.tokens(
                        origin -> {
                            if (fetches.incrementAndGet() > 1) {
                                throw new StoreException.VaultLocked(origin.toString());
                            }
                            return "invented-token";
                        });
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(GITHUB)).isEqualTo("invented-token");
            assertThatThrownBy(() -> tokens.fresh(GITHUB))
                    .as("the source asked past the hold")
                    .isInstanceOf(StoreException.VaultLocked.class);
            assertThatThrownBy(() -> tokens.token(GITHUB))
                    .as("the token held before is dropped")
                    .isInstanceOf(StoreException.VaultLocked.class);
        } finally {
            hold.close();
        }
    }

    @Test
    void aRefusedTokenIsAskedAgainWithinTheCall() {
        // Harm: a token the forge refused sent again by every later write of the same call.
        final AtomicInteger fetches = new AtomicInteger();
        final TokenSource tokens = CallHold.tokens(origin -> "token-" + fetches.incrementAndGet());
        final URI other = URI.create("https://forge.example.org");
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(GITHUB)).isEqualTo("token-1");
            assertThat(tokens.token(other)).isEqualTo("token-2");
            tokens.refused(GITHUB);
            assertThat(tokens.token(GITHUB)).as("asked anew").isEqualTo("token-3");
            assertThat(tokens.token(other)).as("another forge's kept").isEqualTo("token-2");
        } finally {
            hold.close();
        }
    }

    @Test
    void withoutACallEveryAskFetches() {
        // Harm: a look or a poll answered from a token or files read before it.
        final AtomicInteger fetches = new AtomicInteger();
        final TokenSource tokens = CallHold.tokens(origin -> "token-" + fetches.incrementAndGet());

        tokens.token(GITHUB);
        tokens.token(GITHUB);

        assertThat(fetches.get()).as("each ask reached the source").isEqualTo(2);
    }

    @Test
    void eachForgeHasItsOwnToken() {
        // Harm: one forge's token sent to another.
        final AtomicInteger fetches = new AtomicInteger();
        final TokenSource tokens =
                CallHold.tokens(origin -> origin.getHost() + "-" + fetches.incrementAndGet());
        final CallHold hold = Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(GITHUB)).isEqualTo("github.com-1");
            assertThat(tokens.token(URI.create("https://forge.example.org")))
                    .as("another origin asked for itself")
                    .isEqualTo("forge.example.org-2");
            assertThat(tokens.token(GITHUB)).as("the first held").isEqualTo("github.com-1");
        } finally {
            hold.close();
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
}
