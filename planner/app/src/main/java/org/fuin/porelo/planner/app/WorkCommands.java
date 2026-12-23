package org.fuin.porelo.planner.app;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.wire.LimitFactors;

/**
 * The executable's work tools: the release notes, and the names of removed commands, which exit
 * before Spring so an old script cannot start a server. It starts no server and reads no planner
 * configuration.
 *
 * <p>Exit 0 is an answer of yes and {@value ToolAnswers#UNANSWERED} no answer: something could not
 * be read or written, or the arguments are no command.
 */
final class WorkCommands {

    /** These names must still exit before Spring, so an old script cannot start a server. */
    private static final Set<String> REMOVED =
            Set.of("issues", "stories", "stage", "check-pushes", "check-commits");

    private WorkCommands() {}

    /**
     * Whether the arguments name a work tool rather than the server.
     *
     * @param args the command line
     * @return whether the first argument names the release notes or a removed command
     */
    static boolean named(final String... args) {
        return args.length > 0 && (args[0].equals("release-notes") || REMOVED.contains(args[0]));
    }

    /**
     * Runs a work tool against the real stores: the release notes read in a cache folder of their
     * own, never a serving planner's clones, under the factors of the limits line.
     *
     * @param args the command line after the limits line, its first argument one of the work
     *     commands' names
     * @param out where an answer goes
     * @param err where each fault and every failure goes
     * @param limits the factors of the limits line, which the reads' waits and tries follow
     * @param environment the process's environment, which holds the Git login and the cache home
     * @return the exit code: 0 or {@value ToolAnswers#UNANSWERED}
     */
    static int run(
            final List<String> args,
            final PrintStream out,
            final PrintStream err,
            final LimitFactors limits,
            final Map<String, String> environment) {
        return run(
                args,
                err,
                rest ->
                        ReleaseNotes.runReal(
                                rest, out, err, environment, own -> opener(own, limits)));
    }

    /**
     * Runs a work tool with the store opener the release notes read from, for tests.
     *
     * @param args the command line after the limits line
     * @param out where an answer goes
     * @param err where each fault and every failure goes
     * @param opener opens a project's store
     * @return the exit code
     */
    static int run(
            final List<String> args,
            final PrintStream out,
            final PrintStream err,
            final ReleaseNotes.StoreOpener opener) {
        return run(args, err, rest -> ReleaseNotes.run(rest, out, err, opener));
    }

    private static int run(
            final List<String> args,
            final PrintStream err,
            final ToIntFunction<List<String>> releaseNotes) {
        try {
            if (args.getFirst().equals("release-notes")) {
                return releaseNotes.applyAsInt(args.subList(1, args.size()));
            }
            err.println("unknown command: " + args.getFirst());
            return ToolAnswers.UNANSWERED;
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError ex) {
            err.println(
                    "internal error - this is not an answer to the question asked: " + said(ex));
            return ToolAnswers.UNANSWERED;
        }
    }

    private static String said(final Throwable failure) {
        final String message = failure.getMessage();
        return ToolAnswers.shown(message == null ? failure.getClass().getSimpleName() : message);
    }

    /** The real opener: the planner's own Git opening, with the login Porelo lends. */
    static ReleaseNotes.StoreOpener opener(
            final Map<String, String> environment, final LimitFactors limits) {
        return (project, repository, branch) ->
                StoreConfiguration.gitProjects(environment, limits)
                        .open(project, new CloneUrl(repository), branch);
    }
}
