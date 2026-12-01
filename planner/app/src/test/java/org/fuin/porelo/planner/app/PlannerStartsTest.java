package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlannerStartsTest {

    private static final Path RUNTIME = create();

    @LocalServerPort private int port;

    @Autowired private ApplicationContext context;

    @DynamicPropertySource
    static void runtimeDirectory(final DynamicPropertyRegistry registry) {
        registry.add("planner.runtime-directory", RUNTIME::toString);
        registry.add("planner.log.base", RUNTIME::toString);
    }

    @AfterAll
    static void deleteRuntimeDirectory() throws IOException {
        RuntimeDirectories.delete(RUNTIME);
    }

    @Test
    void aTestPlannerKeepsItsProjectsInTheBuildsOwnDirectory() {
        // Harm: a test planner started without a state base reads the projects.json of the
        // account running the tests, opens that person's projects with their token, and a test
        // that gives a project writes over the file.
        final String base = context.getEnvironment().getProperty("planner.state.base", "");
        assertThat(base).as("the test planner's state base").isNotBlank();
        assertThat(Path.of(base).toAbsolutePath().normalize())
                .as("the test planner's state base")
                .startsWith(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath());
    }

    @Test
    void thePlannerStartsAndSaysItIsUpOnTheLoopbackAddress() throws Exception {
        // A planner that does not start leaves the window without a board.
        final HttpResponse<String> answer =
                Signing.sign(
                                port,
                                RuntimeDirectories.read(RUNTIME).token(),
                                "GET",
                                "/health",
                                null,
                                null)
                        .send();
        assertThat(answer.statusCode()).as("the health call's status").isEqualTo(200);
        assertThat(answer.body()).as("the health call's answer").contains("\"status\":\"UP\"");
    }

    @Test
    void thePlannerCannotBeReachedOnAnotherAddressOfThisComputer() throws Exception {
        // A planner on every address could be reached from another computer on the network.
        final InetAddress other = anotherAddress();
        assertThatThrownBy(
                        () -> {
                            try (Socket socket = new Socket()) {
                                socket.connect(new InetSocketAddress(other, port), 1000);
                            }
                        })
                .as("a connection to %s:%d", other.getHostAddress(), port)
                .isInstanceOf(IOException.class);
    }

    @Test
    void theAnswersReadTheHeldItemsTheWatchFills() {
        // Harm: the place watch reads a task's held items into a component no answer reads, so
        // the card never shows them.
        final TaskHelds helds = context.getBean(TaskHelds.class);

        assertThat(List.of(PlaceWatch.class, WorkService.class, Problems.class))
                .allSatisfy(
                        type ->
                                assertThat(context.getBean(type))
                                        .as(type.getSimpleName())
                                        .extracting("helds")
                                        .isSameAs(helds));
    }

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An address of this computer other than the loopback one; the test fails without one. */
    private static InetAddress anotherAddress() throws SocketException {
        for (final NetworkInterface face :
                Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (face.isUp() && !face.isLoopback()) {
                for (final InetAddress address : Collections.list(face.getInetAddresses())) {
                    if (address instanceof Inet4Address) {
                        return address;
                    }
                }
            }
        }
        throw new IllegalStateException(
                "this computer has no IPv4 address but the loopback one to try the planner on");
    }
}
