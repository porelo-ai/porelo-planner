package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRole;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** What one plan's issues ask, as served to the person and to the plan's deputy. */
class PlanWorkServiceTest {

    private static final PlanCallers NOBODY = new PlanCallers((project, task) -> null);

    private static final Caller TASK = new Caller("task:" + WritePathRig.PROJECT + ":deputy");

    @TempDir Path state;

    @Test
    void eachPlanTellsItsOwnItemsAloneWithTheVersionsAnAnswerIsTakenOn() throws Exception {
        // Harm: the deputy of one plan decides in another, or for work the person ordered
        // without a plan; or it is told versions no answer is taken on.
        try (WritePathRig rig = rig()) {
            final String first = WritePaths.refusedPlan(rig, 1);
            final String second = WritePaths.refusedPlan(rig, 4);
            final String offer = WritePaths.ordered(rig, "Building", 3);
            rig.work()
                    .report(
                            "task-alone",
                            Report.refused(
                                    offer,
                                    "workstation",
                                    new StartRefusal(
                                            "ProviderUnreachable", Map.of(), "No answer.")));
            final Set<String> alone = Set.copyOf(rig.issuesOf(3));
            assertThat(asking(rig.call("GET", "/work", List.of(), "")))
                    .as("what the project's work asks")
                    .containsAll(alone);

            for (final Map.Entry<String, Integer> each : Map.of(first, 1, second, 2).entrySet()) {
                final JsonNode work = get(rig, each.getKey(), decided(false));
                assertThat(asking(work))
                        .as("the issues of plan %s that ask", each.getKey())
                        .containsExactlyInAnyOrderElementsOf(rig.issuesOf(each.getValue()));
                assertThat(work.path("runs"))
                        .isNotEmpty()
                        .allSatisfy(
                                run ->
                                        assertThat(run.path("plan").asString())
                                                .isEqualTo(each.getKey()));
                assertThat(work.path("needsYou"))
                        .allSatisfy(
                                need -> {
                                    assertThat(need.path("reason").asString())
                                            .isEqualTo("START_REFUSED");
                                    assertThat(words(need.path("deputyAnswers")))
                                            .containsExactlyInAnyOrder("RETRY_START", "LEAVE");
                                });
            }

            final JsonNode need = get(rig, first, decided(false)).path("needsYou").get(0);
            final MockHttpServletResponse answered = answer(rig, first, need, "RETRY_START");
            assertThat(answered.getStatus()).as(answered.getContentAsString()).isEqualTo(200);
            final JsonNode given = WritePathRig.JSON.readTree(answered.getContentAsString());
            assertThat(given.path("issue")).isEqualTo(need.path("issue"));
            assertThat(given.path("answer").asString()).isEqualTo("RETRY_START");
            final JsonNode after = get(rig, first, decided(false));
            assertThat(given.path("revision").asLong())
                    .isPositive()
                    .isEqualTo(after.path("revision").asLong());
            assertThat(asking(after)).doesNotContain(need.path("issue").asString());
        }
    }

    @Test
    void aPlanHeldOrNotYetPassedOverNamesNoAnswerAndAnEndedOneNoWork() throws Exception {
        // Harm: a deputy is told to go on in a plan the person holds or that is over.
        try (WritePathRig rig = rig()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            for (final PlacedOffers.@Nullable Decision at :
                    new PlacedOffers.@Nullable Decision[] {decided(true), null}) {
                assertThat(get(rig, plan, at).path("needsYou"))
                        .as("the items with the decision %s", at)
                        .isNotEmpty()
                        .allSatisfy(need -> assertThat(need.path("deputyAnswers")).isEmpty());
            }

            final Plans plans =
                    rig.work().allPlans().stream()
                            .filter(each -> each.id().equals(plan))
                            .findFirst()
                            .orElseThrow();
            plans.end(java.util.Objects.requireNonNull(plans.plan()).revision(), "example");
            final JsonNode ended = get(rig, plan, decided(false));
            assertThat(ended.path("runs")).isEmpty();
            assertThat(ended.path("needsYou")).isEmpty();
            assertThat(ended.path("revision").asLong()).isPositive();
        }
    }

