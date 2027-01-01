package org.fuin.porelo.planner.store.git;

import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.ScrubbedText;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.jspecify.annotations.Nullable;

/** Reads which repositories a project has from {@code project.yml} in its own repository. */
public final class ProjectFile {

    /** The file, at the root of the project's own repository. */
    public static final String FILE = "project.yml";

    private ProjectFile() {}

    /**
     * Fetches the project's own repository and reads the others from its {@code project.yml}.
     *
     * @param remote reaches the repositories
     * @param own the own repository's clone URL, as the window names it
     * @param branch the own repository's branch, or null for the remote's default
     * @param most the most repositories a project may have, its own included
     * @return the project's repositories, its own first, the others in the file's order
     * @throws IllegalArgumentException if the URL's last part is no repository name
     */
    public static List<Repository> repositories(
            final Remote remote,
            final CloneUrl own,
            final @Nullable String branch,
            final int most) {
        return read(remote, own, branch, most).repositories();
    }

    /**
     * What the own repository's files say of the project: its repositories and the tracker that
     * keeps its stories and issues, if one does.
     *
     * @param repositories the project's repositories, its own first
     * @param tracked the project as its tracker's store opens it, or null when its files keep the
     *     stories and issues
     * @param beside the file asked for beside them, or null when none was or no tracker is named
     */
    public record Opened(
            List<Repository> repositories,
            @Nullable TrackedProject tracked,
            @Nullable DefaultFile beside) {

        /** Copies the list. */
        public Opened {
            repositories = List.copyOf(repositories);
        }
    }

    /**
     * Fetches the project's own repository and reads its {@code project.yml}, and at the same
     * commit the planner's own {@code planner.yml}. Without a tracker the opener refuses the
     * project. For a project a tracker keeps, also its workflow and the minutes it expects per
     * size, after checking that every repository and the tracker's project stand on the own
     * repository's host under its owner. A {@code planner.yml} that cannot be read refuses the
     * project, naming what is wrong.
     *
     * @param remote reaches the repositories
     * @param own the own repository's clone URL, as the window names it
     * @param branch the own repository's branch, or null for the remote's default
     * @param most the most repositories a project may have, its own included
     * @return what the files say
     * @throws IllegalArgumentException if the URL's last part is no repository name
     */
    public static Opened read(
            final Remote remote,
            final CloneUrl own,
            final @Nullable String branch,
            final int most) {
        return read(remote, own, branch, most, null);
    }

    /**
     * Reads the project as {@link #read(Remote, CloneUrl, String, int)} does, and for a project a
     * tracker keeps one more file of its default branch, whose failure refuses nothing.
     *
     * @param remote reaches the repositories
     * @param own the own repository's clone URL, as the window names it
     * @param branch the own repository's branch, or null for the remote's default
     * @param most the most repositories a project may have, its own included
     * @param beside the file's path in the own repository, or null for none
     * @return what the files say
     * @throws IllegalArgumentException if the URL's last part is no repository name
     */
    static Opened read(
            final Remote remote,
            final CloneUrl own,
            final @Nullable String branch,
            final int most,
            final @Nullable String beside) {
        final String name = checkedName(own);
        final String text;
        final String commit;
        try {
            commit = remote.fetchToOpen(name, own, branch);
            text =
                    remote.read(name, commit, FILE)
                            .orElseThrow(
                                    () ->
                                            new StoreException.Unreadable(
                                                    name, FILE + " is missing"));
        } catch (final GitFailure | IllegalArgumentException e) {
            throw refusal(name, e);
        }
        final Project project;
        final Map<String, String> folders;
        try {
            project = Project.read(text);
            folders = Project.folders(text);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(name, ScrubbedText.of(e.getMessage()));
        }
        if (!project.own().equals(name)) {
            throw new StoreException.Unreadable(
                    name,
                    FILE + " names its own repository '" + project.own() + "', not '" + name + "'");
        }
        if (project.centrals().size() > most) {
            throw new StoreException.Unreadable(
                    name,
                    FILE
                            + " names "
                            + project.centrals().size()
                            + " repositories, more than "
                            + most);
        }
        final List<Repository> repositories = new ArrayList<>();
        repositories.add(new Repository(name, own, branch, folder(folders, name)));
        for (final Map.Entry<String, String> central : project.centrals().entrySet()) {
            if (!central.getKey().equals(name)) {
                repositories.add(
                        repository(
                                name,
                                central.getKey(),
                                central.getValue(),
                                folder(folders, central.getKey())));
            }
        }
        // The planner's own settings stand in its own file, read at the same commit; a tracker
        // project.yml may still name is Porelo's to refuse, not the planner's to read.
        final PlannerFile.Tracker tracker;
        try {
            final java.util.Optional<String> planner = remote.read(name, commit, PlannerFile.FILE);
            tracker = planner.isEmpty() ? null : PlannerFile.tracker(planner.get()).orElse(null);
        } catch (final GitFailure e) {
            throw refusal(name, e);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(name, ScrubbedText.of(e.getMessage()));
        }
        if (tracker == null) {
            return new Opened(repositories, null, null);
        }
        return new Opened(
                repositories,
                tracked(
                        remote,
                        name,
                        commit,
                        repositories,
                        // The file names its own repository, so its centrals hold it.
                        repository(
                                name,
                                name,
                                java.util.Objects.requireNonNull(project.centrals().get(name)),
                                folder(folders, name)),
                        tracker),
                beside == null
                        ? null
                        : beside(
                                remote,
                                own,
                                branch,
                                commit,
                                repositories.stream().map(Repository::name).toList(),
                                beside));
    }

