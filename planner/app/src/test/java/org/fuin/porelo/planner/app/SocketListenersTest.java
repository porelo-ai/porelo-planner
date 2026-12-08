package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.test.util.ReflectionTestUtils;

class SocketListenersTest {

    private Path runtime;

    @BeforeEach
    void makeRuntimeDirectory() throws IOException {
        runtime = RuntimeDirectories.create();
    }

    @AfterEach
    void deleteRuntimeDirectory() throws IOException {
        RuntimeDirectories.delete(runtime);
    }

    @Test
    void aSocketProtocolBindsWhenTheServerStartsAndNotWhenItIsMade() {
        // Harm: the socket opens while the application's beans are still made, so a caller
        // connects to a planner that answers nothing yet; by name, Tomcat's own property is not
        // found in the native executable.
        final SocketProtocol protocol = new SocketProtocol();

        protocol.listenOn(runtime.resolve("a.sock").toString());

        assertThat(protocol.bindsOnInit())
                .as("the endpoint binds at its start, set without reflection")
                .isFalse();
    }

    @Test
    void theTasksConnectorFailsTheStartWhenItsSocketCannotBeOpened() throws Exception {
        // Harm: a tasks' socket that fails to open is swallowed until a start check names port -1,
        // so the person is told nothing of the socket.
        try (SocketFolder folder = SocketFolder.open(runtime.toString())) {
            final TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();

            new SocketListeners(folder).customize(factory);

            assertThat(factory.getAdditionalConnectors())
                    .as("the tasks' connector")
                    .singleElement()
                    .extracting(c -> ReflectionTestUtils.getField(c, "throwOnFailure"))
                    .as("it fails the start, as the main connector does")
                    .isEqualTo(true);
        }
    }
}
