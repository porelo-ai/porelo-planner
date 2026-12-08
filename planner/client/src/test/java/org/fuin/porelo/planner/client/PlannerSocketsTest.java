package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The planner's sockets are believed only where no other account could have placed them or listen
 * on them, as the window believes them.
 */
class PlannerSocketsTest {

    @TempDir Path parent;

    private Path runtime;

    private Path directory;

    private long own;

    private final List<ServerSocketChannel> listening = new ArrayList<>();

    @BeforeEach
    void runtimeDirectoryAsTheSystemMakesIt() throws Exception {
        runtime = owned(Files.createDirectory(parent.resolve("run")));
        directory = owned(Files.createDirectory(runtime.resolve(PlannerSockets.DIRECTORY)));
        own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();
    }

    @AfterEach
    void close() throws Exception {
        for (final ServerSocketChannel channel : listening) {
            channel.close();
        }
    }

    // Harm: calls sent to a socket that is not the planner's, or no planner found where it runs.
    @Test
    void bothSocketsAsThePlannerMakesThemAreFound() throws Exception {
        final Path planner = listen(PlannerSockets.PLANNER);
        final Path tasks = listen(PlannerSockets.TASKS);

        final PlannerSockets sockets = PlannerSockets.find(runtime, own);

        assertThat(sockets.planner()).as("the person's socket").isEqualTo(planner);
        assertThat(sockets.tasks()).as("the tasks' socket").isEqualTo(tasks);
    }

    // Harm: a dead planner taken for a refusal, or a refusal hidden as a missing planner.
    @Test
    void noSocketMeansNoPlannerRuns() throws Exception {
        assertThat(reason()).as("no socket").isEqualTo(PlannerSockets.Reason.NOT_RUNNING);
        listen(PlannerSockets.PLANNER);
        assertThat(reason())
                .as("the tasks' socket missing")
                .isEqualTo(PlannerSockets.Reason.NOT_RUNNING);
        Files.delete(directory.resolve(PlannerSockets.PLANNER));
        Files.delete(directory);
        assertThat(reason()).as("no folder").isEqualTo(PlannerSockets.Reason.NOT_RUNNING);
    }

    // Harm: a socket another account placed, or one others may connect to, taken for the planner.
    @Test
    void aSocketFoundBetweenTheServersBindAndItsChmodIsFoundOnceTheModeIsSet() throws Exception {
        // Harm: a caller that starts with the planner is told its socket may be opened by other
        // accounts, in the instant the server has bound it and not yet closed it.
        final Path planner = listen(PlannerSockets.PLANNER);
        listen(PlannerSockets.TASKS);
        Files.setPosixFilePermissions(planner, PosixFilePermissions.fromString("rwxrwxrwx"));
        final Thread server =
                Thread.ofPlatform()
                        .start(
                                () -> {
                                    try {
                                        Thread.sleep(20);
                                        Files.setPosixFilePermissions(
                                                planner,
                                                PosixFilePermissions.fromString("rw-------"));
                                    } catch (final Exception e) {
                                        throw new IllegalStateException(e);
                                    }
                                });

        final PlannerSockets sockets = PlannerSockets.find(runtime, own);
        if (!server.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("server did not end within 30 s");
        }

        assertThat(sockets.planner())
                .as("the socket, once only the account may open it")
                .isEqualTo(planner);
    }

