package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** Each operation the description marks with a right is refused to a task without it. */
class MarkedOperationsTest {

    /** A sound body of each operation that takes one, so that the call reaches its judge. */
    private static final Map<String, String> BODIES =
            Map.of(
                    "answerNeedsYou",
                    "{\"answer\":\"LEAVE\",\"reason\":\"echo marker\",\"seen\":"
                            + "{\"issue\":\"1\",\"item\":\"none.0.0\"}}",
                    "reportTask",
                    "{\"finding\":\"STALLED\",\"reason\":\"echo marker\",\"seen\":\""
                            + WritePathRig.DEPUTY
                            + ".0.0\"}",
                    "changePlanInputs",
                    "{\"change\":{\"wip\":{\"count\":1}},\"reason\":\"echo marker\","
                            + "\"seen\":{\"revision\":1}}",
                    "splitStory",
                    WritePathRig.split(1, "echo marker"));

    /** An operation as the description names it. */
    private record Marked(String id, String method, String path, String right) {}

    @TempDir Path state;

    @Test
    void aTaskWithoutTheRightAnOperationIsMarkedWithIsRefusedItByName() throws Exception {
        // Harm: the contract says that a right guards an operation, and any task of the plan
        // decides in the person's place all the same.
        try (WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()))) {
            final String plan = rig.watchedPlan(1);
            final String issue = rig.issuesOf(1).getFirst();
            final String builds = rig.firstOffer(plan);
            final MockMvc served = rig.deputyOperations(new PlanCallers((project, task) -> builds));
            final List<Marked> marked = marked();
            assertThat(marked).as("the operations marked in the description").isNotEmpty();

            final SoftAssertions each = new SoftAssertions();
            for (final Marked operation : marked) {
                final var answer =
                        served.perform(
                                        MockMvcRequestBuilders.request(
                                                        HttpMethod.valueOf(operation.method()),
                                                        operation.path(),
                                                        placed(operation.path(), plan, issue))
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(BODIES.getOrDefault(operation.id(), ""))
                                                .requestAttr(
                                                        Caller.ATTRIBUTE,
                                                        new Caller(
                                                                "task:"
                                                                        + WritePathRig.PROJECT
                                                                        + ":build"))
                                                .requestAttr(
                                                        PlannerSocket.ATTRIBUTE,
                                                        PlannerSocket.TASKS))
                                .andReturn()
                                .getResponse();
                each.assertThat(answer.getStatus() + " " + answer.getContentAsString())
                        .as("%s, called by a task without %s", operation.id(), operation.right())
                        .startsWith("403 ")
                        .contains("NeedsRight", "\"right\":\"" + operation.right() + "\"");
            }
            each.assertAll();
        }
    }

    private static Object[] placed(final String path, final String plan, final String issue) {
        final List<Object> values = new ArrayList<>();
        for (final String part : path.split("/")) {
            if (part.startsWith("{")) {
                values.add(
                        switch (part) {
                            case "{project}" -> WritePathRig.PROJECT;
                            case "{plan}" -> plan;
                            case "{issue}" -> issue;
                            case "{task}" -> "build";
                            case "{story}" -> WritePathRig.story(1);
                            default -> "x";
                        });
            }
        }
        return values.toArray();
    }

    private static List<Marked> marked() throws Exception {
        final List<Marked> marked = new ArrayList<>();
        try (InputStream in =
                Objects.requireNonNull(
                        MarkedOperationsTest.class.getResourceAsStream(
                                "/" + DescriptionController.RESOURCE))) {
            for (final var path : WritePathRig.JSON.readTree(in).path("paths").properties()) {
                for (final var method : path.getValue().properties()) {
                    final JsonNode right = method.getValue().path("x-needs-right");
                    if (!right.isMissingNode()) {
                        marked.add(
                                new Marked(
                                        method.getValue().path("operationId").asString(),
                                        method.getKey().toUpperCase(Locale.ROOT),
                                        path.getKey(),
                                        right.asString()));
                    }
                }
            }
        }
        return marked;
    }
}
