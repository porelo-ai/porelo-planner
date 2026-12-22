package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.PlannerAbsence;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The time the planner last ran tells the next start how long it was away. */
class KeptTimeTest {

    private static final Instant T0 = Instant.parse("2026-12-17T22:00:00Z");

    private Path directory;

    @BeforeEach
    void ownDirectory() throws IOException {
        directory = RuntimeDirectories.create();
    }

    @AfterEach
    void delete() throws IOException {
        RuntimeDirectories.delete(directory);
    }

    private KeptTime started(final Instant now, final Duration every) {
        return new KeptTime(
                PrivateFiles.ofSystem(),
                Map.of(),
                directory.toString(),
                Clock.fixed(now, ZoneOffset.UTC),
                every);
    }

    private Path file() {
        final PrivateFiles files = PrivateFiles.ofSystem();
        return files.directories(
                        directory,
                        true,
                        PrivateFiles.Kind.STATE,
                        files.steps(PrivateFiles.Kind.STATE))
                .resolve(KeptTime.FILE);
    }

    @Test
    void aStartAfterACleanStopKnowsTheTimeBetweenAndTheFirstStartKnowsNone() throws Exception {
        // Harm: a night without the planner is not told, or a first start tells one that never
        // was.
        final KeptTime first = started(T0, Duration.ofHours(1));
        assertThat(first.absence()).as("nothing kept yet").isNull();
        first.start();
        first.stop();

        assertThat(Files.readString(file())).as("the time alone").isEqualTo(T0 + "\n");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file())))
                .as("the account's alone")
                .isEqualTo("rw-------");
        final Instant morning = T0.plus(Duration.ofHours(8));
        final PlannerAbsence away =
                Objects.requireNonNull(started(morning, Duration.ofHours(1)).absence(), "away");
        assertThat(away.change())
                .isEqualTo(Map.of("from", T0.toString(), "to", morning.toString()));
    }

    @Test
    void aClockSetBackAndAFileThatHoldsNoTimeLeaveNoAbsence() throws Exception {
        // Harm: an absence of negative length, or a planner that does not start over a torn file.
        Files.writeString(file(), T0 + "\n");
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-------"));

        assertThat(started(T0.plusSeconds(60), Duration.ofHours(1)).absence())
                .as("the file is read")
                .isNotNull();
        assertThat(started(T0.minusSeconds(60), Duration.ofHours(1)).absence())
                .as("the clock set back")
                .isNull();
        assertThat(started(T0, Duration.ofHours(1)).absence()).as("no time between").isNull();
        Files.writeString(file(), "2026-12-17T2");
        assertThat(started(T0, Duration.ofHours(1)).absence()).as("a torn file").isNull();
    }

    @Test
    void aStartThatFailsBeforeItRunsLeavesTheTimeOfTheOneBefore() throws Exception {
        // Harm: a planner that failed to start once hides the night it was away.
        Files.writeString(file(), T0 + "\n");
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-------"));

        final KeptTime failed = started(T0.plusSeconds(600), Duration.ofHours(1));
        assertThat(failed.absence()).as("the file is read").isNotNull();
        failed.stop();

        assertThat(Files.readString(file())).as("the time before").isEqualTo(T0 + "\n");
    }

    @Test
    void theTimeIsKeptWhileThePlannerRunsSoAStopWithoutAWordIsKnownToo() throws Exception {
        // Harm: a computer that lost its power tells no absence.
        final KeptTime running = started(T0, Duration.ofMillis(5));
        running.start();
        try {
            final long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!Files.exists(file()) && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertThat(file()).as("written without a stop").exists();
        } finally {
            running.stop();
        }
    }
}
