package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** An attached file through the planner's real server, in a process of a small heap. */
@Timeout(120)
class AttachmentThroughServerTest {

    /** Less than two such files take, and room for the server alone. */
    private static final String HEAP = "-Xmx40m";

    private Path runtime;

    private Process server;

    @BeforeEach
    void start(@TempDir final Path base) throws Exception {
        runtime = RuntimeDirectories.create();
        server =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                HEAP,
                                "-cp",
                                System.getProperty("java.class.path"),
                                AttachmentServerProcess.class.getName(),
                                runtime.toString(),
                                base.toString())
                        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
    }

    @AfterEach
    void stop() throws Exception {
        server.getOutputStream().close();
        if (!server.waitFor(30, TimeUnit.SECONDS)) {
            server.destroyForcibly().waitFor();
        }
        RuntimeDirectories.delete(runtime);
    }

    @Test
    void aFileOf25MillionBytesArrivesByteForByteInAProcessOfASmallHeap() throws Exception {
        // Harm: one file held in memory takes the planner down for everybody.
        final byte[] file = new byte[(int) Attaching.MP4];
        new Random(651).nextBytes(file);
        final Path socket = Sockets.of(runtime).planner();
        for (int call = 1; call <= 3; call++) {
            final PlannerClient.Answer answer =
                    new PlannerClient(socket, Duration.ofSeconds(60))
                            .call(
                                    new PlannerClient.Call(
                                            "POST",
                                            Attaching.PATH + "?type=video/mp4",
                                            List.of(),
                                            "application/octet-stream",
                                            file));
            assertThat(answer.status())
                    .as("call %s: %s", call, Sockets.text(answer))
                    .isEqualTo(200);
            assertThat(Sockets.text(answer))
                    .as("the size and digest of what arrived")
                    .isEqualTo(
                            file.length
                                    + " "
                                    + HexFormat.of()
                                            .formatHex(
                                                    AttachmentServerProcess.sha256().digest(file)));
        }
        assertThat(left()).as("the files left").isEmpty();
    }

    @Test
    void aRefusedBodyIsAnsweredAndItsConnectionClosed() throws Exception {
        // Harm: a caller never learns why its file was refused, or waits on a connection the
        // refusal left open. The server takes in a small body before it closes, so each is whole.
        final String post = "POST " + Attaching.PATH + "?type=";
        final String host = " HTTP/1.1\r\nHost: localhost\r\n";
        assertThat(
                        answer(
                                post
                                        + "video/mp4"
                                        + host
                                        + "Transfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n0\r\n\r\n",
                                false))
                .as("a chunked body")
                .startsWith("HTTP/1.1 411")
                .contains("Connection: close");
        assertThat(answer(post + "application/zip" + host + "Content-Length: 2\r\n\r\nPK", false))
                .as("a type not taken")
                .startsWith("HTTP/1.1 415")
                .contains("Connection: close");
        assertThat(answer(post + "video/mp4" + host + "Content-Length: 1000\r\n\r\nshort", true))
                .as("a body that breaks off, which Tomcat answers itself, whatever the filter says")
                .startsWith("HTTP/1.1 400")
                .contains("Connection: close");
        assertThat(left()).as("the files left").isEmpty();
    }

    /** Sends a request as written and reads until the server closes the connection. */
    private String answer(final String request, final boolean ends) throws Exception {
        final Path socket = Sockets.of(runtime).planner();
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socket));
            channel.write(ByteBuffer.wrap(request.getBytes(StandardCharsets.US_ASCII)));
            if (ends) {
                channel.shutdownOutput();
            }
            return new String(
                    Channels.newInputStream(channel).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private List<Path> left() throws IOException {
        try (Stream<Path> files =
                Files.list(runtime.resolve("porelo-planner").resolve("transfers"))) {
            return files.toList();
        }
    }
}