    /**
     * Reads a file that counts from the own repository's default branch alone, fetched for it when
     * the project is opened on another branch. The project stands without it, so what keeps it from
     * being read is told in the answer and refuses nothing.
     */
    private static DefaultFile beside(
            final Remote remote,
            final CloneUrl own,
            final @Nullable String branch,
            final String commit,
            final List<String> repositories,
            final String path) {
        final String name = checkedName(own);
        final boolean checked = branch == null || remote.checksDefault();
        try {
            final String at = branch == null ? commit : remote.fetchDefault(name, own);
            return new DefaultFile(
                    repositories, remote.read(name, at, path).orElse(null), null, checked);
        } catch (final GitFailure | IllegalArgumentException e) {
            return new DefaultFile(repositories, null, ScrubbedText.of(e.getMessage()), checked);
        } catch (final StoreException.VaultLocked e) {
            if (remote.checksDefault()) {
                throw e;
            }
            // Read as last opened: the default branch was never fetched here.
            return new DefaultFile(repositories, null, ScrubbedText.of(e.getMessage()), checked);
        }
    }

    private static TrackedProject tracked(
            final Remote remote,
            final String name,
            final String commit,
            final List<Repository> repositories,
            final Repository central,
            final PlannerFile.Tracker tracker) {
        URI home = null;
        String owner = "";
        if (!PlannerFile.Tracker.LOCAL.equals(tracker.kind())) {
            // A local tracker asks no forge, so its repositories may stand anywhere.
            home = home(name, repositories.get(0).url());
            // The file's own central names where the stories live for every other reader of it.
            if (!home.equals(home(name, central.url()))) {
                throw new StoreException.Unreadable(
                        name,
                        FILE
                                + ": the own repository's central stands elsewhere than the own"
                                + " repository, which a tracker needs");
            }
            for (final Repository repository : repositories) {
                if (!home.equals(home(name, repository.url()))) {
                    throw new StoreException.Unreadable(
                            name,
                            FILE
                                    + ": repository "
                                    + repository.name()
                                    + " stands elsewhere than the own repository, which a tracker"
                                    + " needs");
                }
            }
            owner = home.getPath().substring(1);
        }
        final Workflow workflow;
        final Map<String, Double> seed;
        try {
            workflow =
                    Workflow.read(
                            remote.read(name, commit, "stories/workflow.yml")
                                    .orElse(TRACKED_WORKFLOW));
            seed = remote.read(name, commit, SeedFile.FILE).map(SeedFile::read).orElse(Map.of());
        } catch (final GitFailure | IllegalArgumentException e) {
            throw refusal(name, e);
        }
        return new TrackedProject(
                home == null ? null : forge(home),
                owner,
                tracker.kind(),
                repositories.stream()
                        .map(
                                repository ->
                                        new org.fuin.porelo.planner.store.ProjectRepository(
                                                repository.name(), repository.folder()))
                        .toList(),
                workflow.board().withSeed(seed),
                commit,
                new TrackedProject.StoryStates() {
                    @Override
                    public @org.jspecify.annotations.Nullable String storyState(
                            final List<String> issueStates) {
                        return workflow.storyState(null, issueStates);
                    }

                    @Override
                    public java.util.Optional<org.fuin.porelo.planner.store.Warning> behind(
                            final String storyState,
                            final List<String> ids,
                            final List<String> issueStates) {
                        return workflow.storyRule()
                                .flatMap(rule -> rule.behind(storyState, ids, issueStates));
                    }

                    @Override
                    public java.util.Optional<String> fault() {
                        return workflow.storyRule().isEmpty()
                                ? java.util.Optional.of(StoryState.NO_RULE)
                                : java.util.Optional.empty();
                    }
                },
                tracker.adapter(),
                tracker.board());
    }

