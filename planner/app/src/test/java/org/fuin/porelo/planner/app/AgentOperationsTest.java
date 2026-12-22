package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The operations a task may call, read from the description the planner was built with. */
class AgentOperationsTest {

    /** Every operation a task may call. */
    private static final List<String> OPEN =
            List.of(
                    "GET /openapi",
                    "GET /projects/{project}/analyses/{analysis}",
                    "GET /projects/{project}/breaches",
                    "GET /projects/{project}/issues",
                    "GET /projects/{project}/issues/{issue}",
                    "GET /projects/{project}/issues/{issue}/parts",
                    "GET /projects/{project}/issues/{issue}/work",
                    "GET /projects/{project}/outline",
                    "GET /projects/{project}/plans",
                    "GET /projects/{project}/plans/{plan}",
                    "GET /projects/{project}/plans/{plan}/draft",
                    "GET /projects/{project}/plans/{plan}/events",
                    "GET /projects/{project}/plans/{plan}/report",
                    "GET /projects/{project}/plans/{plan}/variants",
                    "GET /projects/{project}/saves/{save}",
                    "GET /projects/{project}/search",
                    "GET /projects/{project}/stories",
                    "GET /projects/{project}/stories/finished",
                    "GET /projects/{project}/stories/{story}",
                    "GET /projects/{project}/stories/{story}/issues",
                    "GET /projects/{project}/stories/{story}/work",
                    "GET /projects/{project}/work",
                    "GET /projects/{project}/work/rules",
                    "GET /projects/{project}/workflow",
                    "POST /projects/{project}/changes",
                    "POST /projects/{project}/corrections",
                    "POST /projects/{project}/corrections/preview",
                    "POST /projects/{project}/issues",
                    "POST /projects/{project}/issues/{issue}/comments",
                    "POST /projects/{project}/items",
                    "POST /projects/{project}/items/{item}/refresh",
                    "POST /projects/{project}/plans/{plan}/preview",
                    "POST /projects/{project}/query",
                    "POST /projects/{project}/query/plans",
                    "POST /projects/{project}/refresh",
                    "POST /projects/{project}/states",
                    "POST /projects/{project}/stories",
                    "POST /projects/{project}/stories/{story}/proposal",
                    "PUT /projects/{project}/fields",
                    "PUT /projects/{project}/issues/{issue}/blockedBy",
                    "PUT /projects/{project}/issues/{issue}/fields",
                    "PUT /projects/{project}/issues/{issue}/text",
                    "PUT /projects/{project}/issues/{issue}/worker",
                    "PUT /projects/{project}/stories/{story}/issues",
                    "PUT /projects/{project}/stories/{story}/priority",
                    "PUT /projects/{project}/stories/{story}/text");

    private final AgentOperations operations = AgentOperations.described();

    @Test
    void theOpenOperationsAreExactlyTheseAndEveryOneCarriesItsMark() throws Exception {
        // Harm: a mark changed or left out in the contract opens an operation of the person's to
        // every task, or closes one a task works with.
        final JsonNode description;
        try (var in =
                AgentOperationsTest.class.getResourceAsStream(
                        "/" + DescriptionController.RESOURCE)) {
            description = new ObjectMapper().readTree(in);
        }
        final List<String> open = new ArrayList<>();
        final List<String> unmarked = new ArrayList<>();
        for (final var path : description.path("paths").properties()) {
            for (final var method : path.getValue().properties()) {
                if (!method.getValue().has("operationId")) {
                    continue;
                }
                final String verb = method.getKey().toUpperCase(Locale.ROOT);
                final JsonNode mark = method.getValue().path("x-mcp");
                if (!mark.asText().equals("true") && !mark.asText().matches("false \\S.*")) {
                    unmarked.add(verb + " " + path.getKey());
                }
                if (operations.open(verb, path.getKey().replaceAll("\\{[^}]+\\}", "x"))) {
                    open.add(verb + " " + path.getKey());
                }
            }
        }
        assertThat(unmarked).as("operations without a mark or a reason").isEmpty();
        assertThat(open)
                .as("the operations open to a task")
                .containsExactlyInAnyOrderElementsOf(OPEN);
    }

    @Test
    void theOperationsMarkedForAgentsAndTheDescriptionAreOpen() {
        // Harm: a task refused an operation its tools offer cannot do its work.
        assertThat(operations.open("POST", "/projects/walk357/states")).as("moveIssues").isTrue();
        assertThat(operations.open("POST", "/projects/walk357/changes")).isTrue();
        assertThat(operations.open("POST", "/projects/walk357/issues")).as("createIssue").isTrue();
        assertThat(operations.open("GET", "/projects/walk357/issues/porelo-planner%231"))
                .as("getIssue, its id encoded")
                .isTrue();
        assertThat(operations.open("POST", "/projects/walk357/issues/porelo-planner%231/comments"))
                .isTrue();
        assertThat(operations.open("GET", "/openapi")).as("the description").isTrue();
    }

    @Test
    void everyOtherOperationIsClosed() {
        // Harm: a task that may name a repository, save the window's moves or reach the mock could
        // act as the person, or as the planner's own flow.
        assertThat(operations.open("GET", "/projects")).as("getProjects").isFalse();
        assertThat(operations.open("GET", "/plans"))
                .as("listPlans, which names no project to hold a task's certificate to")
                .isFalse();
        assertThat(operations.open("POST", "/projects/walk357/moves")).as("saveMoves").isFalse();
        assertThat(operations.open("GET", "/projects/walk357/events")).isFalse();
        assertThat(operations.open("GET", "/health")).isFalse();
        assertThat(operations.open("PUT", "/log/level")).isFalse();
        assertThat(operations.open("POST", "/mock/reset")).isFalse();
        assertThat(operations.open("DELETE", "/projects/walk357/states"))
                .as("another method")
                .isFalse();
        assertThat(operations.open("POST", "/projects/walk357/states/x"))
                .as("a longer path")
                .isFalse();
        assertThat(operations.open("POST", "/projects//states")).as("an empty segment").isFalse();
        assertThat(operations.open("POST", "/projects/a/b/states")).as("two segments").isFalse();
        assertThat(operations.open("GET", "/nothing")).as("no operation").isFalse();
    }
}
