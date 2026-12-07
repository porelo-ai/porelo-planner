package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;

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
    // address file's directories cannot be read in the image.
    @Test
    void readsTheAddressFileWithoutMetadata() throws Exception {
        final Path runtime = Files.createDirectory(parent.resolve("run"));
        final Path directory = Files.createDirectory(runtime.resolve(PlannerAddress.DIRECTORY));
        final Path file =
                Files.writeString(
                        directory.resolve(PlannerAddress.FILE),
                        "{\"port\":4711,\"token\":\"t\",\"pid\":1}");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(runtime, PosixFilePermissions.fromString("rwx------"));
        final long own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();

        assertThat(PlannerAddress.read(runtime, own).port())
                .as("the port read in the image")
                .isEqualTo(4711);
    }
}
