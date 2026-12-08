package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The client in a native image that holds no metadata but the jars' own, run by {@code -Pnative}.
 */
class ClientNativeTest {

    @TempDir Path parent;

    // Prevents a native caller from failing to sign because the SHA-256 provider was left out of
    // the image.
    @Test
    void makesATasksFormWithoutMetadata() {
        assertThat(
                        PlannerSignature.taskRequestBytes(
                                new PlannerSignature.Request(
                                        "GET",
                                        "/projects",
                                        PlannerClient.HOST,
                                        "",
                                        "x".getBytes(StandardCharsets.UTF_8),
                                        1L,
                                        new byte[16]),
                                new byte[PlannerSignature.RUN_BYTES]))
                .as("a task's form made in the image, over the body's and the run's SHA-256")
                .startsWith(
                        (PlannerSignature.TASK_REQUEST + "\0").getBytes(StandardCharsets.US_ASCII));
    }

    // Prevents a native image from signing a task's request in a namespace Porelo no longer judges
    // in.
    @Test
    void namesTheServiceNamespaceOfATasksSignature() {
        assertThat(PlannerSignature.NAMESPACE)
                .as("the namespace Porelo builds from the service name")
                .isEqualTo("porelo-service-planner");
        assertThat(PlannerSignature.TASK_REQUEST)
                .as("the form's label starts with the namespace")
                .startsWith(PlannerSignature.NAMESPACE + "-");
    }

    // Prevents a native caller from failing to find the planner because the owner and mode of the
    // sockets' directories cannot be read in the image, or from failing to call it because a Unix
    // socket cannot be opened there.
    @Test
    void findsAndCallsThePlannerOverItsSocketWithoutMetadata() throws Exception {
        final Path runtime = Files.createDirectory(parent.resolve("run"));
        final Path directory = Files.createDirectory(runtime.resolve(PlannerSockets.DIRECTORY));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwx------"));
        final long own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();
        try (ServerSocketChannel planner = listen(directory.resolve(PlannerSockets.PLANNER));
                ServerSocketChannel tasks = listen(directory.resolve(PlannerSockets.TASKS))) {
            final PlannerSockets sockets = PlannerSockets.find(runtime, own);
            final PlannerClient client =
                    new PlannerClient(sockets.planner(), Duration.ofSeconds(10));
            assertThat(
                            new String(
                                    served(
                                                    planner,
                                                    client,
                                                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n")
                                            .body(),
                                    StandardCharsets.UTF_8))
                    .as("a chunked answer read in the image")
                    .isEqualTo("ok");
            assertThat(
                            new String(
                                    served(
                                                    planner,
                                                    client,
                                                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                                            .body(),
                                    StandardCharsets.UTF_8))
                    .as("an answer of a given length read in the image")
                    .isEqualTo("ok");
            final String past =
                    "HTTP/1.1 200 OK\r\nContent-Length: "
                            + (PlannerClient.MOST_ANSWER + 1)
                            + "\r\n\r\n";
            assertThat(
                            org.assertj.core.api.Assertions.catchThrowableOfType(
                                            PlannerClient.NoAnswer.class,
                                            () -> served(planner, client, past))
                                    .reason())
                    .as("an answer past 16 MiB in the image")
                    .isEqualTo(PlannerClient.NoAnswer.Reason.TOO_LARGE);
        }
    }

    /**
     * One call to the client, answered by the server with the text given after the request's head.
     */
    private static PlannerClient.Answer served(
            final ServerSocketChannel server, final PlannerClient client, final String answer)
            throws Exception {
        final CompletableFuture<Void> served =
                CompletableFuture.runAsync(
                        () -> {
                            try (SocketChannel channel = server.accept()) {
                                final ByteBuffer in = ByteBuffer.allocate(4096);
                                final StringBuilder head = new StringBuilder();
                                while (head.indexOf("\r\n\r\n") < 0 && channel.read(in) >= 0) {
                                    in.flip();
                                    head.append(StandardCharsets.US_ASCII.decode(in));
                                    in.clear();
                                }
                                final ByteBuffer out =
                                        ByteBuffer.wrap(answer.getBytes(StandardCharsets.US_ASCII));
                                while (out.hasRemaining()) {
                                    channel.write(out);
                                }
                            } catch (final IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
        try {
            return client.call(
                    new PlannerClient.Call("GET", "/health", List.of(), null, new byte[0]));
        } finally {
            served.get();
        }
    }

    private static ServerSocketChannel listen(final Path socket) throws IOException {
        final ServerSocketChannel channel =
                ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        .bind(UnixDomainSocketAddress.of(socket));
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        return channel;
    }
}
