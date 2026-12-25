package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** The route by which a plan's assistant changes its plan's inputs, and what the plan answers. */
class PlanAssistantInputsHttpTest {

    /** A story of several issues. */
    private static final int STORY = 2;

    @TempDir Path state;

    private WritePathRig rig;

    private MockMvc served;

    private String plan;

    private String issue;

    private String other;

    @BeforeEach
    void aRunningPlanAndItsAssistant() throws Exception {
        rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()));
        plan = rig.watchedPlan(STORY);
        rig.joinedByItsAssistant(plan);
        served = rig.reports();
        issue = rig.issuesOf(STORY).getFirst();
        other = rig.issuesOf(STORY).get(1);
    }

    @AfterEach
    void closed() {
        rig.close();
    }

    private JsonNode plan() throws Exception {
        return rig.call("GET", "/plans/{plan}", List.of(plan), "");
    }

    private long now() throws Exception {
        return plan().path("revision").asLong();
    }

    private String lane() throws Exception {
        return rig.call("GET", "/plans/{plan}?placements=true", List.of(plan), "")
                .path("placements")
                .get(0)
                .path("lane")
                .asString();
    }

    private static String body(final String change, final long seen) {
        return "{\"change\":{%s},\"reason\":\"echo marker\",\"seen\":{\"revision\":%d}}"
                .formatted(change, seen);
    }

    private static String left(final String issue, final long minutes) {
        return "\"remainingEstimate\":{\"issue\":\"%s\",\"minutes\":%d}".formatted(issue, minutes);
    }

    private static String blocker(final String issue, final String by) {
        return "\"planBlocker\":{\"issue\":\"%s\",\"blockedBy\":\"%s\"}".formatted(issue, by);
    }

    private static String subAgents(final String lane, final long count) {
        return "\"subAgents\":{\"lane\":\"%s\",\"count\":%d}".formatted(lane, count);
    }

    private static String wip(final long count) {
        return "\"wip\":{\"count\":%d}".formatted(count);
    }

    private void person(final String inputs) throws Exception {
        rig.call(
                "PATCH",
                "/plans/{plan}/inputs",
                List.of(plan),
                "{%s,\"seen\":{\"revision\":%d}}".formatted(inputs, now()));
    }

    private MockHttpServletResponse sent(
            final String to, final String body, final PlannerSocket socket) throws Exception {
        return served.perform(
                        MockMvcRequestBuilders.post(
                                        "/projects/{project}/plans/{plan}/inputs",
                                        WritePathRig.PROJECT,
                                        to)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body)
                                .requestAttr(
                                        Caller.ATTRIBUTE,
                                        new Caller("task:" + WritePathRig.PROJECT + ":assistant"))
                                .requestAttr(PlannerSocket.ATTRIBUTE, socket))
                .andReturn()
                .getResponse();
    }

    private JsonNode changed(final String change, final long seen) throws Exception {
        final MockHttpServletResponse answer = sent(plan, body(change, seen), PlannerSocket.TASKS);
        assertThat(answer.getStatus())
                .as("%s: %s", change, answer.getContentAsString())
                .isEqualTo(200);
        return WritePathRig.JSON.readTree(answer.getContentAsString());
    }

    private void refused(
            final int status, final String name, final Map<String, Object> names, final String body)
            throws Exception {
        refused(plan, status, name, names, body);
    }

    private void refused(
            final String to,
            final int status,
            final String name,
            final Map<String, Object> names,
            final String body)
            throws Exception {
        final MockHttpServletResponse answer = sent(to, body, PlannerSocket.TASKS);
        final String text = answer.getContentAsString();
        assertThat(answer.getStatus()).as("the status of %s: %s", body, text).isEqualTo(status);
        assertThat(text).as("the refusal of %s", body).contains("\"" + name + "\"");
        final JsonNode parameters = WritePathRig.JSON.readTree(text).path("parameters");
        names.forEach(
                (member, value) ->
                        assertThat(parameters.path(member).asString())
                                .as("%s of %s", member, text)
                                .isEqualTo(value.toString()));
    }

    @Test
    void theAssistantsChangesAreAnsweredWithThePlacementsAndStandInThePlan() throws Exception {
        // Harm: the assistant cannot see what it set, or takes it for the tracker's.
        final String lane = lane();
        person("\"subAgents\":{\"%s\":2},\"wip\":3".formatted(lane));

        final JsonNode answer = changed(left(issue, 7), now());
        changed(blocker(other, issue), now());
        changed(subAgents(lane, 1), now());
        changed(wip(2), now());

        assertThat(answer.path("placements")).as("the placements answered").isNotEmpty();
        final JsonNode inputs = plan().path("inputs");
        assertThat(inputs.path("wip").asInt()).as("the WIP limit in force").isEqualTo(2);
        assertThat(inputs.path("subAgents").path(lane).asInt()).as("the lane's").isEqualTo(1);
        final JsonNode left = inputs.path("remainingEstimates").path(issue);
        assertThat(left.path("minutes").asInt()).as("what is left").isEqualTo(7);
        assertThat(left.path("at").asString()).as("since when").isNotBlank();
        assertThat(inputs.path("blockers").path(other).get(0).asString())
                .as("the plan's own blocker")
                .isEqualTo(issue);
        changed("\"wip\":{}", now());
        assertThat(plan().path("inputs").path("wip").asInt()).as("the person's again").isEqualTo(3);
    }

    @Test
    void aListOfPlansAndAnEndedPlanNameNoInputs() throws Exception {
        // Harm: a reader takes the inputs of a plan that is over for those in force.
        assertThat(plan().has("inputs")).as("a running plan read alone").isTrue();
        assertThat(rig.call("GET", "/plans", List.of(), "").findValues("inputs"))
                .as("the list")
                .isEmpty();

        rig.call(
                "POST",
                "/plans/{plan}/end",
                List.of(plan),
                "{\"seen\":{\"revision\":%d}}".formatted(now()));

        assertThat(plan().has("inputs")).as("an ended plan").isFalse();
        refused(409, "PlanNotRunning", Map.of("plan", plan, "state", "ENDED"), body(wip(1), now()));
    }

    @Test
    void theSameCallAnswersTheRevisionOfTheFirst() throws Exception {
        // Harm: a call sent again after a lost answer changes the plan twice.
        final long seen = now();
        final long first = changed(wip(2), seen).path("revision").asLong();
        final long stands = now();

        assertThat(changed(wip(2), seen).path("revision").asLong())
                .as("the revision answered again")
                .isEqualTo(first);

        assertThat(now()).as("the plan's revision").isEqualTo(stands);
    }

    @Test
    void thePersonsSocketAnswersNotFoundWithAnEmptyBody() throws Exception {
        // Harm: the person's window sets inputs as an assistant, whose bounds are the person's.
        final long before = now();

        final MockHttpServletResponse answer =
                sent(plan, body(wip(1), before), PlannerSocket.PLANNER);

        assertThat(answer.getStatus()).as("the status").isEqualTo(404);
        assertThat(answer.getContentAsString()).as("the body").isEmpty();
        assertThat(now()).as("the plan's revision").isEqualTo(before);
    }

    @Test
    void eachRefusalNamesWhatTheAssistantCanActOn() throws Exception {
        // Harm: the assistant cannot tell a wrong call from one it may send again.
        final String lane = lane();
        final String foreign = rig.issuesOf(1).getFirst();
        final Map<String, Object> project = Map.of("project", WritePathRig.PROJECT);
        refused("plan-0", 404, "NotThisPlan", Map.of("plan", "plan-0"), body(wip(4), 1));
        refused(400, "InvalidInput", project, body(wip(4), now() + 1));
        refused(400, "InvalidInput", project, body(subAgents(lane, 5), now()));
        refused(400, "InvalidInput", project, body(left("no id", 5), now()));
        refused(
                409,
                "BoundReached",
                Map.of("lane", lane, "most", 0),
                body(subAgents(lane, 1), now()));
        refused(
                400,
                "InvalidInput",
                Map.of("project", WritePathRig.PROJECT, "lane", "nobody"),
                body(subAgents("nobody", 1), now()));
        refused(
                409,
                "NotInPlan",
                Map.of("plan", plan, "issue", foreign),
                body(left(foreign, 1), now()));
        refused(
                400,
                "InvalidInput",
                Map.of("project", WritePathRig.PROJECT, "issue", issue),
                body(blocker(issue, issue), now()));
        final long seen = now();
        person("\"wip\":3");
        refused(409, "PlanChanged", project, body(wip(4), seen));
        refused(409, "BoundReached", Map.of("most", 3), body(wip(4), now()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "\"wip\":{},\"subAgents\":{\"lane\":\"a\",\"count\":1}",
                "\"wip\":{\"count\":\"2\"}",
                "\"wip\":{\"count\":null}",
                "\"wip\":{\"most\":2}",
                "\"end\":{}"
            })
    void aBodyThatNamesNotOneChangeInItsShapeIsRefused(final String change) throws Exception {
        // Harm: a mistyped member lifts a limit nobody meant to lift.
        refused(400, "InvalidSettings", Map.of(), body(change, 1));
    }
}