    @Test
    void whoMayNotDecideIsToldNothingOfThePlan() throws Exception {
        // Harm: a task that builds one issue reads what the deputy decides, or decides itself.
        try (WritePathRig rig = rig()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            final JsonNode need = get(rig, plan, decided(false)).path("needsYou").get(0);
            assertThat(answer(rig, plan, need, "RETRY_START").getStatus()).isEqualTo(200);
            final String builds = offered(rig, plan).getFirst().id();
            final String other = WritePaths.refusedPlan(rig, 4);

            final PlanCallers builder = new PlanCallers((project, task) -> builds);
            refused(rig, builder, plan, 403, "NeedsRight");
            refused(rig, builder, other, 404, "NotThisPlan");
            refused(rig, NOBODY, plan, 404, "NotThisPlan");
            refused(
                    rig,
                    new PlanCallers(
                            (project, task) -> {
                                throw new TaskRecords.Unanswered("echo marker");
                            }),
                    plan,
                    503,
                    "TasksUnreadable");
        }
    }

    @Test
    void whileTheBoardLoadsTheReadSaysSo() throws Exception {
        // Harm: after a restart a deputy reads that nothing asks, while nothing is known yet.
        try (WritePathRig rig = rig()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            rig.atCall =
                    method -> {
                        if (method.equals("board")
                                && PlanningStore.BOARD_WAIT.isBound()
                                && PlanningStore.BOARD_WAIT.get() == PlanningStore.BoardWait.READ) {
                            throw new StoreException.Loading(
                                    "example-project",
                                    new ReadProgress(
                                            java.time.Instant.EPOCH, 3, 9, null, "GitHub"));
                        }
                    };
            final MockHttpServletResponse told =
                    send(rig, NOBODY, decided(false), "GET", plan, "/work", "", Caller.WINDOW);
            assertThat(told.getStatus()).isEqualTo(503);
            assertThat(told.getContentAsString()).contains("BoardLoading");
            assertThat(told.getHeader("Retry-After")).isNotNull();
        }
    }

