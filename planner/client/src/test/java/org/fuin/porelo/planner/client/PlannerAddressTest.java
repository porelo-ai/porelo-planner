package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The planner's address file is believed only where no other account could have placed or read it,
 * as the window believes it, and its token never shows.
 */
class PlannerAddressTest {

    private static final String TOKEN = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    @TempDir Path parent;

    private Path runtime;

    private Path directory;

    private long own;

    @BeforeEach
    void runtimeDirectoryAsTheSystemMakesIt() throws Exception {
        runtime = owned(Files.createDirectory(parent.resolve("run")));
        directory = owned(Files.createDirectory(runtime.resolve(PlannerAddress.DIRECTORY)));
        own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();
    }

    // Harm: calls signed for a planner that is not there, or a token shown in a log.
    @Test
    void aFileAsThePlannerWritesItGivesItsPortAndHidesItsToken() throws Exception {
        write("{\"port\":41234,\"token\":\"" + TOKEN + "\",\"pid\":7,\"log\":\"/x\"}");

        final PlannerAddress address = PlannerAddress.read(runtime, own);

        assertThat(address.port()).as("the port written").isEqualTo(41234);
        assertThat(address.token()).as("the token written").isEqualTo(TOKEN);
        assertThat(address.toString()).as("what a log line shows").doesNotContain(TOKEN);
    }

    // Harm: a dead planner taken for a refusal, or a refusal hidden as a missing planner.
    @Test
    void noFileMeansNoPlannerRuns() {
        assertThat(reason()).as("no planner.json").isEqualTo(PlannerAddress.Reason.NOT_RUNNING);
    }

    // Harm: a token another account could read, or a file another account placed.
    @Test
    void aFileOthersCouldReadOrPlaceIsRefused() throws Exception {
        final Path file = write("{\"port\":41234,\"token\":\"" + TOKEN + "\"}");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThat(reason()).as("a file the group may read").isEqualTo(refused());

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(reason()).as("a directory the group may open").isEqualTo(refused());

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        assertThat(
                        catchThrowableOfType(
                                PlannerAddress.Unreadable.class,
                                () -> PlannerAddress.read(runtime, own + 1)))
                .as("a file of another account")
                .extracting(PlannerAddress.Unreadable::reason)
                .isEqualTo(refused());
        // The read above is refused already at a directory above, so each entry's own owner check
        // is
        // held here alone.
        for (final Path entry : new Path[] {runtime, directory, file}) {
            final int type =
                    entry.equals(file) ? PlannerAddress.FILE_TYPE : PlannerAddress.DIRECTORY_TYPE;
            assertThat(
                            catchThrowableOfType(
                                    PlannerAddress.Unreadable.class,
                                    () -> PlannerAddress.ownOnly(entry, own + 1, type, file)))
                    .as("%s of another account", entry.getFileName())
                    .isNotNull()
                    .hasMessageContaining(entry + " belongs to another account");
        }
    }

    // Harm: a file read where another account may change what lies there.
    @Test
    void aRuntimeDirectoryOthersCouldChangeIsRefused() throws Exception {
        write("{\"port\":41234,\"token\":\"" + TOKEN + "\"}");
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(reason()).as("a runtime directory the group may open").isEqualTo(refused());
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwx------"));

        final Path open = Files.createDirectory(parent.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));
        final Path below = owned(Files.createDirectory(open.resolve("run")));
        owned(Files.createDirectory(below.resolve(PlannerAddress.DIRECTORY)));
        assertThat(
                        catchThrowableOfType(
                                PlannerAddress.Unreadable.class,
                                () -> PlannerAddress.read(below, own)))
                .as("a directory above it that others may write, not sticky")
                .extracting(PlannerAddress.Unreadable::reason)
                .isEqualTo(refused());