    /**
     * The workflow of a tracked project whose own repository keeps no {@code stories/workflow.yml}:
     * its stories and issues live in the tracker, and the tracker's Status options are checked
     * against these states at every read, so a state the tracker lacks is named as a fault.
     */
    static final String TRACKED_WORKFLOW =
            """
            states:
              - {name: New, closed: false}
              - {name: In Pre-Analysis, closed: false, working: true, pre-analysis: true}
              - {name: Accepted, closed: false, box: Accept}
              - {name: In analysis, closed: false, working: true}
              - {name: Analyzed, closed: false}
              - {name: Under estimation, closed: false, working: true}
              - {name: Estimated, closed: false}
              - {name: Backlog check, closed: false, working: true}
              - {name: Backlog, closed: false, box: Straight to Backlog}
              - {name: Implementing, closed: false, measured: true, working: true}
              - {name: Reading, closed: false, measured: true, working: true}
              - {name: Reworking, closed: false, measured: true, working: true}
              - {name: Review, closed: false, measured: true, review: true}
              - {name: Finished, closed: true, measured: true, box: Prepare finished}
              - {name: Rejected, closed: true, box: Prepare rejection}
            phases:
              - {name: Ideas, states: [New, In Pre-Analysis, Accepted]}
              - {name: Analysis, states: [In analysis, Analyzed]}
              - {name: Estimation, states: [Under estimation, Estimated]}
              - {name: Backlog, states: [Backlog check, Backlog]}
              - {name: Build, states: [Implementing, Reading, Reworking, Review]}
              - {name: Done, states: [Finished, Rejected]}
            """;

    /**
     * The ssh form {@code <user>@<host>:<owner>/<repository>}, whose host is asked over https like
     * an https address's.
     */
    private static final java.util.regex.Pattern SCP_HOME =
            java.util.regex.Pattern.compile(
                    "[A-Za-z0-9._-]+@([A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?):"
                            + "([A-Za-z0-9][A-Za-z0-9._-]*)/[A-Za-z0-9._-]+");

