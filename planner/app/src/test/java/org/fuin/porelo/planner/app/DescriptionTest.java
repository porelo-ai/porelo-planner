package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The planner's own description: served as the contract gives it. */
class DescriptionTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class Served {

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

        @Test
        void thePersonsReadAnswersTheDescriptionAsJsonWithEveryMarker() throws Exception {
            final HttpResponse<String> answer =
                    PersonCalls.call(
                                    RuntimeDirectories.read(RUNTIME), "GET", "/openapi", null, null)
                            .send();
            assertThat(answer.statusCode()).as("the description's status").isEqualTo(200);
            assertThat(answer.headers().firstValue("Content-Type"))
                    .as("the description's type")
                    .hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
            final JsonNode served = new ObjectMapper().readTree(answer.body());
            assertThat(served)
                    .as("the served description, the contract's own")
                    .isEqualTo(
                            new ObjectMapper()
                                    .readTree(
                                            DescriptionTest.class.getResourceAsStream(
                                                    "/" + DescriptionController.RESOURCE)));
            assertThat(served.at("/paths/~1openapi/get/x-mcp").asText())
                    .as("the description itself is not offered to agents")
                    .startsWith("false ");
            // Without them an agent applies a correction the window offers only by a signed script.
            final JsonNode preview =
                    served.at("/paths/~1projects~1{project}~1corrections~1preview/post/x-mcp");
            assertThat(preview.isBoolean() && preview.asBoolean())
                    .as("a correction's preview is offered to agents: %s", preview)
                    .isTrue();
            final JsonNode save = served.at("/paths/~1projects~1{project}~1corrections/post/x-mcp");
            assertThat(save.isBoolean() && save.asBoolean())
                    .as("a correction's save is offered to agents: %s", save)
                    .isTrue();
        }

        @Test
        void anUnsignedReadOverTheTasksSocketIsRefused() throws Exception {
            final PlannerClient.Answer answer =
                    Sockets.tasks(RUNTIME, "GET", "/openapi", null, null);
            assertThat(answer.status())
                    .as("an unsigned read of the description by a task")
                    .isEqualTo(401);
            assertThat(answer.body()).as("the refusal's body").isEmpty();
        }

        private static Path create() {
            try {
                return RuntimeDirectories.create();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
