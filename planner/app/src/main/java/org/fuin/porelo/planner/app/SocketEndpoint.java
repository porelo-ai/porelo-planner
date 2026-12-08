package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import org.apache.tomcat.util.net.NioEndpoint;

/**
 * Tomcat's NIO endpoint for one Unix socket of the planner's. Tomcat removes the socket's file
 * after it closed the server socket and logs a failure to close when the file is gone already; the
 * planner's end hook removes the files at once, so a file gone is no failure here.
 */
final class SocketEndpoint extends NioEndpoint {

    @Override
    protected void doCloseServerSocket() throws IOException {
        try {
            super.doCloseServerSocket();
        } catch (final NoSuchFileException gone) {
            // The file the close would remove is removed already; the socket itself is closed.
        }
    }
}