    /**
     * The https origin and owner a repository stands under, {@code
     * https://<host>[:<port>]/<owner>}: a tracker is asked with the token of the own repository's
     * origin, so every repository must stand there. A port is kept when the address names one other
     * than https's own, as an Enterprise Server may answer on one; an address naming 443 itself is
     * refused, so one origin has one form. The one rule for an address a tracked project may name,
     * also for whatever makes a project tracked.
     *
     * @param own the own repository's name, for a refusal
     * @param url a repository's clone URL
     * @return its origin and owner, in lower case
     * @throws StoreException.Unreadable when a tracked project may not name it
     */
    public static URI home(final String own, final CloneUrl url) {
        final java.util.regex.Matcher scp = SCP_HOME.matcher(url.value());
        if (scp.matches()) {
            return URI.create(
                    "https://"
                            + scp.group(1).toLowerCase(java.util.Locale.ROOT)
                            + "/"
                            + scp.group(3).toLowerCase(java.util.Locale.ROOT));
        }
        final URI uri;
        try {
            uri = new URI(url.value());
        } catch (final java.net.URISyntaxException e) {
            throw new StoreException.Unreadable(
                    own,
                    FILE
                            + ": a project a tracker keeps names its repositories by https or"
                            + " ssh address <user>@<host>:<owner>/<repository>");
        }
        final String path = uri.getPath() == null ? "" : uri.getPath();
        final String[] parts = path.split("/", -1);
        if (!"https".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || !(uri.getPort() == -1
                        || uri.getPort() >= 1 && uri.getPort() <= 65535 && uri.getPort() != 443)
                || uri.getQuery() != null
                || uri.getFragment() != null
                || parts.length != 3
                || parts[1].isEmpty()) {
            throw new StoreException.Unreadable(
                    own,
                    FILE
                            + ": a project a tracker keeps names its repositories by https or"
                            + " ssh address <user>@<host>:<owner>/<repository>");
        }
        return URI.create(
                "https://"
                        + uri.getHost().toLowerCase(java.util.Locale.ROOT)
                        + (uri.getPort() == -1 ? "" : ":" + uri.getPort())
                        + "/"
                        + parts[1].toLowerCase(java.util.Locale.ROOT));
    }

    /** The forge's origin of a repository's home, its port kept. */
    private static URI forge(final URI home) {
        return URI.create(
                "https://" + home.getHost() + (home.getPort() == -1 ? "" : ":" + home.getPort()));
    }

    /**
     * Gives a tracked project again at each read of its board: the own repository's head is asked
     * for, and its files are read anew only when it moved. The file read beside them follows its
     * default branch in the same call, and alone when only that branch moved.
     */
    static final class Again implements TrackedStores.Source {

        private final Remote remote;

        private final ProjectLock lock;

        private final CloneUrl own;

        private final @Nullable String branch;

        private final int most;

        private final @Nullable String beside;

        private TrackedProject kept;

        private volatile @Nullable DefaultFile keptBeside;

        /**
         * The default branch's commit the kept file beside was read under, for a project opened on
         * another branch; null before it is known, so the first look reads the file anew.
         */
        private @Nullable String keptDefault;

        /**
         * Makes the source.
         *
         * @param remote reaches the repositories
         * @param lock holds the project's clones while its files are fetched
         * @param own the own repository's clone URL, as the window names it
         * @param branch the own repository's branch, or null for the remote's default
         * @param most the most repositories a project may have, its own included
         * @param path the path of the file read beside the project's own, or null for none
         * @param first the project as it was read at opening
         * @param besideFirst that file as it was read at opening, or null for none
         */
        Again(
                final Remote remote,
                final ProjectLock lock,
                final CloneUrl own,
                final @Nullable String branch,
                final int most,
                final @Nullable String path,
                final TrackedProject first,
                final @Nullable DefaultFile besideFirst) {
            this.remote = remote;
            this.lock = lock;
            this.own = own;
            this.branch = branch;
            this.most = most;
            this.beside = path;
            this.kept = first;
            this.keptBeside = besideFirst;
        }

        /**
         * The text of the project's {@code project.yml} as the remote holds it now.
         *
         * @return the text
         * @throws StoreException when it cannot be read
         */
        synchronized String projectFile() {
            final String name = checkedName(own);
            try (ProjectLock.Held held = lock.acquireTimed()) {
                return remote.read(name, remote.fetchToOpen(name, own, branch), FILE)
                        .orElseThrow(
                                () -> new StoreException.Unreadable(name, FILE + " is missing"));
            } catch (final GitFailure | IllegalArgumentException e) {
                throw refusal(name, e);
            } catch (final UncheckedIOException | IllegalStateException e) {
                throw new StoreException.Unreadable(name, ScrubbedText.of(e.getMessage()));
            }
        }

        /** The file read beside the project's own as it was last read, or null when none is. */
        @Nullable DefaultFile beside() {
            return keptBeside;
        }

