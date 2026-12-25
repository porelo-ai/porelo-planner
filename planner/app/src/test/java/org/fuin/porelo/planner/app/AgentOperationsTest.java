package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.junit.jupiter.api.Test;

/** The operations a task may call, read from the description the planner was built with. */
class AgentOperationsTest {

    /** Every operation a task may call. */
    private static final List<String> OPEN =
            List.of(
                    "DELETE /projects/{project}/items/{item}/attachments/{attachment}",
                    "GET /openapi",
                    "GET /projects/{project}/analyses/{analysis}",
                    "GET /projects/{project}/breaches",
                    "GET /projects/{project}/issues",
                    "GET /projects/{project}/issues/{issue}",
                    "GET /projects/{project}/issues/{issue}/parts",
                    "GET /projects/{project}/issues/{issue}/work",
                    "GET /projects/{project}/items/{item}/attachments/{attachment}",
                    "GET /projects/{project}/outline",
                    "GET /projects/{project}/plans",
                    "GET /projects/{project}/plans/{plan}",
                    "GET /projects/{project}/plans/{plan}/draft",
                    "GET /projects/{project}/plans/{plan}/events",
                    "GET /projects/{project}/plans/{plan}/report",
                    "GET /projects/{project}/plans/{plan}/variants",
                    "GET /projects/{project}/plans/{plan}/watch",
                    "GET /projects/{project}/plans/{plan}/work",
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
                    "POST /projects/{project}/plans/{plan}/inputs",
                    "POST /projects/{project}/plans/{plan}/issues/{issue}/needs-you",
                    "POST /projects/{project}/plans/{plan}/preview",
                    "POST /projects/{project}/plans/{plan}/stories/{story}/split",
                    "POST /projects/{project}/plans/{plan}/tasks/{task}/report",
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
        final JsonNode description = description();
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
                if (open(verb, path.getKey().replaceAll("\\{[^}]+\\}", "x"))) {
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
        assertThat(open("POST", "/projects/walk357/states")).as("moveIssues").isTrue();
        assertThat(open("POST", "/projects/walk357/changes")).isTrue();
        assertThat(open("POST", "/projects/walk357/issues")).as("createIssue").isTrue();
        assertThat(open("GET", "/projects/walk357/issues/porelo-planner%231"))
                .as("getIssue, its id encoded")
                .isTrue();
        assertThat(open("POST", "/projects/walk357/issues/porelo-planner%231/comments")).isTrue();
        assertThat(open("GET", "/openapi")).as("the description").isTrue();
    }

    @Test
    void everyOtherOperationIsClosed() {
        // Harm: a task that may name a repository, save the window's moves or reach the mock could
        // act as the person, or as the planner's own flow.
        assertThat(open("GET", "/projects")).as("getProjects").isFalse();
        assertThat(open("GET", "/plans"))
                .as("listPlans, which names no project to hold a task's certificate to")
                .isFalse();
        assertThat(open("POST", "/projects/walk357/moves")).as("saveMoves").isFalse();
        assertThat(open("GET", "/projects/walk357/events")).isFalse();
        assertThat(open("GET", "/health")).isFalse();
        assertThat(open("PUT", "/log/level")).isFalse();
        assertThat(open("POST", "/mock/reset")).isFalse();
        assertThat(open("DELETE", "/projects/walk357/states")).as("another method").isFalse();
        assertThat(open("POST", "/projects/walk357/states/x")).as("a longer path").isFalse();
        assertThat(open("POST", "/projects//states")).as("an empty segment").isFalse();
        assertThat(open("POST", "/projects/a/b/states")).as("two segments").isFalse();
        assertThat(open("GET", "/nothing")).as("no operation").isFalse();
    }

    @Test
    void anOperationIsNamedWithItsAccessAndTheDescriptionIsNone() {
        // Harm: Porelo judges a write as a read, so a task granted reading alone changes the board.
        assertThat(operations.named("GET", "/projects/walk357/stories/ST1"))
                .isEqualTo(new AgentOperation("getStory", ToolAccess.READ));
        assertThat(operations.named("PUT", "/projects/walk357/issues/a%231/fields"))
                .isEqualTo(new AgentOperation("setIssueFields", ToolAccess.WRITE));
        assertThat(operations.named("POST", "/projects/walk357/query"))
                .as("a question that is sent as a POST")
                .isEqualTo(new AgentOperation("queryTracker", ToolAccess.READ));
        assertThat(operations.named("GET", "/openapi")).isEqualTo(AgentOperation.DESCRIPTION);
    }

    @Test
    void aPathOfTwoOperationsIsNamedByTheOneThatIsServed() {
        // Harm: a task granted getStory alone reads what another operation answers.
        assertThat(operations.named("GET", "/projects/walk357/stories/finished"))
                .isEqualTo(new AgentOperation("listFinishedStories", ToolAccess.READ));
        for (final String spelled :
                List.of(
                        "/projects/walk357/stories/%66inished",
                        "/projects/walk357/%73tories/ST1",
                        "/projects/walk357/stories/..",
                        "/projects/walk357/stories/%2e%2E",
                        "/projects/walk357/stories/a%2Fb",
                        "/projects/walk357/stories/a%5Cb",
                        "/projects/walk357/stories/a%00",
                        "/projects/walk357/stories/finished;x",
                        "/projects/walk357/stories/finished;x=1",
                        "/projects/walk357;x/stories/finished",
                        "/projects/walk357/stories/finished/",
                        "/projects/walk357/stories/ST1/",
                        "/projects/walk357/stories/%zz")) {
            assertThat(operations.named("GET", spelled)).as("the path %s", spelled).isNull();
        }
    }

    @Test
    void anOperationWithoutOneAccessIsClosed() throws Exception {
        // Harm: an operation the contract forgot to mark is asked of Porelo as less than it does.
        final AgentOperations marked =
                AgentOperations.of(
                        new ObjectMapper()
                                .readTree(
                                        """
                                        {"paths": {
                                          "/projects/{project}/a": {"get":
                                            {"operationId": "a", "x-mcp": true}},
                                          "/projects/{project}/b": {"get":
                                            {"operationId": "b", "x-mcp": true, "x-mcp-access": "all"}},
                                          "/projects/{project}/c": {"get":
                                            {"x-mcp": true, "x-mcp-access": "read"}},
                                          "/projects/{project}/d": {"get":
                                            {"operationId": "d", "x-mcp": true, "x-mcp-access": "read"}},
                                          "/projects/{project}/{any}": {"get":
                                            {"operationId": "e", "x-mcp": true, "x-mcp-access": "read"}},
                                          "/projects/{project}/f": {"get":
                                            {"operationId": "f", "x-mcp": "false for the person"}}}}
                                        """));
        for (final String closed : List.of("a", "b", "c", "f")) {
            assertThat(marked.named("GET", "/projects/p/" + closed))
                    .as("%s, also where another operation's path fits", closed)
                    .isNull();
        }
        assertThat(marked.named("GET", "/projects/p/d"))
                .isEqualTo(new AgentOperation("d", ToolAccess.READ));
    }

    @Test
    void anOperationMarkedForNoTaskIsClosedWhateverTheMarkSaysAndABinaryOneWithoutItStaysOpen()
            throws Exception {
        // Harm: a task sends files out of its workspace without a permission for it, or an
        // operation is closed to it for the form of its body alone.
        final AgentOperations marked =
                AgentOperations.of(
                        new ObjectMapper()
                                .readTree(
                                        """
                                        {"paths": {
                                          "/projects/{project}/{any}": {"post":
                                            {"operationId": "a", "x-mcp": true, "x-mcp-access": "write",
                                             "x-porelo-task": "false it sends a file out"}},
                                          "/projects/{project}/b": {"post":
                                            {"operationId": "b", "x-mcp": true, "x-mcp-access": "write",
                                             "x-porelo-task": true}},
                                          "/projects/{project}/c": {"post":
                                            {"operationId": "c", "x-mcp": true, "x-mcp-access": "write",
                                             "x-porelo-task": null}},
                                          "/projects/{project}/d": {"post":
                                            {"operationId": "d", "x-mcp": true, "x-mcp-access": "write",
                                             "requestBody": {"content":
                                               {"application/octet-stream": {}}}}}}}
                                        """));
        for (final String closed : List.of("x", "b", "c")) {
            assertThat(marked.named("POST", "/projects/p/" + closed))
                    .as("the marked operation %s", closed)
                    .isNull();
        }
        assertThat(marked.named("POST", "/projects/p/d"))
                .as("a binary operation without the mark")
                .isEqualTo(new AgentOperation("d", ToolAccess.WRITE));
        assertThat(marked.attaches("POST", "/projects/p/d")).as("the binary one").isTrue();
        assertThat(marked.attaches("POST", "/projects/p/x")).as("one of another body").isFalse();
        assertThat(marked.attaches("GET", "/projects/p/d")).as("another method").isFalse();
    }

    @Test
    void everyMarkedOperationHasOneAccessAndNoGetWrites() throws Exception {
        // Harm: a grant of reading that covers a write, or a read no grant of reading covers.
        int marked = 0;
        for (final var path : description().path("paths").properties()) {
            for (final var method : path.getValue().properties()) {
                final JsonNode operation = method.getValue();
                if (!operation.path("x-mcp").asText().equals("true")) {
                    continue;
                }
                marked++;
                assertThat(operation.path("x-mcp-access").asText())
                        .as("the access of %s", operation.path("operationId").asText())
                        .isIn(
                                method.getKey().equals("get")
                                        ? List.of("read")
                                        : List.of("read", "write"));
            }
        }
        assertThat(marked).as("the operations marked").isPositive();
    }

    private boolean open(final String method, final String path) {
        return operations.named(method, path) != null;
    }

    private static JsonNode description() throws java.io.IOException {
        try (var in =
                AgentOperationsTest.class.getResourceAsStream(
                        "/" + DescriptionController.RESOURCE)) {
            return new ObjectMapper().readTree(in);
        }
    }

    @Test
    void theRightAnOperationNeedsIsReadFromItsDescription() throws Exception {
        // Harm: a write that needs no right of the plan's assistant is open to it, unseen.
        final List<String> wrong = new ArrayList<>();
        for (final var path : description().path("paths").properties()) {
            for (final var method : path.getValue().properties()) {
                final AgentOperation open =
                        operations.named(
                                method.getKey().toUpperCase(Locale.ROOT),
                                path.getKey().replaceAll("\\{[^}]+\\}", "x"));
                final String needed = method.getValue().path("x-needs-right").asText();
                if (open != null && !needed.equals(open.right() == null ? "" : open.right())) {
                    wrong.add(path.getKey() + " " + method.getKey());
                }
            }
        }
        assertThat(wrong).as("operations with another right than described").isEmpty();
        assertThat(operations.open())
                .as("one that needs a right")
                .contains(new AgentOperation("answerNeedsYou", ToolAccess.WRITE, "decide"));
    }
}
