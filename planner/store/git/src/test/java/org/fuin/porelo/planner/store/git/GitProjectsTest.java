package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A project's cache directory as a new source for the project finds it. */
class GitProjectsTest {

    @TempDir Path dir;

    /** Guards against silently opening an unconfigured project on a tracker it never named. */
    @Test
    void aProjectWithoutATrackerIsRefusedWithTheReason() throws Exception {
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of(
                        "project.yml",
                        """
                        project:
                          name: alpha
                          central: https://github.com/example/porelo-project.git
                        repositories: {}
                        """));
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final Path config = dir.resolve("gitconfig");
            Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
            final GitProjects projects =
                    new GitProjects(
                            Map.of(
                                    "PATH", "/usr/bin:/bin",
                                    "HOME", dir.toString(),
                                    "XDG_CACHE_HOME", dir.resolve("cache").toString(),
                                    "GIT_CONFIG_GLOBAL", config.toString(),
                                    "GIT_CONFIG_NOSYSTEM", "1"),
                            new GitProjects.Settings(
                                    Duration.ofSeconds(5),
                                    Duration.ofSeconds(20),
                                    1 << 20,
                                    1 << 16,
                                    10),
                            (project, source) -> {
                                throw new AssertionError("an unconfigured tracker must not open");
                            });

