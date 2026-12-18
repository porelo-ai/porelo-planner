package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.features.FeatureLocks;
import org.fuin.porelo.planner.core.features.FeatureLocks.Feature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The locks against another process that tries them as a feature's removal does. */
@EnabledOnOs(OS.LINUX)
class FileFeatureLocksTest {

    @TempDir Path directory;

    private Path lock;

    private Path records;

    private FileFeatureLocks locks;

    @BeforeEach
    void aFeatureInstalled() throws Exception {
        lock = Files.createFile(directory.resolve("matrix.lock"));
        records = Files.createDirectory(directory.resolve("matrix.d"));
        locks = new FileFeatureLocks(directory);
    }

    /** Whether a removal could begin now: 0 when it takes the lock, 1 when somebody holds it. */
    private int removal() throws Exception {
        final Process flock =
                new ProcessBuilder("flock", "-x", "-n", lock.toString(), "true")
                        .inheritIO()
                        .start();
        assertThat(flock.waitFor(10, TimeUnit.SECONDS)).as("flock answers").isTrue();
        return flock.exitValue();
    }

    private List<Path> recorded() throws Exception {
        try (Stream<Path> files = Files.list(records)) {
            return files.toList();
        }
    }

    private FeatureLocks.Hold held(final String why) {
        final FeatureLocks.Outcome outcome = locks.hold(Feature.MATRIX, why);
        assertThat(outcome).as("taken").isInstanceOf(FeatureLocks.Held.class);
        return ((FeatureLocks.Held) outcome).hold();
    }

    @Test
    void aHeldFeatureCannotBeTakenOutAndSaysWhyUntilItIsLetGo() throws Exception {
        // Harm: a lock of another kind than the removal's, so the homeserver goes under a plan; or
        // a record no reader takes, so the person is not told what holds it.
        final FeatureLocks.Hold hold = held("1 running plan");
        assertThat(removal()).as("a removal while it is held").isEqualTo(1);

        hold.why("2 running plans");
        assertThat(removal()).as("a removal after the reason changed").isEqualTo(1);
        final List<Path> files = recorded();
        assertThat(files).as("one record, and no file left from writing it").hasSize(1);
        final Path file = files.getFirst();
        final ProcessHandle own = ProcessHandle.current();
        final JsonNode record = JsonMapper.builder().build().readTree(Files.readString(file));
        final long start = record.path("start").asLong();
        assertThat(file.getFileName().toString())
                .as("the name a reader looks for")
                .isEqualTo(
                        System.getProperty("user.name") + "-" + own.pid() + "-" + start + ".json");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                .as("every account reads it")
                .isEqualTo("rw-r--r--");
        assertThat(record.propertyNames())
                .as("the record's members")
                .containsExactly(
                        "version", "feature", "holder", "user", "pid", "start", "since", "why");
        assertThat(record.path("version").asInt()).as("the version").isEqualTo(1);
        assertThat(record.path("feature").asString()).as("the feature").isEqualTo("matrix");
        assertThat(record.path("holder").asString()).as("who").isEqualTo("porelo-planner");
        assertThat(record.path("why").asString()).as("why now").isEqualTo("2 running plans");
        assertThat(record.path("since").asString())
                .as("since when, to the second")
                .matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");
        // The kernel's ticks since boot against the JDK's own reading of the same start.
        final long boot =
                Files.readAllLines(Path.of("/proc/stat")).stream()
                        .filter(line -> line.startsWith("btime "))
                        .mapToLong(line -> Long.parseLong(line.substring(6)))
                        .findFirst()
                        .orElseThrow();
        assertThat(Instant.ofEpochSecond(boot + start / 100))
                .as("this process's start")
                .isBetween(
                        own.info().startInstant().orElseThrow().minusSeconds(3),
                        own.info().startInstant().orElseThrow().plusSeconds(3));

        hold.close();
        assertThat(removal()).as("a removal once let go").isZero();
        assertThat(recorded()).as("no record left").isEmpty();
    }

    @Test
    void aHolderThatIsKilledHoldsNothing() throws Exception {
        // Harm: a planner that died keeps the homeserver until the next boot.
        final Process other =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                FeatureHolderProcess.class.getName(),
                                directory.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try (BufferedReader said = other.inputReader()) {
            assertThat(said.readLine()).as("the other planner").isEqualTo("held");
            assertThat(removal()).as("a removal beside it").isEqualTo(1);
        } finally {
            other.destroyForcibly();
            other.waitFor(10, TimeUnit.SECONDS);
        }
        assertThat(removal()).as("a removal after it died").isZero();
    }

    @Test
    void aFeatureBeingTakenOutOrNotInstalledIsNotHeld() throws Exception {
        // Harm: a plan is released on a homeserver that is going, or the planner makes the file
        // that says a feature is installed.
        final Process removing =
                new ProcessBuilder("flock", "-x", "-n", lock.toString(), "cat").start();
        try (BufferedReader said = removing.inputReader()) {
            removing.getOutputStream().write("marker\n".getBytes());
            removing.getOutputStream().flush();
            assertThat(said.readLine()).as("the removal has the lock").isEqualTo("marker");
            assertThat(locks.hold(Feature.MATRIX, "marker"))
                    .as("while it is taken out")
                    .isEqualTo(new FeatureLocks.BeingTakenOut());
        } finally {
            removing.getOutputStream().close();
            removing.waitFor(10, TimeUnit.SECONDS);
        }

        assertThat(locks.hold(Feature.FORGE, "marker"))
                .as("a feature without a lock file")
                .isEqualTo(new FeatureLocks.NotInstalled());
        assertThat(Files.exists(directory.resolve("forge.lock"), LinkOption.NOFOLLOW_LINKS))
                .as("none made")
                .isFalse();
        assertThat(recorded()).as("no record").isEmpty();
    }

    @Test
    void aHoldWhoseRecordCannotBeWrittenIsNoneAndALaterFailureKeepsTheLock() throws Exception {
        // Harm: a holder nobody can name blocks the removal; or a full disk lets the homeserver go
        // under a running plan.
        final FeatureLocks.Hold hold = held("marker");
        hold.why("two\nlines");
        assertThat(removal()).as("the reason was refused, the lock stays").isEqualTo(1);
        hold.close();

        Files.delete(records);
        assertThat(locks.hold(Feature.MATRIX, "marker"))
                .as("no place for the record")
                .isInstanceOf(FeatureLocks.CannotCheck.class);
        assertThat(removal()).as("the lock was let go").isZero();
    }
}
