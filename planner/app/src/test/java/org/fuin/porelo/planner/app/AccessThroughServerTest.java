package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.catalina.Context;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

    @Test
    void aKeptConnectionServesPastAHundredCallsAndAfterAPauseOnBothSockets(
            @Autowired final ServletWebServerApplicationContext application) throws Exception {
        // Harm: a caller that keeps its connection loses the call it writes as the server closes
        // it, and cannot know whether that call ran.
        final TomcatWebServer server = (TomcatWebServer) application.getWebServer();
        final PlannerSockets sockets = Sockets.of(RUNTIME);
        for (final org.apache.catalina.connector.Connector connector :
                server.getTomcat().getService().findConnectors()) {
            final SocketProtocol protocol = (SocketProtocol) connector.getProtocolHandler();
            final boolean tasks = sockets.tasks().toString().equals(protocol.socketPath());
            final Path socket = tasks ? sockets.tasks() : sockets.planner();
            final String target = tasks ? "/run" : "/health";
            final int timeout = protocol.getConnectionTimeout();
            protocol.setConnectionTimeout(200);
            try (SocketChannel kept = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                kept.connect(UnixDomainSocketAddress.of(socket));
                for (int call = 1; call <= 101; call++) {
                    assertThat(statusOnKept(kept, target))
                            .as("call %s of one connection on %s", call, socket.getFileName())
                            .isEqualTo("HTTP/1.1 200");
                }
                // Tomcat looks for connections past their limit about once a second.
                Thread.sleep(3000);
                assertThat(statusOnKept(kept, target))
                        .as("a call after a pause past the limit on %s", socket.getFileName())
                        .isEqualTo("HTTP/1.1 200");
            } finally {
                protocol.setConnectionTimeout(timeout);
            }
        }
    }

    @Test
    @Timeout(120)
    void tasksThatKeepEveryConnectionOfTheirSocketLeaveThePersonsSocketAnswering(
            @Autowired final ServletWebServerApplicationContext application) throws Exception {
        // Harm: a task keeps opening connections until the planner has no file left to open, and
        // the person's own calls go unanswered.
        final PlannerSockets sockets = Sockets.of(RUNTIME);
        final SocketProtocol tasks = protocolOf(application, sockets.tasks());
        // One is counted ahead while the socket waits for its next caller.
        for (int tries = 0; tasks.getConnectionCount() > 1 && tries < 1000; tries++) {
            Thread.sleep(10);
        }
        assertThat(tasks.getConnectionCount()).as("connections left of other tests").isEqualTo(1);
        final Logger logger = (Logger) LoggerFactory.getLogger(SocketEndpoint.class);
        final List<String> lines = new CopyOnWriteArrayList<>();
        final AppenderBase<ILoggingEvent> appender =
                new AppenderBase<>() {
                    @Override
                    protected void append(final ILoggingEvent event) {
                        lines.add(event.getFormattedMessage());
                    }
                };
        appender.start();
        logger.addAppender(appender);
        final List<SocketChannel> kept = new ArrayList<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int each = 1; each <= 256; each++) {
                    kept.add(connected(sockets.tasks()));
                    assertThat(statusOnKept(kept.getLast(), "/run"))
                            .as("the call on connection %s", each)
                            .isEqualTo("HTTP/1.1 200");
                }
                final SocketChannel late = connected(sockets.tasks());
                kept.add(late);
                final Future<String> waiting = callers.submit(() -> statusOnKept(late, "/run"));

                assertThat(Sockets.person(RUNTIME, "GET", "/health", null, null).status())
                        .as("the person's call while the tasks' socket is full")
                        .isEqualTo(200);
                Thread.sleep(1000);
                assertThat(waiting.isDone()).as("connection 257 answered beside 256").isFalse();

                kept.getFirst().close();
                assertThat(waiting.get(30, TimeUnit.SECONDS))
                        .as("connection 257 once one of the 256 closed")
                        .isEqualTo("HTTP/1.1 200");
                // Full a second time: an answer here shows the socket passed its bound again.
                kept.get(1).close();
                kept.add(connected(sockets.tasks()));
                assertThat(statusOnKept(kept.getLast(), "/run"))
                        .as("a connection after the socket was full twice")
                        .isEqualTo("HTTP/1.1 200");
                assertThat(lines)
                        .as("the log's lines on the full socket")
                        .singleElement()
                        .asString()
                        .contains("tasks.sock", "256");
            } finally {
                for (final SocketChannel each : kept) {
                    each.close();
                }
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static SocketProtocol protocolOf(
            final ServletWebServerApplicationContext application, final Path socket) {
        for (final org.apache.catalina.connector.Connector connector :
                ((TomcatWebServer) application.getWebServer())
                        .getTomcat()
                        .getService()
                        .findConnectors()) {
            final SocketProtocol protocol = (SocketProtocol) connector.getProtocolHandler();
            if (socket.toString().equals(protocol.socketPath())) {
                return protocol;
            }
        }
        throw new AssertionError("No connector listens on " + socket);
    }

    private static SocketChannel connected(final Path socket) throws IOException {
        final SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        channel.connect(UnixDomainSocketAddress.of(socket));
        return channel;
    }

    /** One call on a kept connection, its answer read whole; its version and status. */
    private static String statusOnKept(final SocketChannel kept, final String target)
            throws IOException {
        try {
            kept.write(
                    ByteBuffer.wrap(
                            ("GET " + target + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII)));
        } catch (final IOException closed) {
            return "the connection is closed: " + closed.getMessage();
        }
        final StringBuilder answer = new StringBuilder();
        final ByteBuffer in = ByteBuffer.allocate(8192);
        while (!whole(answer)) {
            if (kept.read(in) < 0) {
                return "the connection is closed after " + answer.length() + " bytes";
            }
            in.flip();
            answer.append(StandardCharsets.ISO_8859_1.decode(in));
            in.clear();
        }
        return answer.substring(0, "HTTP/1.1 200".length());
    }

    private static boolean whole(final StringBuilder answer) {
        final int head = answer.indexOf("\r\n\r\n");
        if (head < 0) {
            return false;
        }
        final Matcher length =
                Pattern.compile("(?i)\r\nContent-Length: *(\\d+)")
                        .matcher(answer.substring(0, head));
        return length.find()
                ? answer.length() == head + 4 + Integer.parseInt(length.group(1))
                : answer.toString().endsWith("\r\n0\r\n\r\n");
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
