package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.catalina.Context;
import org.fuin.porelo.planner.client.PlannerClient;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccessThroughServerTest {

    private static final Path RUNTIME = create();

    @DynamicPropertySource
    static void runtimeDirectory(final DynamicPropertyRegistry registry) {
        registry.add("planner.runtime-directory", RUNTIME::toString);
        registry.add("planner.log.base", RUNTIME::toString);
    }

    @AfterAll
    static void deleteRuntimeDirectory() throws IOException {
        RuntimeDirectories.delete(RUNTIME);
    }

    /** Keeps server leftovers inside the build directory, where clean removes them. */
    @Test
    void theEmbeddedServerKeepsItsBaseAndDocumentRootUnderTarget(
            @Autowired final ServletWebServerApplicationContext application) throws IOException {
        // Harm: repeated test runs fill the system's temporary directory with server leftovers.
        final Path target = Path.of("target").toRealPath();
        final TomcatWebServer server = (TomcatWebServer) application.getWebServer();
        final Path base = server.getTomcat().getServer().getCatalinaBase().toPath().toRealPath();
        assertThat(base.startsWith(target))
                .as("Tomcat's base directory %s lies under %s", base, target)
                .isTrue();
        final Context context = (Context) server.getTomcat().getHost().findChild("");
        final Path docbase = Path.of(context.getDocBase()).toRealPath();
        assertThat(docbase.startsWith(target))
                .as("Tomcat's document base %s lies under %s", docbase, target)
                .isTrue();
    }

    @Test
    void aCallOverThePersonsSocketIsThePersonsWithNoSignature() throws Exception {
        // Harm: the person's own programs could not reach their planner, or an unknown path
        // answered as anything but not found.
        final PlannerClient.Answer health = Sockets.person(RUNTIME, "GET", "/health", null, null);
        assertThat(health.status()).as("the status of the person's call").isEqualTo(200);
        assertThat(Sockets.person(RUNTIME, "GET", "/nothing-here", null, null).status())
                .as("an unknown path over the person's socket")
                .isEqualTo(404);
    }

    @Test
    void aPercentEncodedReferenceReachesTheIdCheckDecodedThroughTheServer() throws Exception {
        // Harm: the server keeping or refusing the encoded '#', so no item a tracker keeps can be
        // opened, or one that is no id passing it.
        final PlannerClient.Answer taken =
                Sockets.person(
                        RUNTIME, "GET", "/projects/alpha/stories/porelo-store%237", null, null);
        assertThat(taken.status())
                .as("a reference taken as an id, the project then unknown: %s", Sockets.text(taken))
                .isEqualTo(404);
        assertThat(Sockets.text(taken)).as("the refusal's type").contains("NoSuchProject");
        final PlannerClient.Answer refused =
                Sockets.person(
                        RUNTIME, "GET", "/projects/alpha/issues/porelo-store%2307", null, null);
        assertThat(refused.status())
                .as("a reference with a leading zero refused as no id: %s", Sockets.text(refused))
                .isEqualTo(400);
        assertThat(Sockets.text(refused)).as("the refusal's type").contains("InvalidName");
    }

    @Test
    void aCallWithoutATasksSignatureOverTheTasksSocketIsRefusedOnAnyPath() throws Exception {
        // Harm: a program reaching the tasks' socket acting as the person, on a known path or an
        // unknown one, or a header naming the person counting for anything there.
        assertRefused(
                Sockets.tasks(RUNTIME, "GET", "/health", null, null),
                "no signature on a known path");
        assertRefused(
                Sockets.tasks(RUNTIME, "GET", "/nothing-here", null, null),
                "no signature on an unknown path");
        assertRefused(
                Sockets.tasks(
                        RUNTIME,
                        "GET",
                        "/health",
                        null,
                        null,
                        new PlannerClient.Header("Authorization", "Bearer person")),
                "a bearer");
    }

    @Test
    void theRunIsItsThirtyTwoBytesOnTheTasksSocketAlone() throws Exception {
        // Harm: a task signing for no run, or the run's bytes answered where the person's calls go.
        final byte[] run =
                new PlannerClient(Sockets.of(RUNTIME).tasks(), java.time.Duration.ofSeconds(30))
                        .run();
        assertThat(run).as("the run's bytes").hasSize(32);
        assertThat(
                        new PlannerClient(
                                        Sockets.of(RUNTIME).tasks(),
                                        java.time.Duration.ofSeconds(30))
                                .run())
                .as("the same run asked again")
                .isEqualTo(run);
        assertThat(Sockets.person(RUNTIME, "GET", "/run", null, null).status())
                .as("GET /run over the person's socket")
                .isEqualTo(404);
    }

    @Test
    void thePlannerListensOnItsTwoSocketsAndNoPort(
            @Autowired final ServletWebServerApplicationContext application) throws Exception {
        // Harm: a port any local account can open, or a socket others may connect to.
        final TomcatWebServer server = (TomcatWebServer) application.getWebServer();
        assertThat(server.getTomcat().getService().findConnectors())
                .as("the person's socket and the tasks', and no third")
                .hasSize(2);
        assertThat(RUNTIME.resolve("porelo-planner").resolve("planner.json"))
                .as("no address file: there is no port to name")
                .doesNotExist();
        for (final org.apache.catalina.connector.Connector connector :
                server.getTomcat().getService().findConnectors()) {
            assertThat(connector.getProtocolHandler())
                    .as("every connector on the planner's socket protocol")
                    .isInstanceOf(SocketProtocol.class);
            assertThat(((SocketProtocol) connector.getProtocolHandler()).socketPath())
                    .as("every connector on a socket, never a port")
                    .isNotNull();
        }
        final PlannerSockets sockets = Sockets.of(RUNTIME);
        for (final Path socket : List.of(sockets.planner(), sockets.tasks())) {
            assertThat(java.nio.file.Files.getPosixFilePermissions(socket))
                    .as("%s for the account alone", socket.getFileName())
                    .isEqualTo(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void theServerLogsACallOfTheRightCallerAndNoOther() throws Exception {
        // Harm: the log filter not reached or placed ahead of the check, so no call has its line,
        // or a refused call writes one.
        final Logger logger = (Logger) LoggerFactory.getLogger(CallLog.class);
        final List<String> lines = new CopyOnWriteArrayList<>();
        final AppenderBase<ILoggingEvent> kept =
                new AppenderBase<>() {
                    @Override
                    protected void append(final ILoggingEvent event) {
                        lines.add(event.getFormattedMessage());
                    }
                };
        kept.start();
        logger.addAppender(kept);
        try {
            Sockets.tasks(RUNTIME, "GET", "/projects/alpha/stories", null, null);
            Sockets.person(RUNTIME, "GET", "/health", null, null);
            // The line is written once the answer is, which may reach the caller first.
            for (int tries = 0; lines.isEmpty() && tries < 500; tries++) {
                Thread.sleep(10);
            }
        } finally {
            logger.detachAppender(kept);
        }

        assertThat(lines).singleElement().asString().startsWith("Call GET /health answered 200: ");
    }

    private static void assertRefused(final PlannerClient.Answer answer, final String what) {
        assertThat(answer.status()).as("the status with %s", what).isEqualTo(401);
        assertThat(answer.values("WWW-Authenticate"))
                .as("the challenge with %s", what)
                .containsExactly("porelo-service-planner-task-request-1");
        assertThat(answer.body()).as("the body with %s, which must say nothing", what).isEmpty();
    }

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
