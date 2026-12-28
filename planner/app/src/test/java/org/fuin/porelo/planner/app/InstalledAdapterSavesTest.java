package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.build.api.Build;
import org.fuin.porelo.build.api.BuildMain;
import org.fuin.porelo.build.api.BuildReader;
import org.fuin.porelo.build.api.Target;
import org.fuin.porelo.contracts.adapter.issues.IssuesContract;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.IssuesService;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.MemoryTracker;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.adapter.AdapterDescription;
import org.fuin.porelo.wire.adapter.AdapterDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Saves over the connection the planner really uses: an adapter found in a catalog, started as its
 * own process and called over its socket.
 */
class InstalledAdapterSavesTest {

    private static final String FORGE = "https://github.com";

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Building", "Finished", "Rejected");

    private static final String ISSUE = "example-project#1";

    private static final String SAVE = "5c2c4a8e-0000-4000-8000-00000000000c";

    private final VirtualClock clock = new VirtualClock();

    @TempDir Path directory;

    private AdapterTrackers trackers;

    private PlanningStore store;

    private CommandOutbox outbox;

    private CommandRunner runner;

    /**
     * The adapter the tests start: a tracker of one issue that notes each start and each write in
     * the folder {@link #HOME} names. While a file {@code die} lies there, the next write ends the
     * process before it answers; with the word {@code taken} in it, the write stands for the next
     * process.
     */
    public static final class Served implements BuildReader {

        /** The environment variable naming the folder. */
        static final String HOME = "SERVED_HOME";

        /**
         * Serves the tracker.
         *
         * @param arguments as every adapter takes them
         */
        public static void main(final String[] arguments) {
            final Path home = Path.of(System.getenv(HOME));
            final MemoryTracker memory =
                    new MemoryTracker(STATES, new ScopeRef(FORGE + "/example-org/example-project"));
            final org.fuin.porelo.issues.api.model.IssueRef issue =
                    memory.seed("The issue", "Idea");
            if (Files.exists(home.resolve("stands"))) {
                memory.asPerson(issue, entry -> entry.column = "Backlog");
            }
            BuildMain.run(
                    new Served(),
                    arguments,
                    List.of(
                            IssuesService.of(
                                    (access, board) ->
                                            new IssueTracker() {
                                                @Override
                                                public <R> R read(
                                                        final View<R> view,
                                                        final Progress progress) {
                                                    return memory.read(view, progress);
                                                }

                                                @Override
                                                public List<BatchResult> execute(
                                                        final List<Batch> batches,
                                                        final Duration within) {
                                                    written(home);
                                                    return memory.execute(batches, within);
                                                }
                                            })));
        }

        private static void written(final Path home) {
            try {
                Files.writeString(
                        home.resolve("writes"),
                        "write\n",
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
                final Path die = home.resolve("die");
                if (Files.exists(die)) {
                    if (Files.readString(die).equals("taken")) {
                        Files.writeString(home.resolve("stands"), "");
                    }
                    Files.delete(die);
                    Runtime.getRuntime().halt(3);
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public AdapterDescription describe() {
            return AdapterDescription.of(
                    "tracker",
                    List.of(),
                    AdapterDescription.Service.of(
                            IssuesContract.CONTRACT,
                            List.of("token"),
                            "read",
                            "labels",
                            "execute"));
        }

        @Override
        public String head(final Target target, final String branch) {
            throw new UnsupportedOperationException("no build service is described");
        }

        @Override
        public Build build(final Target target, final String commit, final Build.Logs logs) {
            throw new UnsupportedOperationException("no build service is described");
        }
    }

    @BeforeEach
    void serve() throws IOException {
        final Path home = directory.resolve("adapters").resolve("tracker");
        Files.createDirectories(home);
        final Path executable = home.resolve(AdapterDirectory.EXECUTABLE);
        Files.writeString(
                executable,
                "#!/bin/sh\n"
                        + Served.HOME
                        + "='"
                        + directory
                        + "' exec '"
                        + Path.of(System.getProperty("java.home"), "bin", "java")
                        // Porelo gives an adapter 1 GiB, less than a JVM's start heap on a large
                        // computer.
                        + "' -Xmx256m -cp '"
                        + System.getProperty("java.class.path")
                        + "' '"
                        + Served.class.getName()
                        + "' \"$@\"\n");
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        trackers = trackers();
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        "example-org",
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of("example-project")),
                        new Workflow(
                                STATES,
                                List.of(new Workflow.Phase("All", STATES)),
                                List.of("Finished", "Rejected")),
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.get(0),
                        "github",
                        FORGE + "/orgs/example-org/projects/7");
        store =
                new IssuesStoreOpener(
                                new TokenHold(
                                        origin -> "invented-token-0123456789",
                                        Duration.ofMinutes(1)),
                                trackers,
                                Duration.ofSeconds(2))
                        .labelling(Runnable::run)
                        .open(project, () -> project);
        outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "alpha",
                        "git@example.org:example-org/example-project.git",
                        "main",
                        new DurableFile(PrivateFiles.ofSystem()),
                        clock);
        outbox.open(ids -> store.board());
        runner = new CommandRunner(outbox, store);
    }

