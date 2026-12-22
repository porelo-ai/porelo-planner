package org.fuin.porelo.planner.app;

import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.NioEndpoint;
import org.jspecify.annotations.Nullable;

/**
 * Tomcat's NIO protocol on one Unix socket of the planner's, set through its endpoint's own
 * setters: the connector's property path finds them by reflection, which the native executable does
 * not carry.
 */
public final class SocketProtocol extends Http11NioProtocol {

    /** Owner-only, as every socket of the planner's. */
    static final String PERMISSIONS = "rw-------";

    /**
     * The most connections the tasks' socket has open at once. Each is one of the planner's open
     * files and may be kept for good, so without a bound a task could leave none for the person's
     * calls.
     */
    static final int TASK_CONNECTIONS = 256;

    /** Makes the protocol, listening nowhere until {@link #listenOn(String)}. */
    public SocketProtocol() {
        super(new SocketEndpoint());
    }

    /**
     * Listens on the socket at {@code path}, for the account alone, and on no port.
     *
     * @param path The socket's path.
     */
    void listenOn(final String path) {
        final NioEndpoint endpoint = (NioEndpoint) getEndpoint();
        endpoint.setUnixDomainSocketPath(path);
        endpoint.setUnixDomainSocketPathPermissions(PERMISSIONS);
        // Spring Boot sets it by name through the connector, which the native executable cannot
        // reach; so it is set here, and the socket binds when the server starts.
        endpoint.setBindOnInit(false);
    }

    /**
     * Keeps a caller's connection open for as long as the caller does: a server that closes it,
     * after a number of calls or a pause, may do so as the caller writes the next, which then
     * cannot know whether its call ran.
     */
    void keepConnections() {
        setMaxKeepAliveRequests(-1);
        setKeepAliveTimeout(-1);
    }

    /**
     * Whether the socket binds when the server is made rather than when it starts.
     *
     * @return {@code true} when it binds early.
     */
    boolean bindsOnInit() {
        return ((NioEndpoint) getEndpoint()).getBindOnInit();
    }

    /**
     * Answers the socket it listens on.
     *
     * @return The socket's path, or {@code null} before {@link #listenOn(String)}.
     */
    @Nullable String socketPath() {
        return ((NioEndpoint) getEndpoint()).getUnixDomainSocketPath();
    }
}
