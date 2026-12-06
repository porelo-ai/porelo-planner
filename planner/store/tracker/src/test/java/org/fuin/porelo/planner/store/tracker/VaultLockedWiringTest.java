package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedStores;
import org.junit.jupiter.api.Test;

/** Guards the way of a lock found as a project opens to the token held for GitHub. */
class VaultLockedWiringTest {

    @Test
    void aLockToldToTheStoresByKindDropsTheTokenOfTheGitHubOpener() {
        // Harm: a lock found as a project opens never reaches the held token, which is written
        // with.
        final AtomicInteger asks = new AtomicInteger();
        final TokenHold tokens =
                new TokenHold(origin -> "token-" + asks.incrementAndGet(), Duration.ofSeconds(30));
        final TrackedStores stores =
                TrackedStores.byKind(
                        Map.of(
                                GitHubStoreOpener.KIND,
                                new GitHubStoreOpener(
                                        tokens,
                                        states ->
                                                config -> {
                                                    throw new AssertionError("nothing is read");
                                                },
                                        () -> BoardWriter.NONE,
                                        Duration.ofSeconds(1))));
        assertThat(taken(tokens)).isEqualTo("token-1");
        assertThat(taken(tokens)).as("held").isEqualTo("token-1");

        stores.vaultLocked();

        assertThat(taken(tokens)).as("dropped, asked anew").isEqualTo("token-2");
    }

    private static String taken(final TokenHold tokens) {
        final CallHold call = Objects.requireNonNull(CallHold.open());
        try {
            return tokens.token(URI.create("https://github.com"));
        } finally {
            call.close();
        }
    }
}