    private AdapterTrackers trackers() {
        return new AdapterTrackers(
                "tracker",
                () ->
                        new InstalledIssueTrackers(
                                "tracker",
                                new AdapterDirectory(List.of(directory.resolve("adapters"))),
                                directory.resolve("t.sock"),
                                LimitFactors.DEFAULT));
    }

    @AfterEach
    void close() {
        outbox.close();
        trackers.close();
    }

    private CommandGroup move() {
        return new CommandGroup(
                        SAVE,
                        List.of(
                                new Command.Write(
                                        SAVE + "/0",
                                        ISSUE,
                                        new Writes(Map.of(ISSUE, "Backlog"), Map.of()),
                                        Basis.of(store.board()),
                                        Recheck.none())))
                .from("window-1");
    }

    private long writes() throws IOException {
        return Files.readAllLines(directory.resolve("writes")).size();
    }

    private String shown() {
        return store.refresh().issue(ISSUE).orElseThrow().state();
    }

    @Test
    void aMoveReachesTheInstalledAdapterAndItsAnswerTellsItSaved() throws IOException {
        // Harm: a planner whose every test stands on a tracker in its own process, while no save
        // passes the real line: a value the line does not carry refuses each of them.
        assertThat(runner.submit(move())).isInstanceOf(CommandOutcome.Done.class);

        assertThat(writes()).isEqualTo(1);
        assertThat(shown()).isEqualTo("Backlog");
        assertThat(outbox.pending()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAdapterThatEndsAtItsStartIsLoggedWithItsExitCodeAndNoToken(final boolean save)
            throws IOException {
        // Harm: the person has no board or no save, and nothing tells why.
        final Path executable =
                directory.resolve("adapters/tracker").resolve(AdapterDirectory.EXECUTABLE);
        Files.writeString(executable, "#!/bin/sh\nexit 134\n");
        final String token = "invented-token-0123456789";
        final Logger log = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try (AdapterTrackers broken = trackers()) {
            final IssueTracker tracker =
                    broken.open(
                            new Access(null, token),
                            new BoardRef(FORGE + "/orgs/example-org/projects/7"));
            assertThatThrownBy(
                            () -> {
                                if (save) {
                                    tracker.execute(List.of(), Duration.ofSeconds(2));
                                } else {
                                    tracker.read(new View.WholeBoard());
                                }
                            })
                    .isInstanceOf(TrackerException.class)
                    .as("what the window is told")
                    .hasMessageNotContaining(directory.toString());
        } finally {
            log.detachAppender(lines);
        }

        assertThat(lines.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .as("the reason Porelo gave")
                .anyMatch(line -> line.contains("did not start") && line.contains("134"))
                .noneMatch(line -> line.contains(token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"taken", "lost"})
    void aMoveWhoseAdapterEndedUnderItStandsOnceWithoutAPerson(final String written)
            throws IOException {
        // Harm: an adapter that ends under a write leaves the save to the person, or the planner
        // writes a second time what stands.
        final CommandGroup save = move();
        Files.writeString(directory.resolve("die"), written);

        final CommandOutcome answer = runner.submit(save);

        if (written.equals("taken")) {
            assertThat(answer)
                    .as("found by its name in the started adapter")
                    .isInstanceOf(CommandOutcome.Done.class);
            assertThat(store.board().issue(ISSUE).orElseThrow().state())
                    .as("on the board the window is answered with")
                    .isEqualTo("Backlog");
        } else {
            assertThat(answer).isNotInstanceOf(CommandOutcome.Done.class);
        }
        for (int look = 0; look < 2; look++) {
            clock.pass(runner.untoldWait().plusSeconds(1));
            final Board board = store.refresh();
            final Optional<java.time.Instant> read = Optional.of(clock.instant());
            final HeldSaves saves = new OutboxHeldSaves(outbox, runner);
            HeldSettling.settle("alpha", saves, board, read, clock);
            HeldSettling.resend(
                    "alpha",
                    saves,
                    board,
                    read,
                    clock,
                    (group, tried, judged) -> saves.resendUntold(group.id(), tried, judged));
        }

        assertThat(writes()).as("sent").isEqualTo(written.equals("taken") ? 1 : 2);
        assertThat(shown()).isEqualTo("Backlog");
        assertThat(outbox.pending()).isEmpty();
    }
}