    @Test
    void whatTheDeputyGaveCountsOnAfterTheRecordIsReadAnew() throws Exception {
        // Harm: with every restart of the planner the deputy may try the same start again.
        final Role role =
                new Role(
                        "deputy",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.REPORT, Role.Right.DECIDE));
        final String plan;
        try (WritePathRig rig = rig()) {
            plan = WritePaths.refusedPlan(rig, 1);
            final String issue = rig.issuesOf(1).getFirst();
            gives(rig, plan, issue, role);
            for (final Offer offer : offered(rig, plan)) {
                rig.work()
                        .report(
                                "task-again",
                                Report.refused(
                                        offer.id(),
                                        "workstation",
                                        new StartRefusal(
                                                "ProviderUnreachable", Map.of(), "No answer.")));
            }
            assertThat(WritePaths.asks(rig, plan, issue)).as("it asks again").isTrue();
        }
        try (WritePathRig rig = rig()) {
            rig.givePlannable();
            final String issue = rig.issuesOf(1).getFirst();
            assertThat(WritePaths.asks(rig, plan, issue)).as("it still asks").isTrue();

            final JsonNode need = get(rig, plan, decided(false)).path("needsYou").get(0);
            assertThat(words(need.path("deputyAnswers"))).containsExactly("LEAVE");
            assertThatThrownBy(() -> gives(rig, plan, issue, role))
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refused -> assertThat(refused.name()).isEqualTo("DeputyLimit"));
        }
    }

    private static void gives(
            final WritePathRig rig, final String plan, final String issue, final Role role) {
        rig.work()
                .deputy()
                .answer(
                        WritePathRig.PROJECT,
                        plan,
                        issue,
                        WritePaths.retry(rig, plan, issue),
                        work ->
                                new TaskRole(
                                        "00000000-0000-4000-8000-000000000009",
                                        role,
                                        "00000000-0000-4000-8000-000000000008",
                                        plan),
                        DeputyAnswers.Hold.GOES_ON);
    }

    private WritePathRig rig() throws Exception {
        final WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()));
        // Before the board is read for the plans: a plan's release needs every estimate.
        List.of(1, 2)
                .forEach(story -> rig.issuesOf(story).forEach(id -> rig.tracker.estimated(id, 30)));
        return rig;
    }

    private static List<Offer> offered(final WritePathRig rig, final String plan) {
        final List<Offer> offered = new ArrayList<>();
        for (final Run run : rig.work().snapshot().runs().values()) {
            if (plan.equals(run.plan())) {
                run.offers().stream()
                        .filter(offer -> offer.status().equals("OFFERED"))
                        .forEach(offered::add);
            }
        }
        return offered;
    }

    private static PlacedOffers.Decision decided(final boolean held) {
        return new PlacedOffers.Decision(
                List.of(),
                List.of(),
                List.of(),
                new PlanHolds.Reasons(List.of(), held),
                null,
                false,
                Set.of(),
                Map.of(),
                Set.of());
    }

    private static List<String> asking(final JsonNode work) {
        final List<String> issues = new ArrayList<>();
        work.path("needsYou").forEach(need -> issues.add(need.path("issue").asString()));
        return issues;
    }

    private static List<String> words(final JsonNode words) {
        final List<String> all = new ArrayList<>();
        words.forEach(word -> all.add(word.asString()));
        assertThat(all)
                .allSatisfy(word -> assertThat(DeputyAnswer.valueOf(word).name()).isEqualTo(word));
        return all;
    }

    private static JsonNode get(
            final WritePathRig rig, final String plan, final PlacedOffers.@Nullable Decision placed)
            throws Exception {
        final MockHttpServletResponse answer =
                send(rig, NOBODY, placed, "GET", plan, "/work", "", Caller.WINDOW);
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
        return WritePathRig.JSON.readTree(answer.getContentAsString());
    }

    private static MockHttpServletResponse answer(
            final WritePathRig rig, final String plan, final JsonNode need, final String word)
            throws Exception {
        final String body =
                WritePathRig.JSON
                        .createObjectNode()
                        .put("answer", word)
                        .put("reason", "The provider answers again.")
                        .set("seen", need.path("versions"))
                        .toString();
        return send(
                rig,
                NOBODY,
                decided(false),
                "POST",
                plan,
                "/issues/" + need.path("issue").asString().replace("#", "%23") + "/needs-you",
                body,
                Caller.WINDOW);
    }

    private static void refused(
            final WritePathRig rig,
            final PlanCallers callers,
            final String plan,
            final int status,
            final String name)
            throws Exception {
        final MockHttpServletResponse answer =
                send(rig, callers, decided(false), "GET", plan, "/work", "", TASK);
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(status);
        assertThat(answer.getContentAsString()).contains(name).doesNotContain("needsYou");

        final MockHttpServletResponse decides =
                send(
                        rig,
                        callers,
                        decided(false),
                        "POST",
                        plan,
                        "/issues/" + rig.issuesOf(1).getFirst().replace("#", "%23") + "/needs-you",
                        "{\"answer\":\"LEAVE\",\"reason\":\"Later.\",\"seen\":{\"issue\":\"1\","
                                + "\"item\":\"1\"}}",
                        TASK);
        assertThat(decides.getStatus()).as(decides.getContentAsString()).isEqualTo(status);
        assertThat(decides.getContentAsString()).contains(name);
    }

    private static MockHttpServletResponse send(
            final WritePathRig rig,
            final PlanCallers callers,
            final PlacedOffers.@Nullable Decision placed,
            final String method,
            final String plan,
            final String path,
            final String body,
            final Caller caller)
            throws Exception {
        return rig.planAnswers(callers, project -> placed)
                .perform(
                        MockMvcRequestBuilders.request(
                                        HttpMethod.valueOf(method),
                                        java.net.URI.create(
                                                "/projects/"
                                                        + WritePathRig.PROJECT
                                                        + "/plans/"
                                                        + plan
                                                        + path))
                                .contentType(MediaType.APPLICATION_JSON)
                                .requestAttr(Caller.ATTRIBUTE, caller)
                                .content(body))
                .andReturn()
                .getResponse();
    }
}