            assertThatThrownBy(
                            () ->
                                    projects.open(
                                            "alpha",
                                            new CloneUrl(server.url("porelo-project.git")),
                                            null))
                    .as("a project must choose where its planning data lives")
                    .isInstanceOf(StoreException.Unreadable.class)
                    .hasMessageContaining("tracker")
                    .hasMessageContaining("planner.yml")
                    .hasMessageContaining("local");
        }
    }

    private Path project() throws Exception {
        final Path project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("lock"), "");
        Files.createDirectories(project.resolve("porelo-store.git/refs"));
        Files.writeString(project.resolve("porelo-store.git/HEAD"), "ref");
        return project;
    }

    @Test
    void anotherSourceDropsTheClonesOfTheOldOneButKeepsTheLock() throws Exception {
        // A clone fetched for another branch or URL would be read as the new project's.
        final Path project = project();
        GitProjects.keepOnlyFor(project, "url-a\n\n");
        Files.createDirectories(project.resolve("porelo-other.git"));
        GitProjects.keepOnlyFor(project, "url-b\nmain\n");
        assertThat(project.resolve("porelo-store.git")).as("the old clone").doesNotExist();
        assertThat(project.resolve("porelo-other.git")).as("another old clone").doesNotExist();
        assertThat(project.resolve("lock")).as("the lock").exists();
        assertThat(project.resolve(GitProjects.SOURCE))
                .as("the new source recorded")
                .hasContent("url-b\nmain\n");
    }

    @Test
    void theSameSourceKeepsItsClones() throws Exception {
        // The clones are what lets a restarted planner answer at once.
        final Path project = project();
        GitProjects.keepOnlyFor(project, "url-a\n\n");
        Files.createDirectories(project.resolve("porelo-other.git"));
        GitProjects.keepOnlyFor(project, "url-a\n\n");
        assertThat(project.resolve("porelo-other.git")).as("the clone kept").exists();
    }

    @Test
    void aLinkInTheCacheIsRemovedWithoutTouchingWhatItPointsTo() throws Exception {
        // Following it would delete the person's files outside the cache.
        final Path project = project();
        final Path outside = Files.createDirectories(dir.resolve("outside"));
        Files.writeString(outside.resolve("keep.txt"), "mine");
        Files.createSymbolicLink(project.resolve("porelo-link.git"), outside);
        GitProjects.keepOnlyFor(project, "url-b\n\n");
        assertThat(project.resolve("porelo-link.git")).as("the link").doesNotExist();
        assertThat(outside.resolve("keep.txt")).as("the file behind the link").hasContent("mine");
    }

    @Test
    void aClearingThatFailsHalfwayLeavesNoSourceRecorded() throws Exception {
        // The old source still recorded beside half a clone would be read again as whole.
        final Path project = project();
        GitProjects.keepOnlyFor(project, "url-a\n\n");
        final Path stuck = Files.createDirectories(project.resolve("porelo-store.git/objects"));
        Files.writeString(stuck.resolve("pack"), "x");
        Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("r-x------"));
        try {
            assertThatThrownBy(() -> GitProjects.keepOnlyFor(project, "url-b\n\n"))
                    .as("a clone that cannot be deleted")
                    .isInstanceOf(UncheckedIOException.class);
            assertThat(project.resolve(GitProjects.SOURCE))
                    .as("no source recorded after the failure")
                    .doesNotExist();
        } finally {
            Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private static final String PROJECT =
            """
            project:
              name: alpha
              central: https://github.com/example/porelo-project.git
            repositories: {}
            """;

    private static String rules(final String role) {
        return """
        roles:
          %s: {end: findings, workspace: foreign, rights: [openThreads, report]}
        work: {}
        """
                .formatted(role);
    }

    private GitRemote remote(final GitHttpsServer server) throws Exception {
        final Path config = dir.resolve("gitconfig");
        Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
        return new GitRemote(
                Files.createDirectories(dir.resolve("clones")),
                Map.of(
                        "PATH",
                        "/usr/bin:/bin",
                        "HOME",
                        dir.toString(),
                        "GIT_CONFIG_GLOBAL",
                        config.toString(),
                        "GIT_CONFIG_NOSYSTEM",
                        "1"),
                Duration.ofSeconds(5),
                new GitRunner(Duration.ofSeconds(20), 1 << 20),
                1 << 16);
    }

    /** Reads the project's work rules as last opened with the vault locked, then with it open. */
    private DefaultFile[] readAcrossALockedVault(final @Nullable String branch) throws Exception {
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of(
                        "project.yml",
                        PROJECT,
                        "planner.yml",
                        "tracker: {kind: local}\n",
                        "stories/work.yml",
                        rules("tester")));
        repositories.branch("porelo-project", "feature", Map.of("branch.txt", "x"));
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final GitRemote remote = remote(server);
            final CloneUrl own = new CloneUrl(server.url("porelo-project.git"));
            final DefaultFile first = rulesOf(remote, own, branch);
            repositories.repository("porelo-project", Map.of("stories/work.yml", rules("checker")));
            final DefaultFile locked =
                    rulesOf(
                            remote.asLastOpened(
                                    new StoreException.VaultLocked("https://localhost")),
                            own,
                            branch);
            return new DefaultFile[] {first, locked, rulesOf(remote, own, branch)};
        }
    }

    private static DefaultFile rulesOf(
            final Remote remote, final CloneUrl own, final @Nullable String branch) {
        return Objects.requireNonNull(
                ProjectFile.read(remote, own, branch, 10, "stories/work.yml").beside());
    }

    @Test
    void aProjectOnABranchReadAsLastOpenedSaysItsDefaultBranchIsNotChecked() throws Exception {
        // Harm: the rules last fetched are taken as if they stood, and work starts under rules the
        // default branch has since changed.
        final DefaultFile[] read = readAcrossALockedVault("feature");
        assertThat(read[0].checked()).as("opened with the vault open").isTrue();
        assertThat(read[1].text()).as("the file last fetched").isEqualTo(rules("tester"));
        assertThat(read[1].checked()).as("not checked while the vault is locked").isFalse();
        assertThat(read[2].text())
                .as("the default branch as it stands")
                .isEqualTo(rules("checker"));
        assertThat(read[2].checked()).as("checked once the vault is open").isTrue();
    }

    @Test
    void aProjectOnItsDefaultBranchReadAsLastOpenedIsTakenAsItStands() throws Exception {
        // Its rules come from the branch it is on, which the last fetch holds.
        final DefaultFile[] read = readAcrossALockedVault(null);
        assertThat(read[1].checked()).as("the one branch, as last fetched").isTrue();
        assertThat(read[1].text()).as("the file last fetched").isEqualTo(rules("tester"));
    }

    @Test
    void aProjectOpenedWithALockedVaultThatNeverFetchedItsDefaultBranchStands() throws Exception {
        // Harm: a board on this computer is hidden while the vault is locked, only because the
        // default branch of its work rules was never fetched here.
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of("project.yml", PROJECT, "planner.yml", "tracker: {kind: local}\n"));
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final GitRemote remote = remote(server);
            final CloneUrl own = new CloneUrl(server.url("porelo-project.git"));
            ProjectFile.read(remote, own, "main", 10);

            final ProjectFile.Opened locked =
                    ProjectFile.read(
                            remote.asLastOpened(
                                    new StoreException.VaultLocked("https://localhost")),
                            own,
                            "main",
                            10,
                            "stories/work.yml");

            assertThat(locked.tracked()).as("the project as last opened").isNotNull();
            final DefaultFile beside = Objects.requireNonNull(locked.beside());
            assertThat(beside.failure()).as("why its rules are not known").isNotBlank();
            assertThat(beside.checked()).as("told as unchecked").isFalse();
        }
    }

    /** Projects reached through [server], each project opened recorded in [opened]. */
    private GitProjects projects(
            final GitHttpsServer server, final java.util.List<TrackedProject> opened)
            throws Exception {
        final Path config = dir.resolve("gitconfig");
        Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
        return new GitProjects(
                Map.of(
                        "PATH", "/usr/bin:/bin",
                        "HOME", dir.toString(),
                        "XDG_CACHE_HOME", dir.resolve("cache").toString(),
                        "GIT_CONFIG_GLOBAL", config.toString(),
                        "GIT_CONFIG_NOSYSTEM", "1"),
                new GitProjects.Settings(
                        Duration.ofSeconds(5), Duration.ofSeconds(20), 1 << 20, 1 << 16, 10),
                (project, source) -> {
                    opened.add(project);
                    return (org.fuin.porelo.planner.store.PlanningStore)
                            java.lang.reflect.Proxy.newProxyInstance(
                                    getClass().getClassLoader(),
                                    new Class<?>[] {
                                        org.fuin.porelo.planner.store.PlanningStore.class
                                    },
                                    (proxy, method, args) -> {
                                        throw new AssertionError("the store is not used");
                                    });
                });
    }

    /** Opening or reopening a project from a write must identify its project-file read. */
    @Test
    void openingAProjectTimesItsFilesRead() throws Exception {
        // Harm: reopening a project from a write hides a Git read in the planner's own work.
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of("project.yml", PROJECT, "planner.yml", "tracker: {kind: local}\n"));
        final java.util.List<TrackedProject> opened = new java.util.ArrayList<>();
        final AtomicLong nanos = new AtomicLong();
        final String line;
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final GitProjects projects = projects(server, opened);
            final CallPhases phases = CallPhases.open(() -> nanos.getAndAdd(11_000));
            try {
                projects.open("alpha", new CloneUrl(server.url("porelo-project.git")), null);
            } finally {
                line = phases.end();
            }
        }

        assertThat(opened).as("the project was read and its store opened").hasSize(1);
        assertThat(line)
                .as("the project files are read within their own phase")
                .contains("files helper 1 in 11 us");
    }

    @Test
    void openingAProjectWhoseFilesAnotherCallHoldsCountsAWaitForALock() throws Exception {
        // Harm: a call that stands behind another one's Git read looks like slow code.
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of("project.yml", PROJECT, "planner.yml", "tracker: {kind: local}\n"));
        final java.util.concurrent.atomic.AtomicReference<String> line =
                new java.util.concurrent.atomic.AtomicReference<>("");
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final GitProjects projects = projects(server, new java.util.ArrayList<>());
            final CloneUrl own = new CloneUrl(server.url("porelo-project.git"));
            final Path cache =
                    CacheDirectory.of(
                            Map.of("XDG_CACHE_HOME", dir.resolve("cache").toString()), "alpha");
            final Thread opening =
                    new Thread(
                            () -> {
                                final CallPhases phases = CallPhases.open(System::nanoTime);
                                try {
                                    projects.open("alpha", own, null);
                                } finally {
                                    line.set(phases.end());
                                }
                            });
            try (var held =
                    new org.fuin.porelo.planner.store.files.FileProjectLock(cache).acquire()) {
                opening.start();
                final long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (opening.getState() != Thread.State.WAITING) {
                    assertThat(System.nanoTime()).as("the call waits").isLessThan(deadline);
                    Thread.onSpinWait();
                }
            }
            opening.join(20_000);
        }

        assertThat(line.get()).as("the wait stands as a lock's").contains(", lock 1 in ");
    }

    @Test
    void aProjectOpenedBeforeOpensFromItsCloneWithoutTheRemote() throws Exception {
        // Harm: every start waits for the git remote, minutes on a slow or unreachable network,
        // before the adapter's cached board is read, though the clone holds the files last opened.
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of(
                        "project.yml",
                        PROJECT,
                        "planner.yml",
                        "tracker: {kind: local}\n",
                        "stories/work.yml",
                        rules("tester")));
        final java.util.List<TrackedProject> opened = new java.util.ArrayList<>();
        final java.util.List<@Nullable DefaultFile> files = new java.util.ArrayList<>();
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final CloneUrl own = new CloneUrl(server.url("porelo-project.git"));
            files.add(
                    projects(server, opened)
                            .openBeside("alpha", own, null, "stories/work.yml")
                            .file()
                            .get());
            repositories.repository("porelo-project", Map.of("stories/work.yml", rules("checker")));
            files.add(
                    projects(server, opened)
                            .openBeside("alpha", own, null, "stories/work.yml")
                            .file()
                            .get());
        }

        assertThat(opened).as("both starts opened the project").hasSize(2);
        assertThat(files.get(1))
                .as("the rules the clone last opened, not the remote's newer ones")
                .isEqualTo(new DefaultFile(List.of("porelo-project"), rules("tester"), null, true));
    }

    @Test
    void aProjectOnABranchOpensFromTheRemoteWhoseDefaultBranchOnlyItCanCheck() throws Exception {
        // Harm: a start on a branch opened from the clone says the vault is locked and no work can
        // be started, though the vault is open and the remote answers.
        final ServedRepositories repositories = new ServedRepositories(dir);
        repositories.repository(
                "porelo-project",
                Map.of(
                        "project.yml",
                        PROJECT,
                        "planner.yml",
                        "tracker: {kind: local}\n",
                        "stories/work.yml",
                        rules("tester")));
        repositories.branch("porelo-project", "feature", Map.of("branch.txt", "x"));
        final java.util.List<TrackedProject> opened = new java.util.ArrayList<>();
        final java.util.List<@Nullable DefaultFile> files = new java.util.ArrayList<>();
        try (GitHttpsServer server = GitHttpsServer.start(repositories.served(), dir, null)) {
            final CloneUrl own = new CloneUrl(server.url("porelo-project.git"));
            files.add(
                    projects(server, opened)
                            .openBeside("alpha", own, "feature", "stories/work.yml")
                            .file()
                            .get());
            repositories.repository("porelo-project", Map.of("stories/work.yml", rules("checker")));
            files.add(
                    projects(server, opened)
                            .openBeside("alpha", own, "feature", "stories/work.yml")
                            .file()
                            .get());
        }

        assertThat(files.get(1))
                .as("the default branch's rules as the remote has them now")
                .isEqualTo(
                        new DefaultFile(List.of("porelo-project"), rules("checker"), null, true));
    }
}
