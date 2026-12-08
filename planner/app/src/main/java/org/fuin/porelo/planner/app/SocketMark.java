package org.fuin.porelo.planner.app;

import jakarta.servlet.ServletException;
import java.io.IOException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;

/**
 * Marks each request with the socket it came through, by the connector that took it, before the
 * filters run; a request of a connector on neither socket is left unmarked and refused.
 */
final class SocketMark extends ValveBase {

    private final String planner;

    private final String tasks;

    /**
     * Makes the mark.
     *
     * @param planner The person's socket's path, as its connector names it.
     * @param tasks The tasks' socket's path, as its connector names it.
     */
    SocketMark(final String planner, final String tasks) {
        super(true);
        this.planner = planner;
        this.tasks = tasks;
    }

    @Override
    public void invoke(final Request request, final Response response)
            throws IOException, ServletException {
        final String path =
                request.getConnector().getProtocolHandler() instanceof SocketProtocol protocol
                        ? protocol.socketPath()
                        : null;
        if (planner.equals(path)) {
            request.setAttribute(PlannerSocket.ATTRIBUTE, PlannerSocket.PLANNER);
        } else if (tasks.equals(path)) {
            request.setAttribute(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS);
        }
        getNext().invoke(request, response);
    }
}
