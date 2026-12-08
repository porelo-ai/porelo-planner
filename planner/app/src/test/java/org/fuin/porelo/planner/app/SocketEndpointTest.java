package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How an endpoint on a Unix socket lets go of it when the file is gone already. */
class SocketEndpointTest {

    @TempDir Path folder;

    // Harm: a warning on every stop reads as a fault and hides a real one.
    @Test
    void closingAnEndpointWhoseSocketFileWasRemovedFirstWarnsOfNothing() throws Exception {
        final Path socket = folder.resolve("t.sock");
        final SocketEndpoint endpoint = new SocketEndpoint();
        endpoint.setUnixDomainSocketPath(socket.toString());
        final AtomicInteger warnings = new AtomicInteger();
        final Logger log = Logger.getLogger(org.apache.tomcat.util.net.NioEndpoint.class.getName());
        final Handler counting =
                new Handler() {
                    @Override
                    public void publish(final LogRecord record) {
                        if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                            warnings.incrementAndGet();
                        }
                    }

                    @Override
                    public void flush() {}

                    @Override
                    public void close() {}
                };
        log.addHandler(counting);
        try {
            endpoint.init();
            assertThat(socket).as("the endpoint bound its socket").exists();
            // The planner's end hook removes the files while Spring still closes the server.
            Files.delete(socket);

            endpoint.destroy();

            assertThat(warnings).as("warnings of the endpoint's close").hasValue(0);
            assertThat(socket).as("the socket is gone").doesNotExist();
        } finally {
            log.removeHandler(counting);
        }
    }
}
