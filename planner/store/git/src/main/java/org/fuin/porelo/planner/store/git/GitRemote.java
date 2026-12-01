package org.fuin.porelo.planner.store.git;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The {@link Remote} over the {@code git} command line: one bare clone per repository in the
 * project's cache directory, fetched without its URL ever written into the clone, and every file
 * read from a commit's tree. Only project configuration is read; no board files are interpreted.
 */
public final class GitRemote implements Remote {

    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}([0-9a-f]{24})?");

    /** A blob's size as {@code git ls-tree -l} lists it, bounded so it always parses. */
    private static final Pattern SIZE = Pattern.compile("[0-9]{1,18}");

    /** The local ref a fetch writes; the remote's own names never reach the clone. */
    private static final String FETCHED = "refs/planner/fetched";

    /** Where opening a project fetches its own repository, leaving the last check's commit be. */
    private static final String OPENED = "refs/planner/opened";

    /** Where the remote's default branch is fetched, apart from the branch the store reads. */
    private static final String DEFAULT = "refs/planner/default";

    private final Path project;

    private final Map<String, String> environment;

    private final Duration connectTimeout;

    private final GitRunner runner;

    private final int fileBytes;

    private final LentLogin login;

    /**
     * Makes a remote.
     *
     * @param project the project's cache directory, already checked to be the person's alone
     * @param environment the planner's own environment
     * @param connectTimeout how long ssh waits for a host
     * @param runner runs each call
     * @param fileBytes the largest file read
     */
    public GitRemote(
            final Path project,
            final Map<String, String> environment,
            final Duration connectTimeout,
            final GitRunner runner,
            final int fileBytes) {
        this(project, environment, connectTimeout, runner, fileBytes, LentLogin.of(environment));
    }

    /**
     * Makes a remote with the login Porelo lends, already checked.
     *
     * @param project the project's cache directory, already checked to be the person's alone
     * @param environment the planner's own environment
     * @param connectTimeout how long ssh waits for a host
     * @param runner runs each call
     * @param fileBytes the largest file read
     * @param login the login lent to the calls that reach an https central
     */
    GitRemote(
            final Path project,
            final Map<String, String> environment,
            final Duration connectTimeout,
            final GitRunner runner,
            final int fileBytes,
            final LentLogin login) {
        this.project = project;
        this.environment = Map.copyOf(environment);
        this.connectTimeout = connectTimeout;
        this.runner = runner;
        this.fileBytes = fileBytes;
        this.login = login;
    }

    @Override
    public String head(final String repository, final CloneUrl url, final @Nullable String branch) {
        Ids.name(repository);
        final String ref = branch == null ? "HEAD" : "refs/heads/" + branch(branch);
        final String out = text(reach(null, url, List.of("ls-remote", "--", url.value(), ref)));
        for (final String line : out.split("\n")) {
            final String[] parts = line.split("\t", 2);
            if (parts.length == 2 && parts[1].equals(ref)) {
                return commit(parts[0]);
            }
        }
        throw new GitFailure(
                GitFailure.Kind.FAILED, "the remote of " + repository + " has no " + ref);
    }

    @Override
    public Heads heads(final String repository, final CloneUrl url, final String branch) {
        Ids.name(repository);
        final String ref = "refs/heads/" + branch(branch);
        final String out =
                text(reach(null, url, List.of("ls-remote", "--", url.value(), "HEAD", ref)));
        @Nullable String named = null;
        @Nullable String defaults = null;
        for (final String line : out.split("\n")) {
            final String[] parts = line.split("\t", 2);
            if (parts.length == 2 && parts[1].equals(ref)) {
                named = commit(parts[0]);
            } else if (parts.length == 2 && parts[1].equals("HEAD")) {
                defaults = commit(parts[0]);
            }
        }
        if (named == null || defaults == null) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED,
                    "the remote of " + repository + " has no " + (named == null ? ref : "HEAD"));
        }
        return new Heads(named, defaults);
    }

    @Override
    public String fetch(
            final String repository, final CloneUrl url, final @Nullable String branch) {
        return fetch(repository, url, branch, FETCHED);
    }

    @Override
    public String fetchToOpen(
            final String repository, final CloneUrl url, final @Nullable String branch) {
        return fetch(repository, url, branch, OPENED);
    }

    private String fetch(
            final String repository,
            final CloneUrl url,
            final @Nullable String branch,
            final String local) {
        final Path clone = clone(repository);
        if (!Files.isDirectory(clone)) {
            run(null, List.of("init", "--bare", "--quiet", "--", clone.toString()));
        }
        final String ref = branch == null ? "HEAD" : "refs/heads/" + branch(branch);
        reach(
                clone,
                url,
                List.of(
                        "fetch",
                        "--quiet",
                        "--no-tags",
                        "--no-write-fetch-head",
                        "--depth=1",
                        "--",
                        url.value(),
                        "+" + ref + ":" + local));
        return commit(
                text(run(
                                clone,
                                List.of(
                                        "rev-parse",
                                        "--verify",
                                        "--end-of-options",
                                        local + "^{commit}")))
                        .strip());
    }

    /**
     * This remote as its clones last opened stand, reaching no remote: while the vault is locked, a
     * project is read as it was last opened, and every fetch is refused as the vault's.
     *
     * @param locked the vault's refusal every reach of a remote ends in
     * @return the remote
     */
    Remote asLastOpened(final StoreException.VaultLocked locked) {
        final GitRemote clones = this;
        return new Remote() {
            @Override
            public String head(
                    final String repository, final CloneUrl url, final @Nullable String branch) {
                throw locked;
            }

            @Override
            public String fetch(
                    final String repository, final CloneUrl url, final @Nullable String branch) {
                throw locked;
            }

            @Override
            public String fetchToOpen(
                    final String repository, final CloneUrl url, final @Nullable String branch) {
                return clones.lastAt(repository, OPENED).orElseThrow(() -> locked);
            }

            @Override
            public String fetchDefault(final String repository, final CloneUrl url) {
                return clones.lastAt(repository, DEFAULT).orElseThrow(() -> locked);
            }

            @Override
            public boolean checksDefault() {
                return false;
            }

            @Override
            public Optional<String> read(
                    final String repository, final String commit, final String path) {
                return clones.read(repository, commit, path);
            }
        };
    }

    /** The commit a repository's clone last fetched into one of its own refs, when it has one. */
    private Optional<String> lastAt(final String repository, final String local) {
        final Path clone = clone(repository);
        if (!Files.isDirectory(clone)) {
            return Optional.empty();
        }
        try {
            return Optional.of(
                    commit(
                            text(run(
                                            clone,
                                            List.of(
                                                    "rev-parse",
                                                    "--verify",
                                                    "--quiet",
                                                    "--end-of-options",
                                                    local + "^{commit}")))
                                    .strip()));
        } catch (final GitFailure e) {
            return Optional.empty();
        }
    }

    @Override
    public String fetchDefault(final String repository, final CloneUrl url) {
        // By the name HEAD points at, so a remote naming no default branch fails loudly.
        return fetch(repository, url, defaultBranch(repository, url), DEFAULT);
    }

    @Override
    public Optional<String> read(final String repository, final String commit, final String path) {
        final String checked = RepoPath.checked(path);
        final Path clone = clone(repository);
        final byte[] listed =
                run(
                        clone,
                        List.of(
                                "ls-tree",
                                "-l",
                                "-z",
                                "--end-of-options",
                                commit(commit),
                                "--",
                                checked));
        if (listed.length == 0) {
            return Optional.empty();
        }
        // "<mode> <type> <object> <size>\t<path>\0", one record for the one path asked.
        final String entry = text(listed);
        final int tab = entry.indexOf('\t');
        final String[] fields = tab < 0 ? new String[0] : entry.substring(0, tab).split(" +");
        if (fields.length != 4 || !entry.substring(tab + 1).equals(checked + "\0")) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED, repository + ": git ls-tree answered otherwise");
        }
        if (!fields[1].equals("blob")
                || !(fields[0].equals("100644") || fields[0].equals("100755"))) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED,
                    repository + ": " + checked + " is not a plain file (mode " + fields[0] + ")");
        }
        if (!SIZE.matcher(fields[3]).matches()) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED, repository + ": git ls-tree answered otherwise");
        }
        if (Long.parseLong(fields[3]) > fileBytes) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED,
                    repository + ": " + checked + " is larger than " + fileBytes + " bytes");
        }
        return Optional.of(text(blob(repository, fields[2])));
    }

    /** The branch a remote's HEAD names, which the fetch of the default branch needs by name. */
    private String defaultBranch(final String repository, final CloneUrl url) {
        final String out =
                text(reach(null, url, List.of("ls-remote", "--symref", "--", url.value(), "HEAD")));
        for (final String line : out.split("\n")) {
            if (line.startsWith("ref: refs/heads/") && line.endsWith("\tHEAD")) {
                return branch(line.substring(16, line.length() - 5));
            }
        }
        throw new GitFailure(
                GitFailure.Kind.FAILED, "the remote of " + repository + " names no default branch");
    }

    private byte[] blob(final String repository, final String object) {
        return run(clone(repository), List.of("cat-file", "blob", commit(object)));
    }

    private Path clone(final String repository) {
        return project.resolve(Ids.name(repository) + ".git");
    }

    private byte[] run(final @Nullable Path clone, final List<String> arguments) {
        final List<String> line = new ArrayList<>();
        if (clone != null) {
            line.add("--git-dir=" + clone);
        }
        line.addAll(arguments);
        return runner.run(
                GitCall.of(environment, connectTimeout, line), clone == null ? project : clone);
    }

    /** Runs a call that reaches a central, with the login lent for it. */
    private byte[] reach(
            final @Nullable Path clone, final CloneUrl url, final List<String> arguments) {
        final List<String> line = new ArrayList<>();
        if (clone != null) {
            line.add("--git-dir=" + clone);
        }
        line.addAll(arguments);
        return runner.run(
                GitCall.reaching(environment, connectTimeout, login, url, line),
                clone == null ? project : clone);
    }

    private static String commit(final String id) {
        if (!COMMIT.matcher(id).matches()) {
            throw new GitFailure(
                    GitFailure.Kind.FAILED, "not a commit id: " + id.length() + " characters");
        }
        return id;
    }

    /**
     * Answers whether a text is a branch name the planner takes.
     *
     * @param branch the text
     * @return whether it is one
     */
    static boolean isBranch(final String branch) {
        return Branch.ok(branch);
    }

    private static String branch(final String branch) {
        if (!Branch.ok(branch)) {
            throw new IllegalArgumentException("Not a branch name the planner takes");
        }
        return branch;
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** A branch name: what {@code git check-ref-format --branch} takes, kept to a plain subset. */
    private static final class Branch {
        private static final Pattern BRANCH =
                Pattern.compile(
                        "[A-Za-z0-9_][A-Za-z0-9._-]{0,99}(/[A-Za-z0-9_][A-Za-z0-9._-]{0,99}){0,4}");

        static boolean ok(final String branch) {
            return BRANCH.matcher(branch).matches()
                    && !branch.contains("..")
                    && !branch.endsWith(".lock")
                    && !branch.endsWith(".");
        }
    }
}
