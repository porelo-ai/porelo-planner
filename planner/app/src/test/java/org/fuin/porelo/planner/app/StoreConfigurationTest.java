package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The sources the planner refuses before it touches Git or the cache. */
class StoreConfigurationTest {

    private final Projects projects =
            TestProjects.fromGit(StoreConfiguration.gitProjects(Map.of()));

    @Test
    void aStartReadsTheWholeBoardOnceAndKeepsNothingOfItOnDisk(@TempDir final Path state)
            throws Exception {
        // Harm: a start that shows a board kept on disk instead of the adapter's, or a planner
        // that writes the board's content beside the outbox, where it outlives what it shows.
        final List<StandInTracker.Request> started;
        try (WritePathRig rig = new WritePathRig(state)) {
            started = rig.started;
        }

        assertThat(started.stream().filter(StandInTracker.Request::readsBoard))
                .as("the board's reads at the first read")
                .extracting(StandInTracker.Request::kind)
                .containsExactly("WholeBoard");
        final List<String> kept;
        try (Stream<Path> files = Files.walk(state)) {
            kept =
                    files.filter(Files::isRegularFile)
                            .map(file -> file.getFileName().toString())
                            .toList();
        }
        assertThat(kept)
                .as("the files the planner keeps")
                .allMatch(
                        name ->
                                name.equals(CommandOutbox.FILE)
                                        || name.equals("keys-gone.json")
                                        || name.equals("work.json")
                                        || name.equals(ProjectFiles.LOCK)
                                        || name.equals("work.lock"),
                        "the outbox, its saves' keys or the work record");
    }

    @Test
    void aStartAndAPollReadTheBoardWholeOnceAndWriteNoBoardContentUnderTheAccountsFolders(
            @TempDir final Path home) throws Exception {
        // Harm: a start or a poll that reads the board more than once whole, or that keeps the
        // board's content under the account's state, cache or data folders, where a later start
        // could show it instead of the tracker's answer.
        final Map<String, String> environment = new java.util.TreeMap<>();
        environment.put("HOME", home.toString());
        for (final String folder : List.of("state", "cache", "data", "config")) {
            final Path made =
                    Files.createDirectory(
                            home.resolve(folder),
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rwx------")));
            environment.put(
                    "XDG_" + folder.toUpperCase(java.util.Locale.ROOT) + "_HOME", made.toString());
        }
        final List<StandInTracker.Request> started;
        final List<StandInTracker.Request> polled;
        final String listed = WritePathRig.story(200);
        try (WritePathRig rig = new WritePathRig(environment)) {
            started = rig.started;
            assertThat(rig.board().story(listed))
                    .as("the board holds the story looked for")
                    .isPresent();
            rig.projects.store(WritePathRig.PROJECT).poll();
            polled = rig.tracker.take();
        }

        assertThat(started.stream().filter(StandInTracker.Request::readsBoard))
                .as("the board's reads at the start")
                .extracting(StandInTracker.Request::kind)
                .containsExactly("WholeBoard");
        assertThat(polled)
                .as("the reads of a poll of a board nobody changed")
                .extracting(StandInTracker.Request::kind)
                .doesNotContain("WholeBoard");
        final List<Path> kept;
        try (Stream<Path> files = Files.walk(home)) {
            kept = files.filter(Files::isRegularFile).toList();
        }
        assertThat(kept)
                .as("the files the planner writes under the account's folders")
                .extracting(file -> file.getFileName().toString())
                .allMatch(
                        name ->
                                name.equals(CommandOutbox.FILE)
                                        || name.equals("keys-gone.json")
                                        || name.equals("work.json")
                                        || name.equals(ProjectFiles.LOCK)
                                        || name.equals("work.lock"),
                        "the outbox, its saves' keys or the work record");
        for (final Path file : kept) {
            assertThat(Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1))
                    .as("the content of %s", home.relativize(file))
                    .doesNotContain(listed);
        }
    }

