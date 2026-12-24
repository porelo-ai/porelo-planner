package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

/** The way of an attached file as the started planner wires it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AttachmentWiringTest {

    private static final Path RUNTIME = create();

    @TestBean private AgentOperations agentOperations;

    static AgentOperations agentOperations() {
        return Attaching.operations();
    }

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
    void anUnknownProjectIsAnsweredAsAReadOfItsBoardIs() throws Exception {
        // Harm: a refusal ahead of the controllers that the window cannot read, or a file taken
        // in for a project that is not there.
        final PlannerClient.Answer read =
                Sockets.person(RUNTIME, "GET", "/projects/alpha/workflow", null, null);
        final PlannerClient.Answer attached =
                Sockets.person(
                        RUNTIME,
                        "POST",
                        Attaching.PATH + "?type=image/png",
                        "application/octet-stream",
                        "file");
        assertThat(Sockets.text(read)).as("a read of the board").contains("NoSuchProject");
        assertThat(attached.status()).as("the status").isEqualTo(read.status());
        assertThat(Sockets.text(attached)).as("the problem").isEqualTo(Sockets.text(read));
        assertThat(attached.values("Content-Type")).isEqualTo(read.values("Content-Type"));
    }

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
