package org.fuin.porelo.planner.app;

import java.io.PrintStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.FinishedStory;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.GitFailure;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The command {@code release-notes}: prints the stories finished after a day as Markdown, read from
 * the project's store the way the planner's own API reads them. The token comes from the
 * environment through the same login the planner uses, never from the command line.
 */
final class ReleaseNotes {

    /** The command's usage line. */
    static final String USAGE =
            "release-notes --after <yyyy-mm-dd> --project <name> --repository <clone-url>"
                    + " [--branch <branch>]";

    /** The variable that holds a GitHub token, which is used instead of Porelo's lent login. */
    static final String TOKEN = "GH_TOKEN";

    private static final java.util.Set<String> OPTIONS =
            java.util.Set.of("--after", "--project", "--repository", "--branch");

    private ReleaseNotes() {}

    /**
     * Runs the command against the real stores, in a cache directory of its own that is removed
     * after, so a planner serving the same project keeps its clones.
     *
     * @param rest the arguments after the command's name
     * @param out where the Markdown goes
     * @param err where the reason of a failure goes
     * @param environment the process's environment
     * @param limits the factors the reads' waits and tries and Porelo's login follow
     * @return the exit code
     */
    static int runReal(
            final List<String> rest,
            final PrintStream out,
            final PrintStream err,
            final Map<String, String> environment,
            final LimitFactors limits) {
        final java.nio.file.Path cache;
        try {
            cache = ownCache(environment);
        } catch (final java.io.IOException | RuntimeException failure) {
            err.println("no cache directory of its own could be made");
            return WorkCommands.UNANSWERED;
        }
        // Ctrl-C ends the JVM without the finally below.
        final Thread cleanup = new Thread(() -> remove(cache, err));
        Runtime.getRuntime().addShutdownHook(cleanup);
        try {
            return run(rest, out, err, opener(withCache(environment, cache), limits));
        } finally {
            remove(cache, err);
            try {
                Runtime.getRuntime().removeShutdownHook(cleanup);
            } catch (final IllegalStateException shuttingDown) {
                // The hook is already running; it finds the folder gone.
            }
        }
    }

    /** An owner-only folder on disk beside the planner's cache, never the planner's own. */
    static java.nio.file.Path ownCache(final Map<String, String> environment)
            throws java.io.IOException {
        final String xdg = environment.get("XDG_CACHE_HOME");
        final String home = environment.get("HOME");
        final java.nio.file.Path base =
                xdg != null && !xdg.isBlank()
                        ? java.nio.file.Path.of(xdg)
                        : java.nio.file.Path.of(home == null ? "." : home, ".cache");
        java.nio.file.Files.createDirectories(base);
        // createTempDirectory makes it readable by its owner alone.
        return java.nio.file.Files.createTempDirectory(base, "porelo-release-notes-");
    }

    /** The environment with every cache base pointing at the folder of the command's own. */
    static Map<String, String> withCache(
            final Map<String, String> environment, final java.nio.file.Path cache) {
        final Map<String, String> own = new java.util.HashMap<>(environment);
        own.put("XDG_CACHE_HOME", cache.toString());
        return own;
    }

