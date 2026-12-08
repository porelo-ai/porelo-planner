package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;

/**
 * The socket a request came through, set on it by {@link SocketMark} before any filter runs; no
 * caller can set a request's attribute, let alone one of this type.
 */
enum PlannerSocket {

    /** The person's socket: every call over it is the person's. */
    PLANNER,

    /** The tasks' socket: every call over it but {@code GET /run} carries a task's signature. */
    TASKS;

    /** The attribute the mark is kept under. */
    static final String ATTRIBUTE = PlannerSocket.class.getName();

    /**
     * The socket a request came through.
     *
     * @param request The request.
     * @return The socket, or {@code null} when no mark was set, which is refused.
     */
    static @Nullable PlannerSocket of(final HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof final PlannerSocket socket
                ? socket
                : null;
    }
}
