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

    // Prevents a native caller from failing to sign because the HMAC or SHA-256 provider was left
    // out of the image.
    @Test
    void signsWithoutMetadata() {
        assertThat(PlannerSignature.proof("echo-marker", 4711, new byte[32]))
                .as("a proof made in the image, an HMAC")
                .hasSize(43);
        assertThat(
                        PlannerSignature.requestHeader(
                                "echo-marker",
                                new PlannerSignature.Request(
                                        "GET",
                                        "/projects",
                                        "127.0.0.1:4711",
                                        "",
                                        "x".getBytes(StandardCharsets.UTF_8),
                                        1L,
                                        new byte[16])))
                .as("a request's header made in the image, over the body's SHA-256")
                .startsWith(PlannerSignature.REQUEST + ";t=1;");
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
            final CompletableFuture<Void> served =
                    CompletableFuture.runAsync(
                            () -> {
                                try (SocketChannel channel = planner.accept()) {
                                    channel.read(ByteBuffer.allocate(4096));
                                    channel.write(
                                            ByteBuffer.wrap(
                                                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n"
                                                            .getBytes(StandardCharsets.US_ASCII)));
                                } catch (final IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });

            final PlannerClient.Answer answer =
                    new PlannerClient(sockets.planner(), Duration.ofSeconds(10))
                            .call(
                                    new PlannerClient.Call(
                                            "GET", "/health", List.of(), null, new byte[0]));

            served.get();
            assertThat(new String(answer.body(), StandardCharsets.UTF_8))
                    .as("a chunked answer read in the image")
                    .isEqualTo("ok");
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