    /**
     * Removes the command's own cache folder, read-only files and folders made writable first; a
     * failure goes on with the rest and is said once.
     */
    static void remove(final java.nio.file.Path directory, final PrintStream err) {
        if (!java.nio.file.Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        boolean failed = false;
        final List<java.nio.file.Path> entries;
        try (java.util.stream.Stream<java.nio.file.Path> all =
                java.nio.file.Files.walk(directory)) {
            entries = all.sorted(java.util.Comparator.reverseOrder()).toList();
        } catch (final java.io.IOException | RuntimeException walking) {
            err.println("the command's cache folder " + directory + " could not be removed");
            return;
        }
        for (final java.nio.file.Path entry : entries) {
            // Parents first would be needed for a read-only folder, so every entry is made writable
            // before any is deleted.
            entry.toFile().setWritable(true);
        }
        for (final java.nio.file.Path entry : entries) {
            try {
                java.nio.file.Files.deleteIfExists(entry);
            } catch (final java.io.IOException | RuntimeException refused) {
                failed = true;
            }
        }
        if (failed) {
            err.println("the command's cache folder " + directory + " could not be removed");
        }
    }

    /**
     * Runs the command.
     *
     * @param rest the arguments after the command's name
     * @param out where the Markdown goes
     * @param err where the reason of a failure goes
     * @param opener opens the project's store; the real one reads from Git with the person's login
     * @return 0 when the notes are printed, {@value WorkCommands#UNANSWERED} otherwise
     */
    static int run(
            final List<String> rest,
            final PrintStream out,
            final PrintStream err,
            final Projects.Opener opener) {
        final Map<String, String> given = new java.util.HashMap<>();
        for (int i = 0; i < rest.size(); i += 2) {
            final String name = rest.get(i);
            if (i + 1 >= rest.size() || !OPTIONS.contains(name)) {
                return usage(err);
            }
            if (given.put(name, rest.get(i + 1)) != null) {
                err.println(name + " is given twice");
                return WorkCommands.UNANSWERED;
            }
        }
        final String after = given.get("--after");
        final String project = given.get("--project");
        final String repository = given.get("--repository");
        final String branch = given.get("--branch");
        if (after == null || project == null || repository == null) {
            return usage(err);
        }
        final LocalDate day;
        try {
            if (!after.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw new DateTimeParseException("not a day", after, 0);
            }
            day = LocalDate.parse(after);
        } catch (final DateTimeParseException invalid) {
            err.println("--after must be one day as yyyy-mm-dd");
            return WorkCommands.UNANSWERED;
        }
        final List<FinishedStory> stories;
        try {
            final PlanningStore store = opener.open(project, repository, branch);
            stories = store.finishedStories(day);
        } catch (final UnsupportedOperationException unsupported) {
            err.println(
                    "this project's store cannot list every completed story with its close time: "
                            + WorkCommands.shown(String.valueOf(unsupported.getMessage())));
            return WorkCommands.UNANSWERED;
        } catch (final StoreException | GitFailure refused) {
            // The store's own words, which never hold a token.
            err.println(
                    "the release notes could not be read: "
                            + WorkCommands.shown(String.valueOf(refused.getMessage())));
            return WorkCommands.UNANSWERED;
        } catch (final IllegalArgumentException invalid) {
            err.println("the repository is not a clone URL the planner takes");
            return WorkCommands.UNANSWERED;
        } catch (final RuntimeException failure) {
            // Its message may quote what was read, so only the kind of failure is said.
            err.println(
                    "the release notes could not be read: unexpected failure "
                            + failure.getClass().getSimpleName());
            return WorkCommands.UNANSWERED;
        }
        for (final FinishedStory story : stories) {
            out.println(line(story));
        }
        return 0;
    }

    /** The real opener: the planner's own Git opening, with the environment's login. */
    static Projects.Opener opener(
            final Map<String, String> environment, final LimitFactors limits) {
        // A present GH_TOKEN, even an empty one, is the only login: Porelo is never asked instead.
        final boolean chosen = environment.containsKey(TOKEN);
        return (project, repository, branch) -> {
            final org.fuin.porelo.planner.store.git.GitProjects projects;
            try {
                projects =
                        chosen
                                ? StoreConfiguration.gitProjectsWithToken(
                                        environment, TOKEN, limits)
                                : StoreConfiguration.gitProjects(
                                        environment, StoreConfiguration.READ_SILENCE, limits);
            } catch (final IllegalArgumentException refused) {
                // The message names the variable, never its value.
                throw new GitFailure(GitFailure.Kind.FAILED, String.valueOf(refused.getMessage()));
            }
            return projects.open(project, new CloneUrl(repository), branch);
        };
    }

    /** One list item: the title as plain text, then the id as a link when the store knows one. */
    static String line(final FinishedStory story) {
        final java.net.@Nullable URI link = story.link();
        final String title = escaped(story.title());
        return link == null
                ? "- " + title + " (" + story.id() + ")"
                : "- "
                        + title
                        + " (["
                        + story.id()
                        + "]("
                        + link.toString().replace("(", "%28").replace(")", "%29")
                        + "))";
    }

    /** A title as Markdown text: no mark, tag or list start in it acts on the line. */
    static String escaped(final String title) {
        final String flat = title.replaceAll("[\\p{Cntrl}\\p{Z}]+", " ").strip();
        return flat.replaceAll("([\\\\`*_\\[\\]()<>#!&|~])", "\\\\$1")
                .replaceFirst("^([0-9]+)([.)])", "$1\\\\$2");
    }

    private static int usage(final PrintStream err) {
        err.println("usage: " + USAGE);
        return WorkCommands.UNANSWERED;
    }
}
