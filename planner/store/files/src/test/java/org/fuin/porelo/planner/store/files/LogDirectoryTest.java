package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogDirectoryTest {

    /** Whether the account is alone in its group, whatever group this machine gives it. */
    private static final PrivateFiles FILES = files(path -> false);

    @TempDir Path dir;

    private Path state() throws Exception {
        final Path state = dir.resolve("state");
        Files.createDirectory(
                state,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        return state;
    }

    /** The porelo/ another part of Porelo may have made, readable to others. */
    private static void sharedPorelo(final Path state) throws Exception {
        Files.createDirectory(state.resolve("porelo"));
        Files.setPosixFilePermissions(
                state.resolve("porelo"), PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static PrivateFiles files(final PosixPrivateFiles.OwnGroup ownGroup) {
        return new PosixPrivateFiles(new DiskForce(), ownGroup);
    }

    private static Path logs(final Path state) {
        return logs(FILES, state);
    }

    private static Path logs(final PrivateFiles files, final Path state) {
        return files.directories(
                files.base(PrivateFiles.Kind.LOGS, Map.of("XDG_STATE_HOME", state.toString())),
                true,
                PrivateFiles.Kind.LOGS,
                files.steps(PrivateFiles.Kind.LOGS));
    }

    @Test
    void theLogLiesInADirectoryOfThePersonsAloneBesideTheWindowsLog() throws Exception {
        // Another account reading the log reads the person's projects and repositories.
        final Path state = state();
        final Path logs = logs(state);
        assertThat(logs).as("the log directory").isEqualTo(state.resolve("porelo/logs"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(logs)))
                .as("only the person reads it")
                .isEqualTo("rwx------");
    }

    @Test
    void aSharedPoreloDirectoryOthersMayOnlyReadIsTaken() throws Exception {
        // The window may make porelo/ readable to others; refusing it would leave the planner
        // without a log.
        final Path state = state();
        sharedPorelo(state);
        assertThat(logs(state))
                .as("the log directory under a porelo/ of mode rwxr-xr-x")
                .isEqualTo(state.resolve("porelo/logs"));
    }

    @Test
    void aLogDirectoryAnotherAccountCanWriteIsRefused() throws Exception {
        // Another account writing the log directory could replace the log or plant a link.
        final Path state = state();
        sharedPorelo(state);
        Files.createDirectory(state.resolve("porelo/logs"));
        Files.setPosixFilePermissions(
                state.resolve("porelo/logs"), PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThatThrownBy(() -> logs(state))
                .as("a log directory of mode rwxrwxrwx")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(state.resolve("porelo/logs").toString());
    }

    @Test
    void aLogDirectoryOthersCanReadIsRefusedAndNotLoosenedOrRepaired() throws Exception {
        // The planner never changes a log directory the window made, nor takes one others read.
        final Path state = state();
        sharedPorelo(state);
        Files.createDirectory(state.resolve("porelo/logs"));
        Files.setPosixFilePermissions(
                state.resolve("porelo/logs"), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(() -> logs(state))
                .as("a log directory of mode rwxr-xr-x")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(state.resolve("porelo/logs").toString());
        assertThat(
                        PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(state.resolve("porelo/logs"))))
                .as("the directory as it was")
                .isEqualTo("rwxr-xr-x");
    }

    @Test
    void aSharedPoreloDirectoryTheGroupCanWriteIsRefused() throws Exception {
        // A group member could rename porelo/logs away and put a directory of their own there.
        final Path state = state();
        Files.createDirectory(state.resolve("porelo"));
        Files.setPosixFilePermissions(
                state.resolve("porelo"), PosixFilePermissions.fromString("rwxrwxr-x"));
        assertThatThrownBy(() -> logs(state))
                .as("a porelo/ of mode rwxrwxr-x")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(state.resolve("porelo").toString());
    }

    @Test
    void aFolderOnlyTheAccountsPrivateGroupMayWriteIsTaken() throws Exception {
        // Harm: on a system with the umask 0002 another program makes the state folder first, and
        // the planner never starts.
        final Path state = state();
        Files.createDirectory(state.resolve("porelo"));
        for (final Path open : List.of(state, state.resolve("porelo"))) {
            Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxr-x"));
        }
        assertThat(logs(files(path -> true), state))
                .as("the log directory below folders of mode rwxrwxr-x")
                .isEqualTo(state.resolve("porelo/logs"));
    }

    @Test
    void aStateFolderAnotherMayWriteIsRefusedWithItsNameAndTheCommandThatMendsIt()
            throws Exception {
        // Harm: a group member swaps what lies below, or the person is not told what to do.
        final Path state = state();
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxrwxr-x"));
        for (final PosixPrivateFiles.OwnGroup group :
                List.<PosixPrivateFiles.OwnGroup>of(
                        path -> false,
                        path -> {
                            throw new IOException("/etc/group: Permission denied");
                        })) {
            assertThatThrownBy(() -> logs(files(group), state))
                    .as("a group with others in it, and one that cannot be told")
                    .isInstanceOf(UnsafeFolder.class)
                    .hasMessageStartingWith(state + " is a directory its group or others can write")
                    .hasMessageEndingWith("To mend it: chmod go-w " + state);
        }
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThatThrownBy(() -> logs(files(path -> true), state))
                .as("a folder everybody may write, whatever its group")
                .isInstanceOf(UnsafeFolder.class);
    }

    @Test
    void theCommandThatMendsAFolderQuotesANameTheShellWouldSplit() throws Exception {
        // Harm: a person copies the command and changes another folder, or runs what a name holds.
        final Path open = Files.createDirectory(dir.resolve("it's my state"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThatThrownBy(() -> logs(open))
                .as("a folder whose name holds blanks and a quote")
                .hasMessageEndingWith("chmod go-w '" + dir + "/it'\\''s my state'");
    }

    @Test
    void aSharedPoreloDirectoryThatIsALinkIsRefused() throws Exception {
        // A link lets whoever can change its target choose where the log goes.
        final Path state = state();
        final Path elsewhere = Files.createDirectory(dir.resolve("elsewhere"));
        Files.createSymbolicLink(state.resolve("porelo"), elsewhere);
        assertThatThrownBy(() -> logs(state))
                .as("a porelo/ that is a link")
                .isInstanceOf(IllegalStateException.class);
        assertThat(elsewhere.resolve("logs")).as("nothing made behind the link").doesNotExist();
    }
}
