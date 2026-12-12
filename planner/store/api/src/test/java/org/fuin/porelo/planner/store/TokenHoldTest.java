package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Guards the token held across saves: taken by saves alone, for at most its bound, and dropped by a
 * refusal, a locked answer, a closed project and the planner's stop.
 */
@Timeout(20)
class TokenHoldTest {

    private static final URI GITHUB = URI.create("https://github.com");

    private static final URI OTHER = URI.create("https://forge.example.org");

    private static final Duration BOUND = Duration.ofSeconds(30);

    private final AtomicLong nanos = new AtomicLong(1_000L);

    private final AtomicInteger asks = new AtomicInteger();

    private final AtomicInteger refusals = new AtomicInteger();

    private volatile @Nullable RuntimeException answer;

    private final TokenSource source =
            new TokenSource() {
                @Override
                public String token(final URI origin) {
                    final RuntimeException failure = answer;
                    final int ask = asks.incrementAndGet();
                    if (failure != null) {
                        throw failure;
                    }
                    return origin.getHost() + "-" + ask;
                }

                @Override
                public void refused(final URI origin) {
                    refusals.incrementAndGet();
                }
            };

    private final TokenHold tokens = new TokenHold(source, BOUND, nanos::get);

    private <T> T saving(final Supplier<T> work) {
        final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            return work.get();
        } finally {
            call.close();
        }
    }

    private String save() {
        return saving(() -> tokens.token(GITHUB));
    }

    @Test
    void aSaveTakesTheTokenAnEarlierSaveAskedForUntilTheBound() {
        // Harm: every save waits almost a second for the helper; or writes past the bound.
        assertThat(save()).isEqualTo("github.com-1");
        nanos.addAndGet(BOUND.toNanos());
        assertThat(save()).as("as old as the bound").isEqualTo("github.com-1");
        nanos.addAndGet(1);
        assertThat(save()).as("older, asked anew").isEqualTo("github.com-2");
    }

    @Test
    void aPollAsksTheSourceAndRenewsWhatIsHeld() {
        // Harm: a lock not seen by the poll that would tell it.
        save();
        assertThat(tokens.token(GITHUB)).as("past the hold").isEqualTo("github.com-2");
        nanos.addAndGet(BOUND.toNanos());
        assertThat(save()).as("renewed").isEqualTo("github.com-2");
    }

    @Test
    void aFreshAskReachesTheSourceRenewsAndTellsNoRefusal() {
        // Harm: the vault's check answered from the hold, or taken as the forge refusing its token.
        save();
        assertThat(saving(() -> tokens.fresh(GITHUB))).isEqualTo("github.com-2");
        assertThat(save()).as("renewed").isEqualTo("github.com-2");
        assertThat(refusals.get()).isZero();
    }

    @Test
    void aFreshAskThatFailsLeavesNothingHeld() {
        // Harm: a token the helper no longer lends written with.
        save();
        answer = new StoreException.NoForgeAccess(GITHUB.toString(), null);
        assertThatThrownBy(() -> tokens.fresh(GITHUB))
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThatThrownBy(this::save).isInstanceOf(StoreException.NoForgeAccess.class);
    }

    @Test
    void aRefusedTokenIsAskedAgainWithinTheCallAndAnotherForgesKept() {
        // Harm: a token the forge refused sent again by every later write.
        saving(
                () -> {
                    assertThat(tokens.token(GITHUB)).isEqualTo("github.com-1");
                    assertThat(tokens.token(OTHER)).isEqualTo("forge.example.org-2");
                    tokens.refused(GITHUB);
                    assertThat(tokens.token(GITHUB)).as("anew").isEqualTo("github.com-3");
                    assertThat(tokens.token(OTHER)).as("kept").isEqualTo("forge.example.org-2");
                    return "";
                });
        assertThat(refusals.get()).as("passed on").isEqualTo(1);
    }

    @Test
    void anOriginWithItsOwnPortIsHeldApartFromTheHostsDefaultPort() {
        // Harm: a token held for one port of a host sent to another port of it, which is another
        // service; or one port's refusal dropping the other's token.
        final URI plain = URI.create("https://ghe.example");
        final URI ported = URI.create("https://ghe.example:8443");
        saving(
                () -> {
                    assertThat(tokens.token(plain)).isEqualTo("ghe.example-1");
                    assertThat(tokens.token(ported)).as("asked apart").isEqualTo("ghe.example-2");
                    tokens.refused(ported);
                    assertThat(tokens.token(plain)).as("kept").isEqualTo("ghe.example-1");
                    assertThat(tokens.token(ported)).as("anew").isEqualTo("ghe.example-3");
                    return "";
                });
    }

    @Test
    void aSavesOwnLockedAnswerDropsEveryForgesToken() {
        // Harm: a forge whose token is held written to after the vault was found locked.
        saving(() -> tokens.token(OTHER));
        lockedBy(this::save);
        assertThatThrownBy(() -> saving(() -> tokens.token(OTHER)))
                .isInstanceOf(StoreException.VaultLocked.class);
    }

    @Test
    void aPollsLockedAnswerDropsEveryForgesToken() {
        // Harm: a save writing after the poll that saw the lock.
        save();
        lockedBy(() -> tokens.token(OTHER));
        assertThatThrownBy(this::save).isInstanceOf(StoreException.VaultLocked.class);
    }

    @Test
    void aFreshAsksLockedAnswerDropsEveryForgesToken() {
        // Harm: a save writing after the check of the vault that saw the lock.
        save();
        lockedBy(() -> tokens.fresh(OTHER));
        assertThatThrownBy(this::save).isInstanceOf(StoreException.VaultLocked.class);
    }

    @Test
    void aRefreshsLockedAnswerDropsEveryForgesToken() {
        // Harm: a save writing after the refresh that saw the lock.
        saving(() -> tokens.token(OTHER));
        save();
        save();
        nanos.addAndGet(Duration.ofSeconds(20).toNanos());
        lockedBy(
                () -> {
                    tokens.refresh(GITHUB);
                    return "";
                });
        assertThatThrownBy(() -> saving(() -> tokens.token(OTHER)))
                .isInstanceOf(StoreException.VaultLocked.class);
    }

    private void lockedBy(final Supplier<String> ask) {
        answer = new StoreException.VaultLocked(GITHUB.toString());
        assertThatThrownBy(ask::get).isInstanceOf(StoreException.VaultLocked.class);
    }

    @Test
    void everyLockedAnswerWithinOneBoundDropsTheToken() {
        // Harm: the second lock of a vault unlocked in between letting writes by for the bound.
        save();
        for (int round = 0; round < 2; round++) {
            lockedBy(() -> tokens.token(GITHUB));
            assertThatThrownBy(this::save).isInstanceOf(StoreException.VaultLocked.class);
            answer = null;
            assertThat(save()).as("unlocked").startsWith("github.com-");
        }
    }

    @Test
    void aLockToldFromElsewhereDropsTheTokenEachTime() {
        // Harm: a lock only Git's helper saw leaving the token held.
        save();
        tokens.locked();
        assertThat(save()).isEqualTo("github.com-2");
        tokens.locked();
        assertThat(save()).isEqualTo("github.com-3");
    }

    @Test
    void aClosedProjectDropsTheToken() {
        // Harm: a token held for a project nobody has open.
        save();
        tokens.dropped();
        assertThat(save()).isEqualTo("github.com-2");
    }

    @Test
    void aStoppedPlannerHoldsNothingForAForgeItKnewOrANewOne() {
        // Harm: a token kept by a planner that ends.
        save();
        tokens.close();
        assertThat(save()).isEqualTo("github.com-2");
        assertThat(save()).as("the known forge").isEqualTo("github.com-3");
        saving(() -> tokens.token(OTHER));
        assertThat(saving(() -> tokens.token(OTHER)))
                .as("a new forge")
                .isEqualTo("forge.example.org-5");
    }

    @Test
    void anAskAnotherThreadsLockOvertookHoldsNothingForTheCallEither() throws Exception {
        // Harm: a call writing on with the token of an ask begun before the lock.
        final CountDownLatch asking = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicInteger slowAsks = new AtomicInteger();
        final TokenHold slow =
                new TokenHold(
                        origin -> {
                            final int ask = slowAsks.incrementAndGet();
                            if (ask == 1) {
                                asking.countDown();
                                try {
                                    if (!go.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "go was not counted down within 30 s");
                                    }
                                } catch (final InterruptedException e) {
                                    throw new AssertionError(e);
                                }
                            }
                            return "token-" + ask;
                        },
                        BOUND,
                        nanos::get);
        final CompletableFuture<String> second =
                CompletableFuture.supplyAsync(
                        () ->
                                saving(
                                        () -> {
                                            slow.token(GITHUB);
                                            return slow.token(GITHUB);
                                        }));
        if (!asking.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("asking was not counted down within 30 s");
        }
        slow.locked();
        go.countDown();
        assertThat(second.get(10, TimeUnit.SECONDS)).as("asked anew").isEqualTo("token-2");
    }

    @Test
    void aCallNeverLengthensAShortBound() {
        // Harm: the call's own ten seconds letting writes by past the bound the person set.
        final TokenHold brief = new TokenHold(source, Duration.ofSeconds(2), nanos::get);
        saving(
                () -> {
                    assertThat(brief.token(GITHUB)).isEqualTo("github.com-1");
                    nanos.addAndGet(Duration.ofSeconds(2).toNanos() + 1);
                    assertThat(brief.token(GITHUB)).isEqualTo("github.com-2");
                    return "";
                });
    }

    @Test
    void whereNothingIsHeldACallAsksOnce() {
        // Harm: every forge call of a save waits for the helper again.
        tokens.close();
        saving(
                () -> {
                    tokens.token(GITHUB);
                    tokens.token(GITHUB);
                    return "";
                });
        assertThat(asks.get()).isEqualTo(1);
    }

    @Test
    void anAskThatFailsIsAskedAgain() {
        // Harm: a locked vault's refusal answered after the person unlocked.
        saving(
                () -> {
                    lockedBy(() -> tokens.token(GITHUB));
                    answer = null;
                    assertThat(tokens.token(GITHUB)).isEqualTo("github.com-2");
                    assertThat(tokens.token(GITHUB)).as("then held").isEqualTo("github.com-2");
                    return "";
                });
    }

    @Test
    void theCallKnowsTheTokensItCarriedToScrubThem() {
        // Harm: a failed call's token left in its words since a later one was scrubbed instead.
        saving(
                () -> {
                    tokens.token(GITHUB);
                    tokens.refused(GITHUB);
                    tokens.token(GITHUB);
                    assertThat(CallHold.handedOut())
                            .containsExactly("github.com-1", "github.com-2");
                    return "";
                });
    }

    @Test
    void theTextFormNamesNoToken() {
        // Harm: a token in a log line that names the hold.
        save();
        assertThat(tokens.toString()).doesNotContain("github.com-1");
    }

    @Test
    void whatACallAsksOnceIsKeptUntilItEndsAndNoLongerUnlessItFailed() {
        // Harm: a long call asks again for each issue it makes, or the login of one call's token
        // is taken for another call's.
        final AtomicLong now = new AtomicLong();
        final AtomicInteger asks = new AtomicInteger();
        final CallHold call = Objects.requireNonNull(CallHold.open(now::get));
        try {
            assertThatThrownBy(
                            () ->
                                    CallHold.once(
                                            "login",
                                            () -> {
                                                throw new IllegalStateException("no answer");
                                            }))
                    .as("a failed ask")
                    .isInstanceOf(IllegalStateException.class);
            assertThat(CallHold.once("login", asks::incrementAndGet)).isEqualTo(1);
            now.addAndGet(CallHold.LONGEST.toNanos() * 10);
            CallHold.waited(CallHold.LONG_WAIT.toNanos() * 2);
            assertThat(CallHold.once("login", asks::incrementAndGet))
                    .as("kept in a long call")
                    .isEqualTo(1);
            assertThat(CallHold.once("other", asks::incrementAndGet)).as("its own").isEqualTo(2);
        } finally {
            call.close();
        }
        assertThat(CallHold.once("login", asks::incrementAndGet)).as("outside").isEqualTo(3);
        final CallHold next = Objects.requireNonNull(CallHold.open(now::get));
        try {
            assertThat(CallHold.once("login", asks::incrementAndGet)).as("next").isEqualTo(4);
        } finally {
            next.close();
        }
    }
}
