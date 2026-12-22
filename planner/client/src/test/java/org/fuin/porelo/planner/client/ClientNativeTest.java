package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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
                                        PlannerSignature.HOST,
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
    // sockets' directories cannot be read in the image.
    @Test
    void findsThePlannersSocketsWithoutMetadata() throws Exception {
        final Path runtime = Files.createDirectory(parent.resolve("run"));
        final Path directory = Files.createDirectory(runtime.resolve(PlannerSockets.DIRECTORY));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwx------"));
        final long own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();
        try (ServerSocketChannel planner = listen(directory.resolve(PlannerSockets.PLANNER));
                ServerSocketChannel tasks = listen(directory.resolve(PlannerSockets.TASKS))) {
            final PlannerSockets sockets = PlannerSockets.find(runtime, own);
            assertThat(sockets.planner())
                    .as("the person's socket found in the image")
                    .isEqualTo(directory.resolve(PlannerSockets.PLANNER));
            assertThat(sockets.tasks())
                    .as("the tasks' socket found in the image")
                    .isEqualTo(directory.resolve(PlannerSockets.TASKS));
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
