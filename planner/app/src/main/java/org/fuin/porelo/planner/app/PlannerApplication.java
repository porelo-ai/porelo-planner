package org.fuin.porelo.planner.app;

import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.BiFunction;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.files.UnsafeFolder;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ImportRuntimeHints;

/** Starts the planner. */
@SpringBootApplication
@ImportRuntimeHints(AnswerArrays.class)
public class PlannerApplication {

    /** The JDK's property for who wakes virtual threads on sockets; 1 is ordinary threads. */
    private static final String POLLER_MODE = "jdk.pollerMode";

    /** The argument that serves the window's mock board instead of the person's stores. */
    public static final String MOCK = "--mock";

    /**
     * The exit code of a command line the planner refuses before it does anything, and of a start
     * without a limits line that Porelo could not give it either.
     */
    static final int REFUSED_LINE = 64;

    /**
     * The exit code of a start while another planner runs for the account: the unit's {@code
     * RestartPreventExitStatus} names it, so a service started beside a running planner is not
     * started again and again.
     */
    static final int ALREADY_RUNS = 75;

    /**
     * The exit code of a start refused for a folder that is not safe to use, which no restart
     * heals: the unit's {@code RestartPreventExitStatus} names it, and the window then says the
     * line that begins with {@link #NOT_STARTED}.
     */
    static final int UNSAFE_FOLDER = 78;

    /** What the one line of a start refused for a folder begins with; the window looks for it. */
    static final String NOT_STARTED = "porelo-planner: not started: ";

    /**
     * Whether this planner runs on the limits line porelod gave and it kept, so a changed line
     * restarts it; false for a command line's limits and in the mock mode.
     */
    static volatile boolean limitsFollowKept;

    /**
     * An option the planner no longer has: it runs as the system's service, not as the window's.
     */
    static final String REMOVED_END_WITH_INPUT = "--end-with-input";

    /**
     * The command line after its limits line, and the factors that line names.
     *
     * @param limits the factors every time limit follows, all four at 1.0 without the option
     * @param given whether the command line gave the option
     * @param rest the arguments after the option: a work command or the server's
     */
    record Launch(LimitFactors limits, boolean given, List<String> rest) {

        /** Copies the arguments. */
        Launch {
            rest = List.copyOf(rest);
        }

        /**
         * Whether the planner runs on the limits line porelod gave and it kept, so a changed line
         * restarts it: not for a command line's limits, and not in the mock mode.
         *
         * @return whether a changed kept line matters
         */
        boolean followsKept() {
            return !given && !rest.contains(MOCK);
        }

        /**
         * Reads {@code --limits <line>} from the first two arguments, where Porelo puts it.
         *
         * @param args the command line
         * @return the factors and the rest
         * @throws IllegalArgumentException saying {@code --limits: <what is wrong>}: a bad line,
         *     the option anywhere but first, given twice, or as {@code --limits=<line>}
         */
        static Launch of(final String... args) {
            final LimitFactors.Leading leading = LimitFactors.leading(args);
            final List<String> rest = Arrays.asList(args).subList(leading.next(), args.length);
            for (final String arg : rest) {
                if (arg.equals(LimitFactors.OPTION) || arg.startsWith(LimitFactors.OPTION + "=")) {
                    throw new IllegalArgumentException(
                            LimitFactors.OPTION + ": " + misplaced(leading, arg));
                }
            }
            return new Launch(leading.factors(), leading.next() > 0, rest);
        }

        /** What is wrong with the option found after the first two arguments. */
        private static String misplaced(final LimitFactors.Leading leading, final String arg) {
            if (leading.next() > 0) {
                return "is given twice";
            }
            return arg.equals(LimitFactors.OPTION)
                    ? "comes first, before the mode or command"
                    : "takes its line as the next argument, never after '='";
        }
    }

