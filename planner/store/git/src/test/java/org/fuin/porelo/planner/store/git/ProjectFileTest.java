package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProjectFileTest {

    private static final CloneUrl OWN = new CloneUrl("git@github.com:porelo-ai/porelo-project.git");

    private static final String PROJECT =
            """
            project:
                name: "porelo"
                central: "git@github.com:porelo-ai/porelo-project.git"
            repositories:
                core:
                    central: "git@github.com:porelo-ai/porelo.git"
                frontend:
                    central: "https://github.com/porelo-ai/porelo-frontend"
            """;

    /** Serves the own repository's files at one commit and records what was fetched. */
    private static final class Files implements Remote {

        private final Map<String, String> files = new HashMap<>();

        private final Map<String, String> fetched = new HashMap<>();

        private String commit = "c1";

        private int fetches;

        /** Why the remote's default branch cannot be fetched, or null while it can. */
        private @Nullable GitFailure noDefault;

        /** How often the remote was asked for a head, each a call that asks the login. */
        private int heads;

        /** The default branch's commit, or null while it is the one commit served. */
        private @Nullable String defaults;

        @Override
        public String head(
                final String repository, final CloneUrl url, final @Nullable String branch) {
            heads++;
            return commit;
        }

        /** One call for both, as one ls-remote of both refs. */
        @Override
        public Heads heads(final String repository, final CloneUrl url, final String branch) {
            heads++;
            return new Heads(
                    commit, noDefault != null ? null : defaults == null ? commit : defaults);
        }

        @Override
        public String fetch(
                final String repository, final CloneUrl url, final @Nullable String branch) {
            fetched.put(repository, url.value() + "@" + branch);
            fetches++;
            return commit;
        }

        /** The one commit served is also the default branch's. */
        @Override
        public String fetchDefault(final String repository, final CloneUrl url) {
            if (noDefault != null) {
                throw noDefault;
            }
            return defaults == null ? commit : defaults;
        }

        @Override
        public Optional<String> read(
                final String repository, final String commit, final String path) {
            return Optional.ofNullable(files.get(repository + "@" + commit + ":" + path));
        }
    }

    private static Files with(final String project) {
        final Files remote = new Files();
        remote.files.put("porelo-project@c1:project.yml", project);
        return remote;
    }

    @Test
    void theOwnRepositoryComesFirstAndTheOthersFollowInTheFilesOrder() {
        final Files remote = with(PROJECT);
        final List<Repository> repositories = ProjectFile.repositories(remote, OWN, "main", 10);
        assertThat(repositories)
                .as(
                        "the own repository first, with the branch the window named, read in the"
                                + " project's name; the others on their default branch, each read"
                                + " in its key")
                .containsExactly(
                        new Repository("porelo-project", OWN, "main", "porelo"),
                        new Repository(
                                "porelo",
                                new CloneUrl("git@github.com:porelo-ai/porelo.git"),
                                null,
                                "core"),
                        new Repository(
                                "porelo-frontend",
                                new CloneUrl("https://github.com/porelo-ai/porelo-frontend"),
                                null,
                                "frontend"));
        assertThat(remote.fetched)
                .as("only the own repository fetched, on its branch")
                .containsExactly(Map.entry("porelo-project", OWN.value() + "@main"));
    }

    // Harm: a project file whose repositories key is empty or null refused as an error, or read as
    // one repository, so a project of one repository cannot be planned.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "absent|",
                "empty|repositories:",
                "null|repositories: null",
            })
    void aProjectFileWithoutRepositoriesHasOnlyItsOwn(
            final String kind, final @Nullable String key) {
        final String text =
                """
                project:
                    name: "porelo"
                    central: "git@github.com:porelo-ai/porelo-project.git"
                """
                        + (key == null ? "" : key + "\n");
        final List<Repository> repositories = ProjectFile.repositories(with(text), OWN, "main", 10);

        assertThat(repositories)
                .as("a file with %s repositories names its own repository alone", kind)
                .containsExactly(new Repository("porelo-project", OWN, "main", "porelo"));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "name: \"porelo\"|name: \"Porelo Project\"|project.yml project name",
                "name: \"porelo\"||missing required field name",
                "core:|Core:|project.yml repositories.Core",
                "core:|porelo:|the key is the project's name",
            })
    void aProjectWhoseFoldersCannotBeToldIsRefused(
            final String from, final @Nullable String to, final String words) {
        // Harm: a task's brief points at a folder Porelo never makes, or at another repository's.
        final Files remote = with(PROJECT.replace(from, to == null ? "" : to));
        assertThatThrownBy(() -> ProjectFile.repositories(remote, OWN, null, 10))
                .as("a project whose folders cannot be told")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("porelo-project")
                .hasMessageContaining(words);
    }

    @Test
    void aMissingProjectFileIsRefusedNamingIt() {
        // Without it the planner would show a project of one repository as if it were whole.
        assertThatThrownBy(() -> ProjectFile.repositories(new Files(), OWN, null, 10))
                .as("no project.yml")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("porelo-project")
                .hasMessageContaining("project.yml is missing");
    }

    @Test
    void aProjectFileNamingAnotherOwnRepositoryIsRefused() {
        // The window named one repository; a file naming another would build a board the window
        // did not ask for.
        final Files remote =
                with(PROJECT.replace("porelo-ai/porelo-project.git", "porelo-ai/porelo-other.git"));
        assertThatThrownBy(() -> ProjectFile.repositories(remote, OWN, null, 10))
                .as("another own repository")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining(
                        "project.yml names its own repository 'porelo-other', not 'porelo-project'");
    }

    @Test
    void aProjectFileTheLibraryRefusesIsUnreadableNotACrash() {
        final Files remote = with("project: [not, a, mapping]\n");
        assertThatThrownBy(() -> ProjectFile.repositories(remote, OWN, null, 10))
                .as("a broken project.yml")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("porelo-project");
    }

    // Prevents a credential in a central project.yml names from reaching the window or the log.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "me:s3cret@git.example.org:porelo-ai/porelo.git | s3cret",
                "https://me:pa@ssword@git.example.org/porelo-ai/porelo.git | ssword",
                "https://me:pa/ssword@git.example.org/porelo-ai/porelo.git | ssword",
                "https://ghp_secretToken@git.example.org/porelo-ai/porelo.git | secretToken",
                "https://git.example.org/porelo-ai/porelo.git?access_token=s3cret | s3cret"
            })
    void aRefusedCentralsCredentialNeverReachesTheRefusal(
            final String central, final String secret) {
        final Files remote = with(PROJECT.replace("git@github.com:porelo-ai/porelo.git", central));

        assertThatThrownBy(() -> ProjectFile.repositories(remote, OWN, null, 10))
                .as("refused naming the key, never the credential %s", secret)
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("central")
                .hasMessageNotContaining(secret);
    }

    @Test
    void moreRepositoriesThanTheBoundAreRefused() {
        // Every repository is a clone and a fetch on each check; a file naming thousands would fill
        // the disk and the network.
        assertThatThrownBy(() -> ProjectFile.repositories(with(PROJECT), OWN, null, 2))
                .as("three repositories over a bound of two")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("project.yml names 3 repositories, more than 2");
    }

    @Test
    void aUrlWhoseLastPartIsNoRepositoryNameIsRefusedBeforeAnythingIsFetched() {
        // A fetch would run with the person's login for a name the store cannot even report.
        final Files remote = with(PROJECT);
        assertThatThrownBy(
                        () ->
                                ProjectFile.repositories(
                                        remote,
                                        new CloneUrl("https://github.com/porelo-ai/_repo.git"),
                                        null,
                                        10))
                .as("a repository name that starts with an underscore")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no repository name");
        assertThat(remote.fetched).as("nothing fetched").isEmpty();
    }

    @Test
    void aRepositoryNamedWithCapitalsIsReadUnderItsNameInLowerCaseWithItsUrlAsWritten() {
        // Harm: a project on a repository whose forge name has capitals cannot be planned at all,
        // or the window's spelling and the file's differ and the project is refused.
        final CloneUrl capitals = new CloneUrl("https://github.com/porelo-ai/Porelo-Project.git");
        assertThat(ProjectFile.repositories(with(PROJECT), capitals, "main", 10).getFirst())
                .as("the window's URL with capitals, the file's in lower case")
                .isEqualTo(new Repository("porelo-project", capitals, "main", "porelo"));
        final Files written =
                with(
                        PROJECT.replace(
                                "porelo-ai/porelo-project.git", "porelo-ai/Porelo-Project.git"));
        assertThat(ProjectFile.repositories(written, OWN, "main", 10).getFirst())
                .as("the file's central with capitals, the window's URL in lower case")
                .isEqualTo(new Repository("porelo-project", OWN, "main", "porelo"));
    }

    private static final CloneUrl HTTPS_OWN =
            new CloneUrl("https://github.com/porelo-ai/porelo-project.git");

    private static final String TRACKED =
            """
            project:
                name: "porelo"
                central: "https://github.com/porelo-ai/porelo-project.git"
            repositories:
                frontend:
                    central: "https://github.com/porelo-ai/porelo-frontend"
            tracker:
                kind: adapter
                adapter: github
                board: "https://github.com/orgs/porelo-ai/projects/7"
            """;

    /**
     * Puts a tracked project's files at a commit: the text's lines from {@code tracker:} on are the
     * planner's own file, those before it Porelo's project file.
     */
    private static void put(final Files remote, final String commit, final String text) {
        final int at = text.indexOf("tracker:");
        remote.files.put("porelo-project@" + commit + ":project.yml", text.substring(0, at));
        remote.files.put("porelo-project@" + commit + ":planner.yml", text.substring(at));
    }

    private static Files tracked(final String project) throws java.io.IOException {
        final Files remote = new Files();
        put(remote, "c1", project);
        remote.files.put(
                "porelo-project@c1:stories/workflow.yml",
                java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/test/resources/workflow.yml")));
        return remote;
    }

    @Test
    void aTrackedProjectIsHandedOnWithItsForgeOwnerAndFiles() throws Exception {
        // Harm: a project a tracker keeps opened as files, or asked of another forge than its own.
        final ProjectFile.Opened opened = ProjectFile.read(tracked(TRACKED), HTTPS_OWN, "main", 10);

        final org.fuin.porelo.planner.store.TrackedProject project = opened.tracked();
        assertThat(project).as("a tracker named").isNotNull();
        assertThat(project.forge())
                .as("the own repository's host")
                .isEqualTo(java.net.URI.create("https://github.com"));
        assertThat(List.of(project.owner(), project.kind(), project.filesCommit()))
                .as("the tracker as the file names it, and the commit its files were read at")
                .containsExactly("porelo-ai", "adapter", "c1");
        assertThat(project.repositories())
                .as("the repositories, the own first, each with the folder Porelo reads it in")
                .containsExactly(
                        new ProjectRepository("porelo-project", "porelo"),
                        new ProjectRepository("porelo-frontend", "frontend"));
        assertThat(ProjectFile.read(with(PROJECT), OWN, null, 10).tracked())
                .as("the project file alone does not configure a tracker")
                .isNull();
    }

    @Test
    void aTrackedProjectOnAForgeWithAPortOfItsOwnIsHandedOnWithThatPort() throws Exception {
        // Harm: a project on an Enterprise Server answering on a port of its own can never be
        // opened, or its forge is taken without the port, so the token is asked for, and the
        // board's address checked against, another service of the host.
        final String text = TRACKED.replace("https://github.com/", "https://ghes.example:8443/");
        final CloneUrl own = new CloneUrl("https://ghes.example:8443/porelo-ai/porelo-project.git");

        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(tracked(text), own, "main", 10).tracked();

        assertThat(project).as("a tracker named").isNotNull();
        assertThat(project.forge())
                .as("the own repository's origin, port included")
                .isEqualTo(java.net.URI.create("https://ghes.example:8443"));
        assertThat(project.board())
                .isEqualTo("https://ghes.example:8443/orgs/porelo-ai/projects/7");
        assertThat(project.owner()).isEqualTo("porelo-ai");
    }

    @Test
    void aLocalTrackerIsHandedOnWithoutForgeOrOwner() throws Exception {
        // Harm: a project kept in a local directory cannot open, or is asked of a forge.
        final String text =
                TRACKED.replace(
                                "kind: adapter\n    adapter: github\n    board: \"https://github.com/orgs/porelo-ai/projects/7\"",
                                "kind: local")
                        .replace(
                                "https://github.com/porelo-ai/porelo-frontend",
                                "https://forge.example.org/team/porelo-frontend");
        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(tracked(text), HTTPS_OWN, "main", 10).tracked();

        assertThat(project).as("a tracker named").isNotNull();
        assertThat(project.forge()).as("no forge is asked").isNull();
        assertThat(List.of(project.kind(), project.owner()))
                .as("the kind alone")
                .containsExactly("local", "");
        assertThat(project.repositories())
                .as("repositories on any host")
                .containsExactly(
                        new ProjectRepository("porelo-project", "porelo"),
                        new ProjectRepository("porelo-frontend", "frontend"));
    }

    @Test
    void aTrackedProjectNamingItsRepositoriesBySshIsAskedOfTheirHttpsHost() throws Exception {
        // Harm: a project whose remotes are ssh cannot be kept by a tracker, or its token is asked
        // of another host than the one the repositories stand on.
        final String text =
                TRACKED.replace(
                                "https://github.com/porelo-ai/porelo-project.git",
                                "git@github.com:porelo-ai/porelo-project.git")
                        .replace(
                                "https://github.com/porelo-ai/porelo-frontend",
                                "git@GitHub.com:Porelo-AI/porelo-frontend.git");
        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(
                                tracked(text),
                                new CloneUrl("git@github.com:porelo-ai/porelo-project.git"),
                                null,
                                10)
                        .tracked();

        assertThat(project).as("a tracker named").isNotNull();
        assertThat(List.of(project.forge().toString(), project.owner()))
                .as("the https host and the owner the ssh addresses name")
                .containsExactly("https://github.com", "porelo-ai");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "project: porelo-ai/7|a project beside the board",
                "extra: 1|a key the planner does not know",
            })
    void aTrackerWithAKeyOfNoAdapterTrackerIsRefused(final String tracker, final String why)
            throws Exception {
        // Harm: a setting that no longer counts passed over, so the person believes it holds.
        final String text = TRACKED.replace("adapter: github", "adapter: github\n    " + tracker);
        assertThatThrownBy(() -> ProjectFile.read(tracked(text), HTTPS_OWN, null, 10))
                .as(why)
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("an adapter tracker names kind, adapter and board");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "https://gitlab.example.org/porelo-ai/porelo-frontend|another host",
                "https://github.com/other-org/porelo-frontend|another owner",
                "git@gitlab.example.org:porelo-ai/porelo-frontend.git|another host by ssh",
                "git@github.com:other-org/porelo-frontend.git|another owner by ssh",
                "git@github.com:porelo-ai/team/porelo-frontend.git|a deeper path by ssh",
                "ssh://git@github.com/porelo-ai/porelo-frontend|an ssh URL",
                "https://github.com:8443/porelo-ai/porelo-frontend|another port of the host",
                "https://github.com:443/porelo-ai/porelo-frontend|https's own port spelled out",
                "https://github.com:0/porelo-ai/porelo-frontend|a port no connection reaches",
            })
    void aTrackedProjectsRepositoryElsewhereThanItsOwnIsRefused(
            final String central, final String why) throws Exception {
        // Harm: the token of the own repository's forge sent along for a repository elsewhere.
        final String text =
                TRACKED.replace("https://github.com/porelo-ai/porelo-frontend", central);
        assertThatThrownBy(() -> ProjectFile.read(tracked(text), HTTPS_OWN, null, 10))
                .as(why)
                .isInstanceOf(StoreException.Unreadable.class);
    }

    @Test
    void aTrackerOfAKindThatIsNoLowerCaseNameIsRefused() throws Exception {
        // Harm: a kind no store keeps read on as if the file were well formed.
        final String text = TRACKED.replace("kind: adapter", "kind: UPPER");
        assertThatThrownBy(() -> ProjectFile.read(tracked(text), HTTPS_OWN, null, 10))
                .as("a kind in capitals")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("kind");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "https://gitlab.example.org/porelo-ai/porelo-project.git|another host",
                "https://github.com/other-org/porelo-project.git|another owner",
            })
    void aTrackedProjectWhoseOwnCentralStandsElsewhereIsRefused(
            final String central, final String why) throws Exception {
        // Harm: the file tells every other reader the stories live elsewhere than the tracker the
        // person's token is used on.
        final String text =
                TRACKED.replace("https://github.com/porelo-ai/porelo-project.git", central);
        assertThatThrownBy(() -> ProjectFile.read(tracked(text), HTTPS_OWN, null, 10))
                .as(why)
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("own repository's central");
    }

    private static final String SHORT_WORKFLOW =
            """
            states:
              - {name: Building, closed: false, working: true}
              - {name: Review, closed: false, review: true}
              - {name: Finished, closed: true}
            phases:
              - {name: All, states: [Building, Review, Finished]}
            """;

    @Test
    void aTrackedProjectWhoseKeyIsNoFolderIsRefusedAtOpeningAndAtEveryReadNamingTheKey()
            throws Exception {
        // Harm: a tracked project opened with a folder Porelo never makes, so its assistant reads
        // nothing; the planner refuses the project and names the key to set right.
        final String broken = TRACKED.replace("frontend:", "Core:");
        assertThatThrownBy(() -> ProjectFile.read(tracked(broken), HTTPS_OWN, null, 10))
                .as("opened with a key that is no folder name")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("porelo-project")
                .hasMessageContaining("project.yml repositories.Core");

        final Files remote = tracked(TRACKED);
        final org.fuin.porelo.planner.store.TrackedProject first =
                java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked());
        final ProjectFile.Again again =
                new ProjectFile.Again(
                        remote, () -> () -> {}, HTTPS_OWN, null, 10, null, first, null);
        remote.commit = "c2";
        put(remote, "c2", broken);
        assertThatThrownBy(again::current)
                .as("the opened project's read once its head names such a key")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("project.yml repositories.Core");
    }

    @Test
    void aLookAtAProjectOnANamedBranchAsksTheRemoteOnce() throws Exception {
        // Harm: every save's settings check waiting for Porelo's helper twice, once for the
        // branch and once for the default branch the work rules count from.
        final Files remote = tracked(TRACKED);
        final org.fuin.porelo.planner.store.TrackedProject first =
                java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, "main", 10).tracked());
        final ProjectFile.Again again =
                new ProjectFile.Again(
                        remote, () -> () -> {}, HTTPS_OWN, "main", 10, WORK, first, null);
        again.current();
        remote.heads = 0;

        again.current();

        assertThat(remote.heads).as("one call for the branch and the default branch").isEqualTo(1);
    }

    @Test
    void aLookThatWaitsForTheProjectsFilesCountsAWaitForALockAndAFreeOneNone() throws Exception {
        // Harm: a call that stands behind another one's Git read looks like slow code, or a wait
        // nobody had makes the average wait look shorter than it is.
        final Files remote = tracked(TRACKED);
        final org.fuin.porelo.planner.store.TrackedProject first =
                java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked());
        final ProjectLock busy =
                new ProjectLock() {
                    @Override
                    public Held acquire() {
                        return () -> {};
                    }

                    @Override
                    public java.util.Optional<Held> acquire(final java.time.Duration most) {
                        return java.util.Optional.empty();
                    }
                };

        assertThat(lookLine(remote, first, busy)).as("held by another").contains(", lock 1 in ");
        assertThat(lookLine(remote, first, () -> () -> {})).as("free").contains(", lock 0 in 0 us");
    }

    private static String lookLine(
            final Files remote,
            final org.fuin.porelo.planner.store.TrackedProject first,
            final ProjectLock lock) {
        final var phases = org.fuin.porelo.planner.store.CallPhases.open(System::nanoTime);
        new ProjectFile.Again(remote, lock, HTTPS_OWN, null, 10, null, first, null).current();
        return phases.end();
    }

    @Test
    void theProjectFilesTextIsTheOneTheRemoteHoldsNow() throws Exception {
        // Harm: the person adds the lines named and is told again that they are missing.
        final Files remote = tracked(TRACKED);
        final ProjectFile.Again again =
                new ProjectFile.Again(
                        remote,
                        () -> () -> {},
                        HTTPS_OWN,
                        null,
                        10,
                        null,
                        java.util.Objects.requireNonNull(
                                ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked()),
                        null);
        remote.commit = "c2";
        put(remote, "c2", "signed: [planner]\n" + TRACKED);

        assertThat(again.projectFile()).as("the text as pushed").contains("signed: [planner]");
        remote.commit = "c3";
        assertThatThrownBy(again::projectFile)
                .as("a commit without the file")
                .isInstanceOf(StoreException.Unreadable.class);
    }

    @Test
    void aTrackedProjectsFilesAreReadAgainOnlyWhenTheOwnHeadMoved() throws Exception {
        // Harm: a workflow changed in the own repository never seen until the project is opened
        // anew, or the files fetched on every look at the board.
        final Files remote = tracked(TRACKED);
        final ProjectLock lock = () -> () -> {};
        final org.fuin.porelo.planner.store.TrackedProject first =
                java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked());
        final ProjectFile.Again again =
                new ProjectFile.Again(remote, lock, HTTPS_OWN, null, 10, null, first, null);
        final int fetchesAtOpening = remote.fetches;

        assertThat(again.current()).as("the head where it was").isSameAs(first);
        assertThat(remote.fetches).as("nothing fetched again").isEqualTo(fetchesAtOpening);

        remote.commit = "c2";
        put(remote, "c2", TRACKED);
        remote.files.put("porelo-project@c2:stories/workflow.yml", SHORT_WORKFLOW);
        final org.fuin.porelo.planner.store.TrackedProject moved = again.current();

        assertThat(moved.filesCommit()).as("the commit the files are read at").isEqualTo("c2");
        assertThat(moved.workflow().states())
                .as("the workflow of the moved head")
                .containsExactly("Building", "Review", "Finished");
        assertThat(again.current()).as("kept while the head stays").isSameAs(moved);

        // Harm: a tracked project's own repository that dropped its stories/ stops every read and
        // every save of a board whose stories and issues live in the tracker.
        remote.commit = "c3";
        put(remote, "c3", TRACKED);
        assertThat(again.current().workflow().states())
                .as("the workflow the planner carries, at a head without stories/workflow.yml")
                .startsWith("New", "In Pre-Analysis", "Accepted")
                .endsWith("Finished", "Rejected")
                .hasSize(15)
                .contains("Backlog check")
                .doesNotContain("Rework");
        assertThat(
                        org.fuin.porelo.planner.core.StoryState.of(
                                        again.current().workflow(), java.util.List.of("Rejected"))
                                .map(org.fuin.porelo.planner.core.StoryState::review))
                .as("the carried workflow still gives each story its state, waiting in Review")
                .hasValue("Review");
        assertThat(again.current().workflow().working())
                .as("the states the carried workflow marks as working")
                .containsExactly(
                        "In Pre-Analysis",
                        "In analysis",
                        "Under estimation",
                        "Backlog check",
                        "Implementing",
                        "Reading",
                        "Reworking");

        assertThat(again.current().workflow().preAnalysis())
                .as("the state a story without issues is accepted into")
                .isEqualTo("In Pre-Analysis");
        assertThat(again.current().workflow().afterPreAnalysis())
                .as("the state its first issues are made in")
                .isEqualTo("Accepted");
        assertThat(again.current().workflow().keepsOwnState("In Pre-Analysis", true))
                .as("an empty story stands there by its own state")
                .isTrue();

        remote.commit = "c4";
        remote.files.put("porelo-project@c4:project.yml", "project: [");
        assertThatThrownBy(again::current)
                .as("files that cannot be read at the moved head")
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(again::current)
                .as("never the project read before, shown as the head's")
                .isInstanceOf(StoreException.class);
    }

    @Test
    void aTrackerOnlyPoreloProjectFileNamesIsNotRead() throws Exception {
        // Harm: the planner opens a tracker from Porelo's own file, which carries no setting of the
        // planner, instead of refusing the unconfigured project.
        final Files remote = new Files();
        remote.files.put("porelo-project@c1:project.yml", TRACKED);

        assertThat(ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked())
                .as("no planner.yml, so no tracker, whatever project.yml names")
                .isNull();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "velocity: 3|planner.yml: unknown key 'velocity'",
                "readings: here|planner.yml: unknown key 'readings'",
            })
    void aPlannerFileNamingAKeyItDoesNotKnowIsRefusedNamingTheKey(
            final String line, final String said) throws Exception {
        // Harm: a setting the planner does not know passed over, so the person believes it holds.
        final Files remote = tracked(TRACKED + line + "\n");

        assertThatThrownBy(() -> ProjectFile.read(remote, HTTPS_OWN, null, 10))
                .as("refused, never a silent default")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining(said);
    }

    @Test
    void theProjectIsOpenedAtItsHeadAndAPlannerFileOfALaterCommitIsNotRead() throws Exception {
        // Harm: a tracker of another commit than the project's files mixed into the
        // project read at the head.
        final Files remote = tracked(TRACKED);
        remote.files.put(
                "porelo-project@c2:project.yml", TRACKED.substring(0, TRACKED.indexOf("tracker:")));
        remote.files.put("porelo-project@c2:planner.yml", "tracker: {kind: local}\nvelocity: 3\n");

        final org.fuin.porelo.planner.store.TrackedProject atHead =
                java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked());
        assertThat(atHead.filesCommit()).as("read at the head").isEqualTo("c1");
        assertThat(atHead.kind()).as("the head's tracker").isEqualTo("adapter");

        remote.commit = "c2";
        assertThatThrownBy(() -> ProjectFile.read(remote, HTTPS_OWN, null, 10))
                .as("the later commit's files are read once the head stands there")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("planner.yml: unknown key 'velocity'");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"working", "review"})
    void aWorkflowFileMarkingNoStateSoRefusesTheProjectNamingTheFileAndTheMark(final String mark)
            throws Exception {
        // Harm: a project read without the marks lets a hand move into a state a run works in.
        final Files remote = tracked(TRACKED);
        remote.files.computeIfPresent(
                "porelo-project@c1:stories/workflow.yml",
                (key, text) -> text.replace(", " + mark + ": true", ""));
        assertThatThrownBy(() -> ProjectFile.read(remote, HTTPS_OWN, null, 10))
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("stories/workflow.yml")
                .hasMessageContaining("no state is marked " + mark + ": true");
    }

    @Test
    void aFaultInTheWorkRulesRefusesNoProjectAndLeavesTheMarksOfItsWorkflow() throws Exception {
        // Harm: one bad line in the work rules hides the board or opens a working state.
        final Files remote = tracked(TRACKED);
        remote.files.put("porelo-project@c1:stories/work.yml", "work: [");
        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked();
        assertThat(project).as("a tracker named").isNotNull();
        assertThat(project.toString())
                .as("the tracked project, which carries no work rule and so no fault of one")
                .doesNotContain("work.yml");
        assertThat(project.workflow().working()).as("the marks").contains("Implementing");
        assertThat(project.workflow().review()).as("the review state").isEqualTo("Review");
    }

    /** The path of the file the planner reads beside the project's own. */
    private static final String WORK = "stories/work.yml";

    private static ProjectFile.Again again(final Files remote) {
        final ProjectFile.Opened opened = ProjectFile.read(remote, HTTPS_OWN, "main", 10, WORK);
        return new ProjectFile.Again(
                remote,
                () -> () -> {},
                HTTPS_OWN,
                "main",
                10,
                WORK,
                java.util.Objects.requireNonNull(opened.tracked()),
                opened.beside());
    }

    private static DefaultFile beside(final ProjectFile.Again again) {
        return java.util.Objects.requireNonNull(again.beside());
    }

    @Test
    void aFileEditedOnTheDefaultBranchAloneIsReadAnewAndTheProjectIsKept() throws Exception {
        // Harm: work rules edited on the default branch never reach a project opened on another,
        // or the edit has every item of its board read again.
        final Files remote = tracked(TRACKED);
        remote.defaults = "d1";
        remote.files.put("porelo-project@d1:" + WORK, "work: {}");
        final ProjectFile.Again again = again(remote);
        final org.fuin.porelo.planner.store.TrackedProject first = again.current();
        assertThat(beside(again).text()).as("the file as opened").isEqualTo("work: {}");
        remote.defaults = "d2";
        remote.files.put("porelo-project@d2:" + WORK, "work: {Implementing: {}}");

        assertThat(again.current()).as("the project, whose own files stand").isSameAs(first);
        assertThat(beside(again).text())
                .as("the file as the default branch holds it now")
                .isEqualTo("work: {Implementing: {}}");
    }

    @Test
    void aDefaultBranchLostAndFoundAgainIsToldAndReadAgain() throws Exception {
        // Harm: a default branch that cannot be read stops every look at the board and every save,
        // or its file stays unread after the branch is back.
        final Files remote = tracked(TRACKED);
        remote.files.put("porelo-project@c1:" + WORK, "work: {}");
        final ProjectFile.Again again = again(remote);
        remote.noDefault =
                new GitFailure(GitFailure.Kind.FAILED, "the remote names no default branch");

        assertThat(again.current().workflow().working())
                .as("the project while the branch is gone")
                .contains("Implementing");
        assertThat(beside(again).failure())
                .as("why the file is not known")
                .isEqualTo("the remote names no default branch");
        assertThat(beside(again).text()).as("no text of an earlier read").isNull();

        remote.noDefault = null;
        again.current();

        assertThat(beside(again).text()).as("the file once the branch is back").isNotNull();
        assertThat(beside(again).failure()).as("no failure any more").isNull();
    }

    @Test
    void aDefaultBranchThatCannotBeFetchedRefusesNoProject() throws Exception {
        // Harm: a project on another branch cannot be opened, its board hidden, because only the
        // branch its work rules count from is missing.
        final Files remote = tracked(TRACKED);
        remote.noDefault =
                new GitFailure(GitFailure.Kind.FAILED, "the remote names no default branch");

        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(remote, HTTPS_OWN, "main", 10, WORK).tracked();

        assertThat(project).as("the project with its tracker").isNotNull();
        assertThat(project.workflow().working()).as("its workflow").contains("Implementing");
    }

    @Test
    void aBoxOnAWorkingStateRefusesTheProjectNamingTheState() throws Exception {
        // Harm: a box over a working state would move a story into work without starting it.
        final Files remote = tracked(TRACKED);
        remote.files.computeIfPresent(
                "porelo-project@c1:stories/workflow.yml",
                (key, text) ->
                        text.replace(
                                "{name: In analysis, closed: false, working: true}",
                                "{name: In analysis, closed: false, working: true, box: Analyze}"));
        assertThatThrownBy(() -> ProjectFile.read(remote, HTTPS_OWN, null, 10))
                .as("the load fails and names the working state")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("state In analysis is a working state");
    }

    @Test
    void theCarriedTrackedWorkflowServesItsFourBoxes() throws Exception {
        // Harm: a tracked project without its own workflow shows no box, so no story is accepted,
        // finished or rejected on its board.
        final Files remote = tracked(TRACKED);
        remote.files.remove("porelo-project@c1:stories/workflow.yml");
        final org.fuin.porelo.planner.store.TrackedProject project =
                ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked();
        assertThat(project).as("a tracker named").isNotNull();
        assertThat(project.workflow().boxes())
                .as("the boxes of the carried workflow, in its order")
                .containsExactly(
                        Map.entry("Accepted", "Accept"),
                        Map.entry("Backlog", "Straight to Backlog"),
                        Map.entry("Finished", "Prepare finished"),
                        Map.entry("Rejected", "Prepare rejection"));
    }

    @Test
    void theSeedOfTheOwnRepositoryStandsOnTheWorkflowAtTheSameCommitAndNoneWhereTheFileIsMissing()
            throws Exception {
        // Harm: a new project has no expectation for its issues although its repository gives one.
        final Files remote = tracked(TRACKED);
        assertThat(seed(remote)).as("no file, no seed").isEmpty();

        remote.files.put("porelo-project@c1:stats/seed.csv", "size,minutes\nM,70\nXS,10\nS,27.5\n");

        assertThat(seed(remote))
                .as("the minutes by size, in the sizes' order")
                .containsExactly(Map.entry("XS", 10.0), Map.entry("S", 27.5), Map.entry("M", 70.0));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "''|stats/seed.csv:1: expected the header size,minutes",
                "size;minutes/XS;10|stats/seed.csv:1: expected the header size,minutes",
                "size,minutes/XS,10/XXL,10|stats/seed.csv:3: the size is none of [XS, S, M, L, XL]",
                "size,minutes/XS,10/XS,20|stats/seed.csv:3: duplicate size XS",
                "size,minutes/XS,0|stats/seed.csv:2: the minutes of XS are no number above 0",
                "size,minutes/XS,-5|stats/seed.csv:2: expected a size and its minutes",
                "size,minutes/XS,ten|stats/seed.csv:2: expected a size and its minutes",
                "size,minutes/XS,10,S|stats/seed.csv:2: expected a size and its minutes",
                "size,minutes//XS,10|stats/seed.csv:2: expected a size and its minutes",
            })
    void aSeedThatCannotBeReadRefusesTheProjectNamingTheFileAndTheLine(
            final String lines, final String said) throws Exception {
        // Harm: a mistyped figure passed over, so every estimate of the size rests on nothing and
        // nobody is told.
        final Files remote = tracked(TRACKED);
        remote.files.put("porelo-project@c1:stats/seed.csv", lines.replace('/', '\n'));

        assertThatThrownBy(() -> ProjectFile.read(remote, HTTPS_OWN, null, 10))
                .as("refused, never a silent default")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining(said);
    }

    private static Map<String, Double> seed(final Files remote) {
        return java.util.Objects.requireNonNull(
                        ProjectFile.read(remote, HTTPS_OWN, null, 10).tracked())
                .workflow()
                .seed();
    }
}