        final Path link = Files.createSymbolicLink(parent.resolve("link"), open);
        assertThat(
                        catchThrowableOfType(
                                PlannerAddress.Unreadable.class,
                                () -> PlannerAddress.read(Path.of(link + "/run"), own)))
                .as("the same directory reached through a link of this account")
                .extracting(PlannerAddress.Unreadable::reason)
                .isEqualTo(refused());
    }

    // Harm: a link that sends the token's read to a file someone else chose.
    @Test
    void aFileReachedThroughALinkIsRefused() throws Exception {
        final Path real = owned(Files.createFile(parent.resolve("elsewhere.json")));
        Files.writeString(real, "{\"port\":41234,\"token\":\"" + TOKEN + "\"}");
        Files.createSymbolicLink(directory.resolve(PlannerAddress.FILE), real);

        assertThat(reason()).as("planner.json as a link").isEqualTo(refused());
        assertThat(
                        catchThrowableOfType(
                                PlannerAddress.Unreadable.class,
                                () -> PlannerAddress.read(Path.of(runtime + "/../run"), own)))
                .as("a runtime directory named through ..")
                .extracting(PlannerAddress.Unreadable::reason)
                .isEqualTo(refused());
    }

    // Harm: a port or token the planner never wrote, used to sign and send the person's calls.
    @Test
    void aFileThePlannerNeverWritesIsRefused() throws Exception {
        for (final String text :
                new String[] {
                    "not json",
                    "{\"port\":0,\"token\":\"" + TOKEN + "\"}",
                    "{\"port\":41234.0,\"token\":\"" + TOKEN + "\"}",
                    "{\"port\":65536,\"token\":\"" + TOKEN + "\"}",
                    "{\"port\":41234,\"token\":\"\"}",
                    "{\"port\":41234,\"token\":\"a b\"}",
                    "{\"port\":41234}",
                    "{\"port\":41234,\"token\":\"" + "a".repeat(5000) + "\"}"
                }) {
            write(text);
            assertThat(reason())
                    .as(text.length() > 80 ? "a file too large" : text)
                    .isEqualTo(refused());
        }
    }

    // Harm: the jar's own reader takes a file the planner never writes, or refuses the one it does.
    @Test
    void theTextIsReadAsOneFlatObject() {
        assertThat(
                        PlannerAddress.parse(
                                        "{\n  \"port\" : 41234, \"token\":\""
                                                + TOKEN
                                                + "\", \"pid\": 7, \"started\": \"2026-01-01T00:00:00Z\","
                                                + " \"log\": \"/x\\/y\\u0041\" }\n")
                                .port())
                .as("the planner's whole file")
                .isEqualTo(41234);
        for (final String text :
                new String[] {
                    "{\"port\":41234,\"token\":\"" + TOKEN + "\",\"port\":1}",
                    "{\"port\":41234,\"token\":\"" + TOKEN + "\",\"x\":{}}",
                    "{\"port\":41234,\"token\":\"" + TOKEN + "\"} {}",
                    "{\"port\":41234,\"token\":\"" + TOKEN + "\",}",
                    "{\"port\":041234,\"token\":\"" + TOKEN + "\"}",
                    "[]",
                    "{\"port\":41234,\"token\":\"\\u+041\"}",
                    "{\"port\":41234,\"token\":\"\\u-001\"}",
                    "{\"port\":41234,\"token\":\"\\u\u0661\u0662\u0663\u0664\"}"
                }) {
            final PlannerAddress.Unreadable refused =
                    catchThrowableOfType(
                            PlannerAddress.Unreadable.class, () -> PlannerAddress.parse(text));
            assertThat(refused).as(text).isNotNull();
            assertThat(refused.reason()).as(text).isEqualTo(refused());
            assertThat(refused.getMessage()).as("the message of " + text).doesNotContain(TOKEN);
        }
    }

    private PlannerAddress.Reason reason() {
        return catchThrowableOfType(
                        PlannerAddress.Unreadable.class, () -> PlannerAddress.read(runtime, own))
                .reason();
    }

    private static PlannerAddress.Reason refused() {
        return PlannerAddress.Reason.REFUSED;
    }

    private Path write(String text) throws Exception {
        final Path file = directory.resolve(PlannerAddress.FILE);
        Files.deleteIfExists(file);
        Files.writeString(Files.createFile(file), text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private static Path owned(Path path) throws Exception {
        Files.setPosixFilePermissions(
                path,
                PosixFilePermissions.fromString(
                        Files.isDirectory(path) ? "rwx------" : "rw-------"));
        return path;
    }
}
