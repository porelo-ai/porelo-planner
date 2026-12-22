package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.tomcat.util.net.NioEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tomcat's NIO endpoint for one Unix socket of the planner's. Tomcat removes the socket's file
 * after it closed the server socket and logs a failure to close when the file is gone already; the
 * planner's end hook removes the files at once, so a file gone is no failure here. A socket with
 * all its connections open leaves further callers waiting; the first time, the log says so.
 */
final class SocketEndpoint extends NioEndpoint {

    private static final Logger LOG = LoggerFactory.getLogger(SocketEndpoint.class);

    private final AtomicBoolean fullSaid = new AtomicBoolean();

    @Override
    protected void countUpOrAwaitConnection() throws InterruptedException {
        // Asked before each connection is taken; at the bound it waits until one closes.
        if (getMaxConnections() >= 0
                && getConnectionCount() >= getMaxConnections()
                && fullSaid.compareAndSet(false, true)) {
            LOG.warn(
                    "All {} connections {} takes at once are open; a further caller waits until"
                            + " one closes",
                    getMaxConnections(),
                    getUnixDomainSocketPath());
        }
        super.countUpOrAwaitConnection();
    }

    @Override
    protected void doCloseServerSocket() throws IOException {
        try {
            super.doCloseServerSocket();
        } catch (final NoSuchFileException gone) {
            // The file the close would remove is removed already; the socket itself is closed.
        }
    }
}
