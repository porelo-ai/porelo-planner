package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/** The log file of a started planner, as its health answer names it. */
class PlannerLogTest {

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
    void aRefusedTasksSignatureDoesNotReachTheLogAtDebug() throws Exception {
        // The log is kept for days; a signature written there hands what a caller sent to anyone
        // who reads it.
        final Path log = runtime.resolve("porelo/logs/planner.log");
        final String sent = "porelo-service-planner-task-request-1;t=1;n=marker" + "q".repeat(31);
        try (ConfigurableApplicationContext planner =
                PlannerApplication.run(
                        "--planner.runtime-directory=" + runtime,
                        "--planner.log.base=" + runtime,
                        "--logging.level.org.fuin.porelo.planner=DEBUG")) {
            final RuntimeDirectories.Address address = RuntimeDirectories.read(runtime);
            assertThat(RuntimeDirectories.log(runtime))
                    .as("the log file the health answer names")
                    .isEqualTo(log.toString());
            assertThat(PersonCalls.call(address, "GET", "/health", null, null).send().statusCode())
                    .as("the person's call")
                    .isEqualTo(200);
            assertThat(
                            Sockets.call(
                                            address.tasks(),
                                            "GET",
                                            "/health",
                                            null,
                                            null,
                                            new org.fuin.porelo.planner.client.PlannerClient.Header(
                                                    "Porelo-Task-Signature", sent))
                                    .status())
                    .as("a task's call with a malformed signature")
                    .isEqualTo(401);
        }
        final List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertThat(lines)
                .as("the log's lines: the start and the refused call at least")
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(lines)
                .as("lines holding the signature sent")
                .noneMatch(line -> line.contains(sent));
    }

    @Test
    void theMockModeWritesNoLogAndNamesNone() throws Exception {
        // The mock mode serves the window's tests; a log of its own would mix into the person's.
        try (ConfigurableApplicationContext planner =
                PlannerApplication.run(
                        "--planner.runtime-directory=" + runtime,
                        "--planner.log.base=" + runtime,
                        "--mock")) {
            assertThat(RuntimeDirectories.health(runtime).has("log"))
                    .as("the mock's health answer has no log member, not a null one")
                    .isFalse();
        }
        assertThat(runtime.resolve("porelo")).as("a log directory of the mock").doesNotExist();
    }
}
