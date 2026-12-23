package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;

/** What a plan's deputy did, from its own call up to what the plan answers after a restart. */
class DeputyActsHttpTest {

    private static final String DEPUTY = "task:" + WritePathRig.PROJECT + ":deputy";

    @TempDir Path state;

    @Test
    void aReportStandsInItsPlanWithWhatItFoundAndLedToAlsoAfterARestart() throws Exception {
        // Harm: a task was stopped and nobody can see later that the deputy did it, and why.
        final String plan;
        final String issue;
        final JsonNode acts;
        try (WritePathRig rig = rig()) {
            plan = rig.watchedPlan(1);
            issue = rig.issuesOf(1).getFirst();
            assertThat(acts(rig, plan)).as("before the report").isEmpty();
            final Instant before = Instant.now();
            assertThat(rig.brokenRule(rig.reports(), plan)).contains("\"STOPPED\"");

            acts = acts(rig, plan);
            assertThat(acts).hasSize(1);
            final JsonNode act = acts.get(0);
            assertThat(act.path("issue").asString()).isEqualTo(issue);
            assertThat(act.path("finding").asString()).isEqualTo("RULE_BROKEN");
            assertThat(act.path("outcome").asString()).isEqualTo("STOPPED");
            assertThat(act.has("answer")).as("a report is no answer").isFalse();
            told(act, before);
            noListNamesTheDeputy(rig, plan);
        }
        afterARestart(plan, acts);
    }

    @Test
    void anAnswerStandsInItsPlanAlsoAfterARestart() throws Exception {
        // Harm: work was done again in the person's place and the plan does not say by whom.
        final String plan;
        final JsonNode acts;
        try (WritePathRig rig = rig()) {
            plan = WritePaths.refusedPlan(rig, 1);
            rig.joinedByItsDeputy(plan);
            final MockMvc deputy = rig.reports();
            final JsonNode need =
                    call(deputy, "GET", "/projects/{project}/plans/{plan}/work", "", plan)
                            .path("needsYou")
                            .get(0);
            final String issue = need.path("issue").asString();
            final Instant before = Instant.now();
            call(
                    deputy,
                    "POST",
                    "/projects/{project}/plans/{plan}/issues/{issue}/needs-you",
                    "{\"answer\":\"RETRY_START\",\"reason\":\"echo marker\",\"seen\":"
                            + need.path("versions")
                            + "}",
                    plan,
                    issue);

            acts = acts(rig, plan);
            assertThat(acts).as("the deputy's acts after its answer").hasSize(1);
            final JsonNode act = acts.get(0);
            assertThat(act.path("issue").asString()).isEqualTo(issue);
            assertThat(act.path("answer").asString()).isEqualTo("RETRY_START");
            assertThat(act.has("finding") || act.has("outcome"))
                    .as("an answer is no report")
                    .isFalse();
            told(act, before);
            noListNamesTheDeputy(rig, plan);
        }
        afterARestart(plan, acts);
    }

    private void afterARestart(final String plan, final JsonNode acts) throws Exception {
        try (WritePathRig rig = rig()) {
            rig.givePlannable();
            assertThat(acts(rig, plan)).as("the acts after a restart").isEqualTo(acts);
            noListNamesTheDeputy(rig, plan);
        }
    }

    private static void told(final JsonNode act, final Instant before) {
        assertThat(Instant.parse(act.path("at").asString()))
                .as("the time of the act")
                .isBetween(before.minus(Duration.ofSeconds(1)), Instant.now());
    }

    private static JsonNode acts(final WritePathRig rig, final String plan) throws Exception {
        final JsonNode deputy = rig.call("GET", "/plans/{plan}", List.of(plan), "").path("deputy");
        assertThat(deputy.path("ran")).as("when the deputy ran").isNotEmpty();
        return deputy.path("acts");
    }

    private static void noListNamesTheDeputy(final WritePathRig rig, final String plan)
            throws Exception {
        final JsonNode one = rig.call("GET", "/plans", List.of(), "");
        final JsonNode all =
                call(
                        MockMvcBuilders.standaloneSetup(
                                        new PlanListController(
                                                new PlanListService(
                                                        rig.projects,
                                                        (project, since) -> List.of())))
                                .setMessageConverters(AnswerMvc.converters())
                                .build(),
                        "GET",
                        "/plans",
                        "");
        for (final JsonNode list : List.of(one, all)) {
            assertThat(list.findValuesAsString("id")).as("the list %s", list).contains(plan);
            assertThat(list.findValues("deputy")).as("the deputy in a list of plans").isEmpty();
        }
    }

    private static JsonNode call(
            final MockMvc served,
            final String method,
            final String path,
            final String body,
            final String... ids)
            throws Exception {
        final Object[] values = new Object[path.startsWith("/projects/") ? ids.length + 1 : 0];
        if (values.length > 0) {
            values[0] = WritePathRig.PROJECT;
            System.arraycopy(ids, 0, values, 1, ids.length);
        }
        final var answer =
                served.perform(
                                MockMvcRequestBuilders.request(
                                                HttpMethod.valueOf(method), path, values)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body)
                                        .requestAttr(Caller.ATTRIBUTE, new Caller(DEPUTY))
                                        .requestAttr(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS))
                        .andReturn()
                        .getResponse();
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
        return WritePathRig.JSON.readTree(answer.getContentAsString());
    }

    /** The project with a role of a plan's deputy among its work rules. */
    private WritePathRig rig() {
        final WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()));
        final Work plain = StandInBoard.rules();
        final Map<String, Role> roles = new LinkedHashMap<>(plain.roles());
        roles.put(
                "deputy",
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE)));
        rig.rules = new Work(plain.rules(), plain.faults(), roles);
        return rig;
    }
}