    /**
     * Reads the limits line and runs a work tool when the rest names one, before anything else.
     *
     * @param args the command line
     * @param out where a work tool's answer goes
     * @param err where a refusal of the line, and a work tool's faults, go
     * @return the exit code: {@value #REFUSED_LINE} for a refused line, or the work tool's; empty
     *     when the rest starts the planner
     */
    static OptionalInt work(final String[] args, final PrintStream out, final PrintStream err) {
        final Launch launch;
        try {
            launch = Launch.of(args);
        } catch (final IllegalArgumentException e) {
            err.println(e.getMessage());
            return OptionalInt.of(REFUSED_LINE);
        }
        final String[] rest = launch.rest().toArray(String[]::new);
        if (launch.rest().stream().anyMatch(each -> each.startsWith(REMOVED_END_WITH_INPUT))) {
            // Spring would take it as a property and start: a window still handing it is told.
            err.println(REMOVED_END_WITH_INPUT + ": unknown option");
            return OptionalInt.of(REFUSED_LINE);
        }
        if (WorkCommands.named(rest)) {
            return OptionalInt.of(
                    WorkCommands.run(launch.rest(), out, err, launch.limits(), System.getenv()));
        }
        if (rest.length == 1 && rest[0].equals(SerializationCheck.NAME)) {
            return OptionalInt.of(SerializationCheck.run(out, err));
        }
        return OptionalInt.empty();
    }

    /**
     * Runs a work tool and exits with its code when the first argument after the limits line is a
     * work command's name; otherwise starts the planner and serves it until it is stopped. A
     * refused limits line ends the planner with {@value #REFUSED_LINE} before anything starts.
     *
     * @param args optionally {@code --limits <line>} first, then {@code release-notes} and its
     *     arguments, {@code check-serialization}, or Spring Boot's command line arguments, such as
     *     {@code --planner.runtime-directory=...}, and {@code --mock} for the mock mode
     */
    public static void main(final String[] args) {
        // First, since the JDK reads it once, at a virtual thread's first wait on a socket. Its
        // default pollers are virtual threads, which in a native image can miss their one wake-up
        // while they start (oracle/graal#15051); porelod's streams then wait for good.
        // Remove it once the pinned GraalVM has that repaired.
        if (System.getProperty(POLLER_MODE) == null) {
            System.setProperty(POLLER_MODE, "1");
        }
        // Before Spring: a refused line or a repository's check starts no server and reads no
        // planner configuration.
        final OptionalInt worked = work(args, System.out, System.err);
        if (worked.isPresent()) {
            System.exit(worked.getAsInt());
        }
        final Launch launch = Launch.of(args);
        try {
            run(
                    (files, base) -> {
                        final LimitFactors limits = limits(launch, files, System.getenv(), base);
                        // Said before Spring's own lines, so a service's journal shows where its
                        // limits came from.
                        limitsFollowKept = launch.followsKept();
                        System.out.println(
                                "porelo-planner: limits "
                                        + limits.line()
                                        + " from "
                                        + limitsFrom(launch, limits));
                        return limits;
                    },
                    launch.rest().toArray(String[]::new));
        } catch (final RuntimeException failed) {
            final UnsafeFolder unsafe = unsafeFolder(failed);
            if (unsafe != null) {
                System.err.println(NOT_STARTED + unsafe.getMessage());
                System.exit(UNSAFE_FOLDER);
            }
            final SocketFolder.AlreadyRuns running = alreadyRuns(failed);
            if (running == null) {
                throw failed;
            }
            System.err.println("porelo-planner: " + running.getMessage());
            System.exit(ALREADY_RUNS);
        }
    }

    /**
     * The factors a server start runs with: the command line's when it gave the option; otherwise,
     * outside the mock mode, the line porelod last gave, which the planner kept; otherwise every
     * limit at its default. Read under the planner's lock, and never asked of porelod, which need
     * not be up.
     *
     * @param launch the command line
     * @param files the start's files
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     * @return the factors
     */
    static LimitFactors limits(
            final Launch launch,
            final PrivateFiles files,
            final Map<String, String> environment,
            final String base) {
        if (launch.given() || launch.rest().contains(MOCK)) {
            return launch.limits();
        }
        final LimitFactors kept = new KeptLimits(files, environment, base).read();
        return kept == null ? launch.limits() : kept;
    }