    @Test
    void aSocketOthersCouldPlaceOrOpenIsRefused() throws Exception {
        final Path planner = listen(PlannerSockets.PLANNER);
        final Path tasks = listen(PlannerSockets.TASKS);
        Files.setPosixFilePermissions(tasks, PosixFilePermissions.fromString("rw-rw----"));
        assertThat(reason()).as("a socket the group may open").isEqualTo(refused());

        Files.setPosixFilePermissions(tasks, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(reason()).as("a folder the group may open").isEqualTo(refused());

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        assertThat(
                        catchThrowableOfType(
                                PlannerSockets.Unreachable.class,
                                () -> PlannerSockets.find(runtime, own + 1)))
                .as("sockets of another account")
                .extracting(PlannerSockets.Unreachable::reason)
                .isEqualTo(refused());
        // The find above is refused already at a directory above, so each entry's own owner check
        // is held here alone.
        for (final Path entry : new Path[] {runtime, directory, planner, tasks}) {
            final int type =
                    entry.equals(planner) || entry.equals(tasks)
                            ? PlannerSockets.SOCKET_TYPE
                            : PlannerSockets.DIRECTORY_TYPE;
            assertThat(
                            catchThrowableOfType(
                                    PlannerSockets.Unreachable.class,
                                    () -> PlannerSockets.ownOnly(entry, own + 1, type, planner)))
                    .as("%s of another account", entry.getFileName())
                    .isNotNull()
                    .hasMessageContaining(entry + " belongs to another account");
        }
    }

    // Harm: a call sent where another account may change what lies there.
    @Test
    void aRuntimeDirectoryOthersCouldChangeIsRefused() throws Exception {
        listen(PlannerSockets.PLANNER);
        listen(PlannerSockets.TASKS);
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(reason()).as("a runtime directory the group may open").isEqualTo(refused());
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwx------"));

        final Path open = Files.createDirectory(parent.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));
        final Path below = owned(Files.createDirectory(open.resolve("run")));
        owned(Files.createDirectory(below.resolve(PlannerSockets.DIRECTORY)));
        assertThat(
                        catchThrowableOfType(
                                PlannerSockets.Unreachable.class,
                                () -> PlannerSockets.find(below, own)))
                .as("a directory above it that others may write, not sticky")
                .extracting(PlannerSockets.Unreachable::reason)
                .isEqualTo(refused());

        final Path link = Files.createSymbolicLink(parent.resolve("link"), open);
        assertThat(
                        catchThrowableOfType(
                                PlannerSockets.Unreachable.class,
                                () -> PlannerSockets.find(Path.of(link + "/run"), own)))
                .as("the same directory reached through a link of this account")
                .extracting(PlannerSockets.Unreachable::reason)
                .isEqualTo(refused());
    }

    // Harm: a link that sends the person's calls to a socket someone else chose.
    @Test
    void aSocketReachedThroughALinkIsRefused() throws Exception {
        listen(PlannerSockets.TASKS);
        final Path elsewhere = owned(Files.createDirectory(parent.resolve("elsewhere")));
        final ServerSocketChannel channel =
                ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        .bind(UnixDomainSocketAddress.of(elsewhere.resolve("s.sock")));
        listening.add(channel);
        owned(elsewhere.resolve("s.sock"));
        Files.createSymbolicLink(
                directory.resolve(PlannerSockets.PLANNER), elsewhere.resolve("s.sock"));

        assertThat(reason()).as("planner.sock as a link").isEqualTo(refused());
        assertThat(
                        catchThrowableOfType(
                                PlannerSockets.Unreachable.class,
                                () -> PlannerSockets.find(Path.of(runtime + "/../run"), own)))
                .as("a runtime directory named through ..")
                .extracting(PlannerSockets.Unreachable::reason)
                .isEqualTo(refused());
    }

    // Harm: a file that is no socket taken for the planner.
    @Test
    void aFileWhereASocketBelongsIsRefused() throws Exception {
        listen(PlannerSockets.TASKS);
        owned(Files.createFile(directory.resolve(PlannerSockets.PLANNER)));
        assertThat(reason()).as("planner.sock as a plain file").isEqualTo(refused());
    }

    // Harm: a connect that fails with no word on why, or a socket bound under a shortened path.
    @Test
    void aPathTooLongForASocketIsRefusedByName() throws Exception {
        Path deep = runtime;
        while (deep.resolve(PlannerSockets.DIRECTORY)
                        .resolve(PlannerSockets.PLANNER)
                        .toString()
                        .length()
                <= PlannerSockets.MOST_PATH) {
            deep = owned(Files.createDirectory(deep.resolve("d".repeat(20))));
        }
        owned(Files.createDirectory(deep.resolve(PlannerSockets.DIRECTORY)));
        final Path tooLong = deep;

        final PlannerSockets.Unreachable refused =
                catchThrowableOfType(
                        PlannerSockets.Unreachable.class, () -> PlannerSockets.find(tooLong, own));

        assertThat(refused.reason())
                .as("a path past sun_path")
                .isEqualTo(PlannerSockets.Reason.TOO_LONG);
        assertThat(refused.getMessage())
                .as("the message names the path")
                .contains(tooLong.toString());
    }

