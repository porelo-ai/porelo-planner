package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SocketFolderTest {

    private Path runtime;

    @BeforeEach
    void makeRuntimeDirectory() throws IOException {
        runtime = RuntimeDirectories.create();
    }

    @AfterEach
    void deleteRuntimeDirectory() throws IOException {
        runtime.toFile().setWritable(true);
        RuntimeDirectories.delete(runtime);
    }

    @Test
    void theSocketsFolderIsTheAccountsAloneAndHoldsTheLockAndTheSocketsPaths() throws Exception {
        // A folder another account can enter lets that account reach the person's socket.
        try (SocketFolder folder = SocketFolder.open(runtime.toString())) {
            assertThat(mode(folder.path()))
                    .as("the planner's directory's mode")
                    .isEqualTo("rwx------");
            assertThat(folder.planner())
                    .as("the person's socket")
                    .isEqualTo(folder.path().resolve("planner.sock"));
            assertThat(folder.tasks())
                    .as("the tasks' socket")
                    .isEqualTo(folder.path().resolve("tasks.sock"));
            assertThat(names(folder.path()))
                    .as("the files of the folder before the server binds")
                    .containsExactlyInAnyOrder("planner.lock", "transfers");
        }
    }

    @Test
    void theFolderOfTheFilesInTransferIsTheAccountsAloneAndEmptiedAtTheStart() throws Exception {
        // Harm: a file of a dead planner's call stays in the runtime directory, which lies in
        // memory, or another account reads one under way.
        final Path transfers;
        try (SocketFolder folder = SocketFolder.open(runtime.toString())) {
            transfers = folder.path().resolve("transfers");
            assertThat(mode(transfers)).as("the folder's mode").isEqualTo("rwx------");
        }
        Files.writeString(transfers.resolve("left"), "a dead planner's");
        Files.createDirectory(transfers.resolve("folder"));
        Files.writeString(transfers.resolve("folder").resolve("inner"), "");
        final Path outside = Files.writeString(runtime.resolve("outside"), "kept");
        Files.createSymbolicLink(transfers.resolve("link"), outside);

        try (SocketFolder next = SocketFolder.open(runtime.toString())) {
            assertThat(names(transfers)).as("what the next start left there").isEmpty();
            assertThat(outside).as("the target of a link found there").hasContent("kept");
            assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                    .as("a second start")
                    .isInstanceOf(IllegalStateException.class);
            final TransferFolder.Transfer lent = next.transfers().lend();
            lent.create().close();
            assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                    .as("a second start while a file is under way")
                    .isInstanceOf(IllegalStateException.class);
            assertThat(lent.path()).as("the running planner's file").exists();
            lent.close();
        }
    }

    @Test
    void stoppingDeletesTheSockets() throws Exception {
        // A socket left behind makes a caller wait on a planner that is gone.
        final SocketFolder folder = SocketFolder.open(runtime.toString());
        Files.writeString(folder.planner(), "");
        Files.writeString(folder.tasks(), "");
        folder.close();
        assertThat(folder.planner()).as("the person's socket after the stop").doesNotExist();
        assertThat(folder.tasks()).as("the tasks' socket after the stop").doesNotExist();
    }

    @Test
    void aSecondCloseLeavesTheNextPlannersSocketsAndLock() throws Exception {
        // Harm: the start's lock and the folder bean close one folder; a second close after a new
        // planner took the lock deletes that planner's sockets and lets its lock go.
        final SocketFolder first = SocketFolder.open(runtime.toString());
        first.close();
        try (SocketFolder next = SocketFolder.open(runtime.toString())) {
            Files.writeString(next.planner(), "");
            first.close();
            assertThat(next.planner()).as("the next planner's socket").exists();
            assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                    .as("a start while the next planner runs")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already runs");
        }
    }

    @Test
    void aSecondPlannerRefusesWhileTheFirstRuns() throws Exception {
        // Two planners would take each other's sockets and write the store twice.
        try (SocketFolder first = SocketFolder.open(runtime.toString())) {
            assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                    .as("a second start while the first holds the lock")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already runs");
        }
        SocketFolder.open(runtime.toString()).close();
    }

    @Test
    void anotherProcessIsRefusedEvenAfterARefusedStartInThisOne() throws Exception {
        // Closing any channel on the lock file lets go of the process's lock; a refused second
        // start that closed one would let a third planner in beside the first.
        try (SocketFolder first = SocketFolder.open(runtime.toString())) {
            assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                    .as("a second start in this process")
                    .isInstanceOf(IllegalStateException.class);
            assertThat(probe())
                    .as("a start in another process while the first runs")
                    .isEqualTo("refused");
        }
        assertThat(probe())
                .as("a start in another process once the first stopped")
                .isEqualTo("locked");
    }

    @Test
    void aDeadPlannersSocketsAreGoneAsSoonAsTheLockIsHeld() throws Exception {
        // A dead planner's socket would make the server's bind fail, and a caller wait on it.
        final Path directory =
                Files.createDirectory(runtime.resolve("porelo-planner"), ownerOnly());
        Files.writeString(directory.resolve("planner.sock"), "");
        Files.writeString(directory.resolve("tasks.sock"), "");
        try (SocketFolder folder = SocketFolder.open(runtime.toString())) {
            assertThat(folder.planner()).as("the dead planner's socket").doesNotExist();
            assertThat(folder.tasks()).as("the dead planner's tasks' socket").doesNotExist();
        }
    }

    @Test
    void aStartThatCannotClearAStaleSocketLetsGoOfItsLockSoTheNextStartCanTake() throws Exception {
        // Harm: a refused start keeps the lock in its process, so the start that follows, once the
        // person has cleared the path, is refused as another planner.
        final Path directory =
                Files.createDirectory(runtime.resolve("porelo-planner"), ownerOnly());
        final Path stale = Files.createDirectory(directory.resolve("planner.sock"), ownerOnly());
        Files.writeString(stale.resolve("kept"), "x");
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a path at the socket's name that cannot be deleted")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("already runs");

        Files.delete(stale.resolve("kept"));
        try (SocketFolder folder = SocketFolder.open(runtime.toString())) {
            assertThat(folder.planner())
                    .as("the next start, once the path is clear, holds the lock")
                    .doesNotExist();
        }
    }

    @Test
    void aTooLongPathIsRefusedBeforeAnySocketOfTheFolderIsTouchedOrThePlannerSaidToEnd()
            throws Exception {
        // Harm: a start that never began deletes what lies in the folder and says it ends.
        final Path deep =
                Files.createDirectories(
                        runtime.resolve("d".repeat(60)).resolve("e".repeat(40)), ownerOnly());
        final Path folder = Files.createDirectory(deep.resolve("porelo-planner"), ownerOnly());
        Files.writeString(folder.resolve("planner.sock"), "");

        assertThatThrownBy(() -> SocketFolder.open(deep.toString()))
                .as("refused for its length")
                .isInstanceOf(IllegalStateException.class);

        assertThat(folder.resolve("planner.sock"))
                .as("nothing was deleted by a start that never began")
                .exists();
    }

    @Test
    void aRuntimeDirectoryTheGroupCanWriteIsRefused() throws Exception {
        // Harm: a group member renames the folder aside and puts its own in its place.
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwxrwx---"));
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a runtime directory of mode rwxrwx---")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aRuntimeDirectoryUnderOneTheGroupCanWriteIsRefused() throws Exception {
        // Harm: a group member renames this directory aside between the check and the write.
        final Path shared = Files.createDirectory(runtime.resolve("shared"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxr-x"));
        final Path inner = Files.createDirectory(shared.resolve("runtime"), ownerOnly());
        try {
            assertThatThrownBy(() -> SocketFolder.open(inner.toString()))
                    .as("a runtime directory under one of mode rwxrwxr-x without the sticky bit")
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aRuntimeDirectoryTooLongForASocketsAddressIsRefusedByName() throws Exception {
        // Harm: a start that binds a path the kernel cuts, so callers find no planner and no line
        // says why.
        final Path deep =
                Files.createDirectories(
                        runtime.resolve("d".repeat(60)).resolve("e".repeat(40)), ownerOnly());
        assertThatThrownBy(() -> SocketFolder.open(deep.toString()))
                .as("a start under a runtime directory too long for a socket's address")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("planner.sock")
                .hasMessageContaining(
                        Integer.toString(org.fuin.porelo.planner.client.PlannerSockets.MOST_PATH));
        assertThatThrownBy(() -> SocketFolder.open(deep.toString()))
                .as("a second start there, the first's lock let go")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("already runs");
    }

    @Test
    void aRuntimeDirectoryThatOthersCanReadIsRefused() throws Exception {
        // In a directory others can list or enter, they could reach the person's socket.
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a runtime directory of mode rwxr-xr-x")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not rwx------");
    }

    @Test
    void aRuntimeDirectoryReachedThroughALinkIsRefusedInEveryForm() throws Exception {
        // A link anywhere on the way can be turned, between the check and the write, to a
        // directory another account reads.
        final Path real = Files.createDirectory(runtime.resolve("real"), ownerOnly());
        final Path link = Files.createSymbolicLink(runtime.resolve("link"), real);
        Files.createDirectory(real.resolve("inner"), ownerOnly());
        for (final String given :
                new String[] {link + "/.", link + "/inner", real + "/../real", real + "/."}) {
            assertThatThrownBy(() -> SocketFolder.open(given))
                    .as("the runtime directory given as %s", given)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void aRuntimeDirectoryUnderOneOthersCanWriteIsRefused() throws Exception {
        // Another account that can write the directory above can rename this one aside and put its
        // own in its place between the check and the write.
        final Path shared = Files.createDirectory(runtime.resolve("shared"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"));
        final Path inner = Files.createDirectory(shared.resolve("runtime"), ownerOnly());
        try {
            assertThatThrownBy(() -> SocketFolder.open(inner.toString()))
                    .as("a runtime directory under one of mode rwxrwxrwx without the sticky bit")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("others can write");
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aRuntimeDirectoryThatIsALinkIsRefused() throws Exception {
        // A link can point the file into a directory another account controls.
        final Path link = Files.createSymbolicLink(runtime.resolve("link"), runtime);
        assertThatThrownBy(() -> SocketFolder.open(link.toString()))
                .as("a runtime directory that is a link")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is a link");
    }

    @Test
    void aMissingRuntimeDirectoryIsRefused() {
        // Making it would give it the umask's mode, not the system's owner-only one.
        assertThatThrownBy(() -> SocketFolder.open(runtime.resolve("missing").toString()))
                .as("a runtime directory that does not exist")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a directory");
    }

    @Test
    void anUnsetRuntimeDirectoryFallsBackToTheAccountsOwnUnderRunUser() throws Exception {
        // A caller looks for the sockets at /run/user/<uid> when XDG_RUNTIME_DIR is unset; bound
        // anywhere else, it would not find the planner and start a second one.
        final Path account =
                Files.createDirectory(runtime.resolve(String.valueOf(ownUid())), ownerOnly());
        try (SocketFolder file = SocketFolder.open("", runtime)) {
            assertThat(file.planner())
                    .as("the person's socket with XDG_RUNTIME_DIR unset")
                    .isEqualTo(account.resolve("porelo-planner").resolve("planner.sock"));
        }
    }

    @Test
    void anUnsetRuntimeDirectoryWithoutTheAccountsOwnIsRefused() {
        // Without it there is no place only this account can read.
        assertThatThrownBy(() -> SocketFolder.open("", runtime))
                .as("an unset runtime directory and no /run/user/<uid>")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a directory");
    }

    @Test
    void aRelativeRuntimeDirectoryIsRefused() {
        // A relative path depends on where the planner was started.
        assertThatThrownBy(() -> SocketFolder.open("relative"))
                .as("a relative runtime directory")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not an absolute path");
    }

    @Test
    void aPlannerDirectoryThatOthersCanReadIsRefused() throws Exception {
        // The planner's own directory holds its sockets; others must not enter it.
        Files.createDirectory(runtime.resolve("porelo-planner"));
        Files.setPosixFilePermissions(
                runtime.resolve("porelo-planner"), PosixFilePermissions.fromString("rwxr-x---"));
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a planner directory of mode rwxr-x---")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not rwx------");
    }

    @Test
    void aPlannerDirectoryThatIsALinkIsRefused() throws Exception {
        // A link can point the file into a directory another account controls.
        final Path elsewhere = Files.createDirectory(runtime.resolve("elsewhere"), ownerOnly());
        Files.createSymbolicLink(runtime.resolve("porelo-planner"), elsewhere);
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a planner directory that is a link")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is a link");
    }

    @Test
    void aLockThatIsALinkIsNotFollowed() throws Exception {
        // Followed, the lock's creation could make or truncate a file wherever the link points.
        final Path directory =
                Files.createDirectory(runtime.resolve("porelo-planner"), ownerOnly());
        final Path target = runtime.resolve("target");
        Files.createSymbolicLink(directory.resolve("planner.lock"), target);
        assertThatThrownBy(() -> SocketFolder.open(runtime.toString()))
                .as("a lock file that is a link")
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                .as("the link's target was not made")
                .isFalse();
    }

    /** Runs {@link LockProbe} in another process on this test's runtime directory. */
    private String probe() throws IOException, InterruptedException {
        final Process process =
                new ProcessBuilder(
                                ProcessHandle.current().info().command().orElseThrow(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                LockProbe.class.getName(),
                                runtime.toString())
                        .redirectErrorStream(true)
                        .start();
        // The probe answers on its first line; what the planner logs as it ends follows it.
        final String output =
                new String(process.getInputStream().readAllBytes())
                        .strip()
                        .lines()
                        .findFirst()
                        .orElse("");
        if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
        return output;
    }

    private static int ownUid() throws IOException {
        return (Integer) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
    }

    private static java.nio.file.attribute.FileAttribute<?> ownerOnly() {
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    }

    private static String mode(final Path path) throws IOException {
        return PosixFilePermissions.toString(
                Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
    }

    private static Stream<String> namesStream(final Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(p -> p.getFileName().toString()).toList().stream();
        }
    }

    private static java.util.List<String> names(final Path directory) throws IOException {
        return namesStream(directory).toList();
    }

    @Test
    void theMockModeRefusesTheAccountsOwnRuntimeDirectory(@TempDir final Path runUser)
            throws Exception {
        // A mock found there would show its stand-in board in the person's own window.
        final Path own =
                runUser.resolve(
                        String.valueOf(Files.getAttribute(Path.of("/proc/self"), "unix:uid")));
        assertThatThrownBy(() -> SocketFolder.requireApartFromTheAccount("", runUser))
                .as("no runtime directory, which falls back to the account's own")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("--mock needs a runtime directory of its own");
        assertThatThrownBy(() -> SocketFolder.requireApartFromTheAccount(own + "/./", runUser))
                .as("the account's own, written another way")
                .isInstanceOf(IllegalStateException.class);
        SocketFolder.requireApartFromTheAccount(runUser.resolve("test").toString(), runUser);
    }

    @Test
    void theMockModeRefusesTheAccountsOwnRuntimeDirectoryReachedThroughALink(
            @TempDir final Path runUser, @TempDir final Path elsewhere) throws Exception {
        // A mock started there would replace and then delete the person's own sockets.
        final Path own =
                Files.createDirectory(
                        runUser.resolve(
                                String.valueOf(
                                        Files.getAttribute(Path.of("/proc/self"), "unix:uid"))));
        final Path link = Files.createSymbolicLink(elsewhere.resolve("runtime"), own);
        assertThatThrownBy(() -> SocketFolder.requireApartFromTheAccount(link.toString(), runUser))
                .as("the account's own directory under another name")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("--mock needs a runtime directory of its own");
    }
}