        @Override
        public synchronized TrackedProject current() {
            final String name = checkedName(own);
            try (ProjectLock.Held held = lock.acquireTimed()) {
                final String head;
                final @Nullable String defaults;
                try {
                    if (branch == null || beside == null) {
                        head = remote.head(name, own, branch);
                        defaults = null;
                    } else {
                        // The file beside counts from the default branch, which may move alone;
                        // both are asked in one call, so the login is asked for once.
                        final Remote.Heads both = remote.heads(name, own, branch);
                        head = both.branch();
                        defaults = both.defaults();
                    }
                } catch (final GitFailure | IllegalArgumentException e) {
                    throw refusal(name, e);
                }
                if (!head.equals(kept.filesCommit())) {
                    final Opened opened = read(remote, own, branch, most, beside);
                    final TrackedProject read = opened.tracked();
                    if (read == null) {
                        throw new StoreException.Unreadable(
                                name,
                                PlannerFile.FILE
                                        + " names no tracker any more; open the project again");
                    }
                    kept = read;
                    keptBeside = opened.beside();
                    keptDefault = defaults;
                } else if (beside != null && besideMoved(defaults)) {
                    keptBeside =
                            ProjectFile.beside(
                                    remote,
                                    own,
                                    branch,
                                    head,
                                    org.fuin.porelo.planner.store.ProjectRepository.names(
                                            kept.repositories()),
                                    beside);
                    keptDefault = defaults;
                }
                return kept;
            } catch (final UncheckedIOException | IllegalStateException e) {
                // The cache directory or its lock refused: told as the store's fault, free of
                // paths.
                throw new StoreException.Unreadable(name, ScrubbedText.of(e.getMessage()));
            }
        }

        /**
         * Whether the file beside is read anew at an unmoved head: its default branch is another
         * than the one it was read under, or it could not be read and may be now.
         */
        private boolean besideMoved(final @Nullable String defaults) {
            final DefaultFile file = keptBeside;
            return file == null
                    || file.failure() != null
                    || branch != null && (defaults == null || !defaults.equals(keptDefault));
        }
    }

    private static Repository repository(
            final String own, final String name, final String central, final String folder) {
        try {
            return new Repository(name, new CloneUrl(central), null, folder);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(
                    own, FILE + ": repository " + name + ": " + ScrubbedText.of(e.getMessage()));
        }
    }

    /** A repository's folder; the same file named every repository, so each has one. */
    private static String folder(final Map<String, String> folders, final String name) {
        return java.util.Objects.requireNonNull(folders.get(name), "folder");
    }

    /**
     * Answers the own repository's name, its URL's last part, checked before anything is fetched.
     *
     * @param own the own repository's clone URL
     * @return its name
     * @throws IllegalArgumentException if the last part is no repository name
     */
    static String checkedName(final CloneUrl own) {
        final String name = name(own);
        try {
            return Ids.name(name);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "The clone URL's last part is no repository name (" + e.getMessage() + ")", e);
        }
    }

    /**
     * A repository's name as {@code project.yml}'s readers give it: its URL's last part in lower
     * case, as a forge compares names, while the URL handed to Git stays as written.
     */
    private static String name(final CloneUrl url) {
        final String value = url.value();
        final String last =
                value.substring(Math.max(value.lastIndexOf('/'), value.lastIndexOf(':')) + 1);
        final String name =
                last.endsWith(".git") ? last.substring(0, last.length() - ".git".length()) : last;
        return name.toLowerCase(java.util.Locale.ROOT);
    }

    /** Keeps Git failures actionable without exposing local paths or credentials. */
    static RuntimeException refusal(final String repository, final @Nullable Throwable cause) {
        if (cause instanceof StoreException store) {
            return store;
        }
        if (cause instanceof GitFailure git) {
            return switch (git.kind()) {
                case LOGIN -> new StoreException.CredentialRefused(repository);
                case UNREACHABLE ->
                        new StoreException.Unreachable(
                                repository, String.valueOf(git.getMessage()));
                case FAILED, REJECTED ->
                        new StoreException.Unreadable(repository, String.valueOf(git.getMessage()));
            };
        }
        if (cause instanceof IllegalArgumentException || cause instanceof UncheckedIOException) {
            return new StoreException.Unreadable(repository, ScrubbedText.of(cause.getMessage()));
        }
        return new IllegalStateException("reading " + repository + " failed", cause);
    }
}
