package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The record of callers' keys across a stop and once it is full. */
class KeptKeysTest {

    private static final Instant NOW = Instant.parse("2026-05-06T07:08:09Z");

    private static final String GROUP = "a0000000-0000-4000-8000-000000000001";

    @TempDir Path state;

    private Path directory;

    @BeforeEach
    void ownDirectory() throws Exception {
        directory = Files.createDirectory(state.resolve("project"));
        Files.setPosixFilePermissions(
                directory, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    }

    private KeptKeys opened(final boolean late, final Instant at) {
        return KeptKeys.opened(
                "alpha",
                directory,
                new DurableFile(PrivateFiles.ofSystem()),
                Clock.fixed(at, ZoneOffset.UTC),
                late);
    }

    private static KeptKeys.Call free(final KeptKeys.Taken taken) {
        assertThat(taken).as("the key taken").isInstanceOf(KeptKeys.Taken.Free.class);
        return ((KeptKeys.Taken.Free) taken).call();
    }

    @Test
    void aKeyWhoseGroupWasHandedOnBeforeAStopIsNeverTakenForFree() {
        // Harm: the planner stops after the tracker wrote and before it answered, and the caller's
        // second call writes the save again.
        free(opened(false, NOW).take("k", "", "p")).hands(GROUP);

        final KeptKeys after = opened(true, NOW);

        assertThat(after.take("k", "", "p")).isInstanceOf(KeptKeys.Taken.Untold.class);
        assertThat(after.take("k", "", "other")).isInstanceOf(KeptKeys.Taken.Reused.class);
    }

    @Test
    void aKeyStoppedBeforeAnythingWasHandedOnIsMadeNow() {
        // Harm: a save of which nothing was sent is refused under its key for good.
        free(opened(false, NOW).take("k", "", "p"));

        free(opened(true, NOW).take("k", "", "p"));
    }

    @Test
    void anAnswerTooLargeToBeReadAgainNeitherShutsTheProjectNorFreesItsKey() {
        // Harm: one large answer keeps the project from opening after the next start.
        final KeptKeys.Call call = free(opened(false, NOW).take("k", "", "p"));
        call.hands(GROUP);
        call.wrote();

        call.ends(200, "application/json", "x".repeat(5 * 1024 * 1024), group -> true);

        assertThat(opened(true, NOW).take("k", "", "p")).isInstanceOf(KeptKeys.Taken.Untold.class);
    }

    @Test
    void aRefusalBesideSomethingWrittenKeepsItsKey() {
        // Harm: a call partly written is refused, its key is free, and the part is written twice.
        final KeptKeys keys = opened(false, NOW);
        final KeptKeys.Call call = free(keys.take("k", "", "p"));
        call.hands(GROUP);
        call.wrote();
        call.ends(502, "application/problem+json", "{}", group -> false);

        assertThat(keys.take("k", "", "p")).isInstanceOf(KeptKeys.Taken.Answered.class);
    }

    @Test
    void aNameThatLeftIsToldFromOneThatNeverCameAlsoAfterAStop() {
        // Harm: a save written long ago is told as never taken, so its caller writes it again.
        final KeptKeys before = opened(false, NOW);
        before.left(List.of(GROUP));
        before.close();

        final KeptKeys after = opened(true, NOW);

        assertThat(after.absent(GROUP)).isEqualTo(KeptKeys.Absent.LEFT);
        assertThat(after.absent("never")).isEqualTo(KeptKeys.Absent.NEVER);
    }

    @Test
    void whatCameBeforeTheRecordBeganIsNotToldAsNeverTaken() {
        // Harm: a save an older planner took and let go is told as never taken and written again.
        assertThat(opened(true, NOW).absent(GROUP)).isEqualTo(KeptKeys.Absent.UNKNOWN);

        assertThat(opened(true, NOW.plus(Duration.ofDays(2))).absent(GROUP))
                .as("once nobody asks for such a save any more")
                .isEqualTo(KeptKeys.Absent.NEVER);
    }

    @Test
    void theOldestKeyThatLeavesIsRemembered() {
        // Harm: the record grows without end, or a key let go passes as one never used.
        final KeptKeys keys = KeptKeys.inMemory("alpha", Clock.tickMillis(ZoneOffset.UTC));
        for (int i = 0; i <= KeptKeys.MOST; i++) {
            free(keys.take("k" + i, "", "p")).ends(200, "", "", group -> false);
        }

        assertThat(keys.names()).hasSize(KeptKeys.MOST).doesNotContain("k0");
        assertThat(keys.absent("k0")).isEqualTo(KeptKeys.Absent.LEFT);
        assertThat(keys.take("k0", "", "p"))
                .as("the key sent again, whose save may stand")
                .isInstanceOf(KeptKeys.Taken.Left.class);
    }

    @Test
    void aSaveLeavesWhileACallEndsAndNeitherWaitsForTheOther() throws Exception {
        // Harm: a call that ends asks the outbox while the outbox lets a save go and tells it
        // here; each waits for the other, and the project's saves stand still for good.
        final KeptKeys keys = opened(false, NOW);
        final KeptKeys.Call call = free(keys.take("k", "", "p"));
        call.hands(GROUP);
        final java.util.concurrent.atomic.AtomicBoolean told =
                new java.util.concurrent.atomic.AtomicBoolean();

        call.ends(
                503,
                "",
                "",
                group -> {
                    final Thread outbox =
                            Thread.ofVirtual().start(() -> keys.left(List.of("another")));
                    try {
                        told.set(outbox.join(Duration.ofSeconds(5)));
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                });

        assertThat(told).as("the save let go while the call ended").isTrue();
        assertThat(keys.absent("another")).isEqualTo(KeptKeys.Absent.LEFT);
    }

    @Test
    void aRecordThatClosedWritesNothingOverTheOneOpenedSince() {
        // Harm: a call of the project as it was before frees the key of a save made since, which
        // is then written again after the next start.
        final KeptKeys before = opened(false, NOW);
        final KeptKeys.Call late = free(before.take("k", "", "p"));
        before.close();
        final KeptKeys since = opened(true, NOW);
        free(since.take("k", "", "p")).hands(GROUP);

        late.ends(503, "", "", group -> false);

        assertThat(opened(true, NOW).take("k", "", "p")).isInstanceOf(KeptKeys.Taken.Untold.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> late.hands("another"))
                .as("a group handed on after the close")
                .isInstanceOf(RuntimeException.class);
    }
}
