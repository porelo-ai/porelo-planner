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