    /** Where the factors {@link #limits} gave came from, in words for the start's first line. */
    static String limitsFrom(final Launch launch, final LimitFactors limits) {
        if (launch.given()) {
            return "the command line";
        }
        // A kept line is parsed anew, so only the defaults themselves are the same object.
        return limits == launch.limits() ? "the defaults" : "the line porelod last gave";
    }

    /** The refusal of a second planner for the account, wherever Spring's start wrapped it. */
    static SocketFolder.@Nullable AlreadyRuns alreadyRuns(final Throwable failed) {
        return cause(failed, SocketFolder.AlreadyRuns.class);
    }

    /** The refusal of a folder on the way to the planner's files, wherever it was wrapped. */
    static @Nullable UnsafeFolder unsafeFolder(final Throwable failed) {
        return cause(failed, UnsafeFolder.class);
    }

    private static <T extends Throwable> @Nullable T cause(
            final Throwable failed, final Class<T> kind) {
        for (Throwable cause = failed; cause != null; cause = cause.getCause()) {
            if (kind.isInstance(cause)) {
                return kind.cast(cause);
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }

    /**
     * Starts the planner with every limit at its default, in the mock mode if the arguments name
     * {@code --mock}.
     *
     * @param args the command line arguments
     * @return the running planner
     */
    static ConfigurableApplicationContext run(final String... args) {
        return run(LimitFactors.DEFAULT, args);
    }

    /**
     * Starts the planner, in the mock mode if the arguments name {@code --mock}.
     *
     * @param limits the factors every time limit follows
     * @param args the command line arguments after the limits line
     * @return the running planner
     */
    static ConfigurableApplicationContext run(final LimitFactors limits, final String... args) {
        return run((files, base) -> limits, args);
    }

    private static ConfigurableApplicationContext run(
            final BiFunction<PrivateFiles, String, LimitFactors> limits, final String... args) {
        final SpringApplication application = new SpringApplication(PlannerApplication.class);
        final boolean mock = Arrays.asList(args).contains(MOCK);
        // The lock the start takes, so a start that fails before the context can close it lets
        // the lock go all the same.
        final java.util.concurrent.atomic.AtomicReference<StartLock> taken =
                new java.util.concurrent.atomic.AtomicReference<>();
        // Beans only the command line registers, so no profile or environment sets them.
        application.addInitializers(
                (ApplicationContextInitializer<ConfigurableApplicationContext>)
                        context -> {
                            // The account's one lock first, before Spring writes a line, so a
                            // second start ends with the one line main prints.
                            final StartLock lock = StartLock.take(context.getEnvironment(), mock);
                            taken.set(lock);
                            context.getBeanFactory().registerSingleton(StartLock.NAME, lock);
                            if (context.getBeanFactory()
                                    instanceof
                                    org.springframework.beans.factory.support
                                                    .DefaultSingletonBeanRegistry
                                            registry) {
                                // Closed with the context, a start failed after it included.
                                registry.registerDisposableBean(StartLock.NAME, lock);
                            }
                            context.getBeanFactory()
                                    .registerSingleton(
                                            "limitFactors",
                                            limits.apply(
                                                    lock.files(),
                                                    context.getEnvironment()
                                                            .getProperty(
                                                                    "planner.state.base", "")));
                            if (mock) {
                                context.getBeanFactory()
                                        .registerSingleton("mockMode", new MockMode());
                            }
                        });
        try {
            return application.run(
                    Arrays.stream(args).filter(arg -> !MOCK.equals(arg)).toArray(String[]::new));
        } catch (final RuntimeException failed) {
            final StartLock lock = taken.get();
            if (lock != null) {
                // Closed already when the refresh failed; a failure before it leaves it open.
                lock.destroy();
            }
            throw failed;
        }
    }
}
