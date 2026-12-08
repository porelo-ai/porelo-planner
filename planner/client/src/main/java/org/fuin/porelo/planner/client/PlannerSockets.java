package org.fuin.porelo.planner.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The two sockets the person's planner listens on, found in {@code porelo-planner} of the account's
 * runtime directory under the checks the window holds them to: every directory above them closed to
 * other accounts, the runtime directory and the folder the account's own and closed to all others,
 * each socket the account's own, closed to all others and no link.
 *
 * <p>A call over {@link #planner()} is the person's: the socket's mode and its folder are its only
 * access. A call over {@link #tasks()} is a task's and carries a task's signature ({@link
 * PlannerSignature#TASK_HEADER}) over the run's bytes {@code GET /run} answers there.
 *
 * @param planner The person's socket, {@value #PLANNER}.
 * @param tasks The tasks' socket, {@value #TASKS}.
 */
public record PlannerSockets(Path planner, Path tasks) {

    /** The directory under the runtime directory. */
    public static final String DIRECTORY = "porelo-planner";

    /** The person's socket there. */
    public static final String PLANNER = "planner.sock";

    /** The tasks' socket there. */
    public static final String TASKS = "tasks.sock";

    /**
     * The most bytes a socket's path may take, in UTF-8: Linux's {@code sun_path} holds 108 bytes,
     * and the JDK, which binds the planner's sockets, refuses a path of 107 bytes or more.
     */
    public static final int MOST_PATH = 106;

    private static final Path RUN_USER = Path.of("/run/user");

    private static final int TYPE = 0xf000;
    static final int DIRECTORY_TYPE = 0x4000;
    static final int SOCKET_TYPE = 0xc000;
    private static final int LINK_TYPE = 0xa000;
    private static final int OTHERS_WRITE = 0x12;
    private static final int STICKY = 0x200;

    /** Why the sockets cannot be used. */
    public enum Reason {
        /** There is no socket: no planner runs for this account. */
        NOT_RUNNING,
        /** A socket, its folder or a directory above them fails a check, named in the message. */
        REFUSED,
        /** A socket's path is longer than {@value #MOST_PATH} bytes. */
        TOO_LONG
    }

    /** How long a socket found open waits before it is looked at once more. */
    private static final long MODE_PAUSE_MILLIS = 100;

    /** The sockets cannot be used, for a {@link Reason}. */
    public static final class Unreachable extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Why. */
        private final Reason reason;

        /**
         * A refusal.
         *
         * @param reason Why.
         * @param message What failed, naming the path.
         * @param cause What failed below, if anything.
         */
        public Unreachable(
                final Reason reason, final String message, final @Nullable Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        /**
         * Why.
         *
         * @return The reason.
         */
        public Reason reason() {
            return reason;
        }
    }

    /**
     * The account's runtime directory: {@code XDG_RUNTIME_DIR} when set and not empty, else {@code
     * /run/user/<uid>}, as the planner itself chooses.
     *
     * @param environment The process's environment.
     * @param uid The account's user id.
     * @return The directory.
     */
    public static Path runtimeDirectory(final Map<String, String> environment, final long uid) {
        final String runtime = environment.getOrDefault("XDG_RUNTIME_DIR", "");
        return runtime.isEmpty() ? RUN_USER.resolve(Long.toString(uid)) : Path.of(runtime);
    }

    /**
     * Finds the sockets and checks them.
     *
     * @param runtimeDirectory The runtime directory, an absolute path.
     * @param uid The account's user id, which owns the folder and the sockets.
     * @return The sockets.
     * @throws Unreachable {@link Reason#NOT_RUNNING} when a socket or its folder is missing, {@link
     *     Reason#TOO_LONG} when a socket's path cannot be a socket's address, {@link
     *     Reason#REFUSED} when a check fails.
     */
    public static PlannerSockets find(final Path runtimeDirectory, final long uid) {
        final String runtime = runtimeDirectory.toString();
        if (!runtime.startsWith("/")) {
            throw refused("the runtime directory is not an absolute path");
        }
        final List<String> steps = new ArrayList<>();
        for (final String step : runtime.split("/")) {
            if (step.equals(".") || step.equals("..")) {
                // A link could stand where the checks below see a directory.
                throw refused("the runtime directory names . or ..");
            }
            if (!step.isEmpty()) {
                steps.add(step);
            }
        }
        final Path base;
        try {
            base = Path.of("/", steps.toArray(String[]::new));
        } catch (final InvalidPathException ex) {
            throw refused("the runtime directory is no usable path: " + ex.getReason(), ex);
        }
        Path above = Path.of("/");
        for (final String step : steps) {
            above(above, uid);
            above = above.resolve(step);
        }
        final Path real = real(base, uid);
        final Path directory = real.resolve(DIRECTORY);
        final Path planner = directory.resolve(PLANNER);
        final Path tasks = directory.resolve(TASKS);
        for (final Path socket : new Path[] {planner, tasks}) {
            if (socket.toString().getBytes(StandardCharsets.UTF_8).length > MOST_PATH) {
                throw new Unreachable(
                        Reason.TOO_LONG,
                        "the planner's socket "
                                + socket
                                + " is longer than a socket's address holds ("
                                + MOST_PATH
                                + " bytes)",
                        null);
            }
        }
        ownOnly(real, uid, DIRECTORY_TYPE, planner);
        ownOnly(directory, uid, DIRECTORY_TYPE, planner);
        ownSocket(planner, uid);
        ownSocket(tasks, uid);
        return new PlannerSockets(planner, tasks);
    }

    /**
     * The runtime directory reached without a link: every directory above it on its real path is
     * checked as well, so a link above it cannot lead the call where another account may change
     * what it finds.
     */
    private static Path real(final Path base, final long own) {
        final Path parent = base.getParent();
        final Path name = base.getFileName();
        if (parent == null || name == null) {
            throw refused("the runtime directory is the root directory");
        }
        final Path real;
        try {
            real = parent.toRealPath();
        } catch (final NoSuchFileException ex) {
            throw notRunning(base.resolve(DIRECTORY), ex);
        } catch (final IOException ex) {
            throw refused(parent + " cannot be resolved: " + ex.getMessage(), ex);
        }
        final Path root = real.getRoot();
        Path above = root == null ? Path.of("/") : root;
        above(above, own);
        for (final Path step : real) {
            above = above.resolve(step);
            above(above, own);
        }
        return real.resolve(name);
    }

    /**
     * Refuses a directory above the runtime directory that another account could change: one not
     * root's or this account's, or one others may write that is not sticky. A link of root or this
     * account is followed, as the window follows it.
     */
    private static void above(final Path path, final long own) {
        final Entry entry = entry(path, path);
        if (entry.owner() != 0 && entry.owner() != own) {
            throw refused(path + " belongs to another account");
        }
        if ((entry.mode() & TYPE) == LINK_TYPE) {
            return;
        }
        if ((entry.mode() & TYPE) != DIRECTORY_TYPE) {
            throw refused(path + " is not a directory");
        }
        if ((entry.mode() & OTHERS_WRITE) != 0 && (entry.mode() & STICKY) == 0) {
            throw refused(path + " may be changed by other accounts");
        }
    }

    /**
     * Refuses a socket unless it is closed to all others. A server binds with the process's umask
     * and closes the mode a moment later; a socket found open in that moment is looked at once more
     * after a short pause, and refused only if it is still open. Another account cannot reach it
     * meanwhile, as the folder above is closed to it.
     */
    private static void ownSocket(final Path socket, final long own) {
        try {
            ownOnly(socket, own, SOCKET_TYPE, socket);
        } catch (final Unreachable open) {
            if (open.reason() != Reason.REFUSED || (entry(socket, socket).mode() & 0x3f) == 0) {
                throw open;
            }
            try {
                Thread.sleep(MODE_PAUSE_MILLIS);
            } catch (final InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw open;
            }
            ownOnly(socket, own, SOCKET_TYPE, socket);
        }
    }

    /** Refuses a path unless it is of a type, no link, this account's and closed to all others. */
    static void ownOnly(final Path path, final long own, final int type, final Path socket) {
        final Entry entry = entry(path, socket);
        if ((entry.mode() & TYPE) != type) {
            throw refused(path + " is not a " + (type == SOCKET_TYPE ? "socket" : "directory"));
        }
        if (entry.owner() != own) {
            throw refused(path + " belongs to another account");
        }
        // The planner makes them owner-only; one others may open lets them call as the person.
        if ((entry.mode() & 0x3f) != 0) {
            throw refused(path + " may be opened by other accounts");
        }
    }

    /** A path's owner and mode, of a link itself. */
    private record Entry(long owner, int mode) {}

    private static Entry entry(final Path path, final Path socket) {
        try {
            final Map<String, Object> read =
                    Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
            if (read.get("uid") instanceof Number owner
                    && read.get("mode") instanceof Number mode) {
                return new Entry(owner.longValue(), mode.intValue());
            }
            throw refused(path + " names no owner or mode");
        } catch (final NoSuchFileException ex) {
            throw notRunning(socket, ex);
        } catch (final IOException | UnsupportedOperationException ex) {
            throw refused(path + " cannot be read: " + ex.getMessage(), ex);
        }
    }

    private static Unreachable notRunning(final Path socket, final Exception cause) {
        return new Unreachable(
                Reason.NOT_RUNNING, "no planner runs: " + socket + " is missing", cause);
    }

    private static Unreachable refused(final String why) {
        return refused(why, null);
    }

    private static Unreachable refused(final String why, final @Nullable Throwable cause) {
        return new Unreachable(Reason.REFUSED, "the planner's socket is refused: " + why, cause);
    }
}