    @Test
    void openingATrackedProjectWithALockedVaultCreatesNoBoardCache(@TempDir final Path directory)
            throws Exception {
        // Harm: app wiring creates board storage even though starts must read the adapter.
        final Path cache =
                Files.createDirectory(
                        directory.resolve("cache"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        final Path state = Files.createDirectory(directory.resolve("state"));
        final Map<String, String> environment =
                Map.of(
                        "HOME", directory.toString(),
                        "XDG_CACHE_HOME", cache.toString(),
                        "XDG_STATE_HOME", state.toString());
        final TokenHold tokens =
                new TokenHold(
                        origin -> {
                            throw new StoreException.VaultLocked(origin.toString());
                        },
                        Duration.ofSeconds(30));
        final TrackedStores stores =
                StoreConfiguration.adapters(environment, tokens, LimitFactors.DEFAULT);
        final TrackedProject project = StandInBoard.project();
        final PlanningStore started = stores.open(project, () -> project);
        try {
            assertThatThrownBy(started::board)
                    .as("a first read needs the vault and the adapter")
                    .isInstanceOf(StoreException.VaultLocked.class);
        } finally {
            started.retire();
        }

        try (Stream<Path> files = Files.list(cache)) {
            assertThat(files.toList()).as("no planner board cache is created").isEmpty();
        }
        try (Stream<Path> files = Files.list(state)) {
            assertThat(files.toList()).as("a start with no saves persists no state").isEmpty();
        }
    }

    // Harm: a person who set longer limits for a slow line still has each write given up after the
    // plain time, before the tracker's lookup of a lost answer ended.
    @Test
    void aWriteIsGivenNinetySecondsTimesTheServicesFactor() {
        final List<Duration> given = new ArrayList<>();
        final StandInTracker board =
                new StandInTracker(new VirtualClock(), StandInBoard.WORKFLOW.states(), () -> false);
        StandInBoard.fill(board);
        final IssueTracker tracker =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        return board.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        given.add(within);
                        return board.execute(batches, within);
                    }
                };
        for (final LimitFactors limits :
                List.of(
                        LimitFactors.DEFAULT,
                        new LimitFactors(
                                BigDecimal.TWO, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE))) {
            final TrackedProject project = StandInBoard.project();
            final PlanningStore store =
                    StoreConfiguration.adapters(
                                    new TokenHold(
                                            origin -> "invented-token-0123456789",
                                            Duration.ofMinutes(1)),
                                    adapter -> (access, ref) -> tracker,
                                    limits)
                            .open(project, () -> project);
            store.comment(store.board().issues().getFirst().id(), "A word.");
            store.retire();
        }

        assertThat(given).containsExactly(Duration.ofSeconds(90), Duration.ofSeconds(180));
    }

    @Test
    void aSourceThatIsNoCloneUrlIsRefusedByName() {
        // Git would read a local path or an option where the planner expects a remote.
        assertThatThrownBy(() -> projects.put("alpha", "/home/person/git/p", null))
                .as("a local path")
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> {
                            assertThat(refusal.name()).as("its name").isEqualTo("NotACloneUrl");
                            assertThat(refusal.parameters())
                                    .as("what it names")
                                    .containsEntry("project", "alpha");
                        });
        assertThatThrownBy(
                        () -> projects.put("alpha", "https://github.com/porelo-ai/-my.git", null))
                .as("a URL whose last part is no repository name")
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal ->
                                assertThat(refusal.name())
                                        .as("its name")
                                        .isEqualTo("NotACloneUrl"));
    }

    @Test
    void aBranchGitWouldReadAsSomethingElseIsRefusedByName() {
        // A branch like '--upload-pack=x' or '../x' would reach git's command line.
        assertThatThrownBy(
                        () ->
                                projects.put(
                                        "alpha",
                                        "https://github.com/porelo-ai/porelo-project.git",
                                        "--upload-pack=x"))
                .as("a branch that is an option")
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> {
                            assertThat(refusal.name()).as("its name").isEqualTo("InvalidName");
                            assertThat(refusal.parameters())
                                    .as("what it names")
                                    .containsEntry("project", "alpha");
                        });
    }
}