    // Harm: a runtime directory or planner folder swapped for a link sends the person's calls to
    // sockets someone else placed.
    @Test
    void aRuntimeDirectoryOrPlannerFolderThatIsALinkIsRefused() throws Exception {
        listen(PlannerSockets.PLANNER);
        listen(PlannerSockets.TASKS);
        final Path linkedRuntime = Files.createSymbolicLink(parent.resolve("linked-run"), runtime);
        assertThat(
                        catchThrowableOfType(
                                PlannerSockets.Unreachable.class,
                                () -> PlannerSockets.find(linkedRuntime, own)))
                .as("a runtime directory that is a link")
                .extracting(PlannerSockets.Unreachable::reason)
                .isEqualTo(refused());

        final Path other = owned(Files.createDirectory(parent.resolve("other")));
        final Path moved = Files.move(directory, other.resolve(PlannerSockets.DIRECTORY));
        Files.createSymbolicLink(directory, moved);
        assertThat(reason()).as("a planner folder that is a link").isEqualTo(refused());
    }

    // Harm: a bound counted in characters instead of bytes lets a path the kernel cuts through,
    // or refuses one it takes.
    @Test
    void theBoundIsOneHundredSevenBytesOfUtf8() throws Exception {
        final int base =
                (runtime + "/" + PlannerSockets.DIRECTORY + "/" + PlannerSockets.PLANNER)
                        .getBytes(StandardCharsets.UTF_8)
                        .length;
        // One more folder of two-byte letters and ASCII, its name with its '/' filling the rest.
        for (final int total : List.of(PlannerSockets.MOST_PATH, PlannerSockets.MOST_PATH + 1)) {
            final int name = total - base - 1;
            final String folder = "é".repeat(name / 2) + "a".repeat(name % 2);
            final Path deep = owned(Files.createDirectory(runtime.resolve(folder)));
            final Path planner =
                    owned(Files.createDirectory(deep.resolve(PlannerSockets.DIRECTORY)))
                            .resolve(PlannerSockets.PLANNER);
            assertThat(planner.toString().getBytes(StandardCharsets.UTF_8))
                    .as("the path's bytes")
                    .hasSize(total);
            assertThat(planner.toString().length()).as("its characters").isLessThan(total);
            if (total == PlannerSockets.MOST_PATH) {
                bind(planner);
                bind(planner.resolveSibling(PlannerSockets.TASKS));
                assertThat(PlannerSockets.find(deep, own).planner())
                        .as("a path of exactly the bound")
                        .isEqualTo(planner);
            } else {
                assertThat(
                                catchThrowableOfType(
                                                PlannerSockets.Unreachable.class,
                                                () -> PlannerSockets.find(deep, own))
                                        .reason())
                        .as("a path one byte past the bound")
                        .isEqualTo(PlannerSockets.Reason.TOO_LONG);
            }
        }
    }

    private void bind(final Path socket) throws Exception {
        listening.add(
                ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        .bind(UnixDomainSocketAddress.of(socket)));
        owned(socket);
    }

    // Harm: the client looking in another place than the planner listens in.
    @Test
    void theRuntimeDirectoryIsTheOneThePlannerChooses() {
        assertThat(PlannerSockets.runtimeDirectory(Map.of("XDG_RUNTIME_DIR", "/run/user/7"), 1000))
                .as("XDG_RUNTIME_DIR when set")
                .isEqualTo(Path.of("/run/user/7"));
        assertThat(PlannerSockets.runtimeDirectory(Map.of("XDG_RUNTIME_DIR", ""), 1000))
                .as("an empty XDG_RUNTIME_DIR")
                .isEqualTo(Path.of("/run/user/1000"));
        assertThat(PlannerSockets.runtimeDirectory(Map.of(), 1000))
                .as("no XDG_RUNTIME_DIR")
                .isEqualTo(Path.of("/run/user/1000"));
    }

    private PlannerSockets.Reason reason() {
        final PlannerSockets.Unreachable refused =
                catchThrowableOfType(
                        PlannerSockets.Unreachable.class, () -> PlannerSockets.find(runtime, own));
        assertThat(refused).as("a refusal").isNotNull();
        return refused.reason();
    }

    private static PlannerSockets.Reason refused() {
        return PlannerSockets.Reason.REFUSED;
    }

    private Path listen(final String name) throws Exception {
        final Path socket = directory.resolve(name);
        listening.add(
                ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        .bind(UnixDomainSocketAddress.of(socket)));
        return owned(socket);
    }

    private static Path owned(final Path path) throws Exception {
        Files.setPosixFilePermissions(
                path,
                PosixFilePermissions.fromString(
                        Files.isDirectory(path) ? "rwx------" : "rw-------"));
        return path;
    }
}
