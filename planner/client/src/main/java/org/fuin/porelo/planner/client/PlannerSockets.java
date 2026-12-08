package org.fuin.porelo.planner.client;

import java.nio.file.Path;
import java.util.Map;

/**
 * The two sockets the person's planner listens on, found in {@code porelo-planner} of the account's
 * runtime directory under the checks the window holds them to: every directory above them closed to
 * other accounts and no link, the folder the account's own with mode 0700, each socket the
 * account's own with mode 0600 and no link.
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
     * The most bytes a socket's path may take: Linux's {@code sun_path} holds 108 bytes with the
     * closing zero.
     */
    public static final int MOST_PATH = 107;

    /** Why the sockets cannot be used. */
    public enum Reason {
        /** There is no socket: no planner runs for this account. */
        NOT_RUNNING,
        /** A socket, its folder or a directory above them fails a check, named in the message. */
        REFUSED,
        /** A socket's path is longer than {@value #MOST_PATH} bytes. */
        TOO_LONG
    }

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
         */
        public Unreachable(final Reason reason, final String message) {
            super(message);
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
     * @return The directory, an absolute path.
     */
    public static Path runtimeDirectory(final Map<String, String> environment, final long uid) {
        throw new UnsupportedOperationException("porelo-planner#580");
    }

    /**
     * Finds the sockets and checks them.
     *
     * @param runtimeDirectory The runtime directory, an absolute path.
     * @param uid The account's user id, which owns the folder and the sockets.
     * @return The sockets.
     * @throws Unreachable When a check fails or no planner runs.
     */
    public static PlannerSockets find(final Path runtimeDirectory, final long uid) {
        throw new UnsupportedOperationException("porelo-planner#580");
    }
}
