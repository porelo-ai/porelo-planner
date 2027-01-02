package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;

/** What a plan's deputy did, from its own call up to what the plan answers after a restart. */
class DeputyActsHttpTest {

    private static final String DEPUTY = "task:" + WritePathRig.PROJECT + ":deputy";

    /** The deputy as an event names it: by its role and the key of its Start. */
    private static final Maker BY_DEPUTY = Maker.task("deputy", WritePathRig.DEPUTY);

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

    @Test
    void theFirstReadOfTheWatchKeepsThePlansEventsAndTheyAreThePlannersOwn() throws Exception {
        // Harm: the deputy's sign of life loses what the plan's log should tell of that write, or
        // the log names the deputy for what the planner decided.
        try (WritePathRig rig = rig()) {
            final String plan = rig.watchedPlan(1);
            final List<PlanEvent> made =
                    madeBy(
                            rig,
                            plan,
                            deputy ->
                                    call(
                                            deputy,
                                            "GET",
                                            "/projects/{project}/plans/{plan}/watch",
                                            "",
                                            plan));
            assertThat(made).as("the group at work is placed anew").isNotEmpty();
            assertThat(made).extracting(PlanEvent::kind).containsOnly(EventKind.PLACED);
            assertThat(made).extracting(PlanEvent::maker).containsOnly(Maker.PLANNER);
        }
    }

    @Test
    void anAnswerKeepsThePlansEventsAndIsTheDeputys() throws Exception {
        // Harm: the plan does not tell that work is done again, or tells it as someone else's.
        try (WritePathRig rig = rig()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            rig.joinedByItsDeputy(plan);
            final List<PlanEvent> made =
                    madeBy(
                            rig,
                            plan,
                            deputy -> {
                                final JsonNode need =
                                        call(
                                                        deputy,
                                                        "GET",
                                                        "/projects/{project}/plans/{plan}/work",
                                                        "",
                                                        plan)
                                                .path("needsYou")
                                                .get(0);
                                call(
                                        deputy,
                                        "POST",
                                        "/projects/{project}/plans/{plan}/issues/{issue}/needs-you",
                                        "{\"answer\":\"RETRY_START\",\"reason\":\"echo marker\","
                                                + "\"seen\":"
                                                + need.path("versions")
                                                + "}",
                                        plan,
                                        need.path("issue").asString());
                            });
            assertThat(made)
                    .filteredOn(event -> event.kind() == EventKind.ATTENTION_ANSWERED)
                    .extracting(PlanEvent::maker)
                    .containsExactly(BY_DEPUTY);
        }
    }

    @Test
    void aReportThatStopsATaskKeepsThePlansEventsAndIsTheDeputys() throws Exception {
        // Harm: a task is stopped and the plan does not tell it, or not who had it stopped.
        try (WritePathRig rig = rig()) {
            final String plan = rig.watchedPlan(1);
            final List<PlanEvent> made =
                    madeBy(
                            rig,
                            plan,
                            deputy ->
                                    assertThat(rig.brokenRule(deputy, plan))
                                            .contains("\"STOPPED\""));
            assertThat(made)
                    .filteredOn(event -> event.kind() == EventKind.TASK_STOPPED)
                    .extracting(PlanEvent::maker)
                    .containsExactly(BY_DEPUTY);
        }
    }

    @Test
    void aWriteOfARunInADeputysCallIsTheDeputysAndATaskOfNeitherStaysWithoutAMaker()
            throws Exception {
        // Harm: a deputy's write loses its events, also while it is being stopped, or a task the
        // planner did not start is told as the deputy.
        try (WritePathRig rig = rig()) {
            final String plan = rig.watchedPlan(1);
            final Snapshot work = rig.work().snapshot();
            assertThat(makerOf(work, WritePathRig.DEPUTY)).isEqualTo(BY_DEPUTY);
            final PlanDeputy stopping =
                    Objects.requireNonNull(work.deputies().get(plan))
                            .stopping(PlanDeputy.Why.SILENT, Instant.now());
            assertThat(makerOf(work.withDeputies(Map.of(plan, stopping)), WritePathRig.DEPUTY))
                    .as("while it is being stopped")
                    .isEqualTo(BY_DEPUTY);
            final PlanDeputy.Current helper =
                    new PlanDeputy.Current(
                            "assistant.key",
                            new org.fuin.porelo.planner.core.Role(
                                    "assistant",
                                    org.fuin.porelo.planner.core.Role.End.HANDS_BACK_RESULT,
                                    org.fuin.porelo.planner.core.Role.Workspace.NONE,
                                    false,
                                    true,
                                    java.util.List.of(
                                            org.fuin.porelo.planner.core.Role.Right.PLAN)),
                            Instant.now());
            assertThat(
                            makerOf(
                                    work.withAssistants(
                                            Map.of(plan, PlanDeputy.NONE.ordered(helper))),
                                    helper.key()))
                    .as("the plan's assistant")
                    .isEqualTo(Maker.task("assistant", helper.key()));
            for (final String key : new String[] {"echo-marker", null}) {
                assertThatThrownBy(() -> makerOf(work, key))
                        .as("a task listed under the key %s", key)
                        .isInstanceOf(PlanMakers.Unattributed.class);
            }
        }
    }

    /** The maker of a write to the first story's run in a call of the task "deputy". */
    private static Maker makerOf(final Snapshot work, final @Nullable String key) {
        final Caller caller = new Caller(DEPUTY);
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(Caller.ATTRIBUTE, caller);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            new PlanCallers((project, task) -> key).read(WritePathRig.PROJECT, caller);
            return new CallerMakers().maker(work, WritePathRig.story(1));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    /** What a deputy does over the tasks' socket. */
    private interface Calls {
        void of(MockMvc deputy) throws Exception;
    }

    /**
     * The events a plan's log gained by calls of its deputy, each noted as its sign of life as the
     * planner wires it; no write may have lost its events.
     */
    private static List<PlanEvent> madeBy(
            final WritePathRig rig, final String plan, final Calls calls) throws Exception {
        final int before = events(rig, plan).size();
        final Clock clock = Clock.systemUTC();
        final Logger log = (Logger) LoggerFactory.getLogger(Projects.class);
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try (PlanDeputyService deputies =
                new PlanDeputyService(
                        rig.projects,
                        () ->
                                new PlanDeputies.Porelo(
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        (project, key) -> null,
                                        null,
                                        null),
                        Set::of,
                        project -> {},
                        () -> {},
                        project -> null,
                        new LiveDeputy(new ObservedTime(clock), clock),
                        Duration.ZERO,
                        clock)) {
            calls.of(
                    rig.deputyOperations(
                            new PlanCallers(
                                    (project, task) -> WritePathRig.DEPUTY, deputies::called)));
        } finally {
            log.detachAppender(lines);
        }
        assertThat(lines.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .as("what the log says of lost events")
                .noneMatch(line -> line.contains("is not written"));
        final List<PlanEvent> after = events(rig, plan);
        return after.subList(before, after.size());
    }

    private static List<PlanEvent> events(final WritePathRig rig, final String plan) {
        return rig.work().allPlans().stream()
                .filter(each -> each.id().equals(plan))
                .findFirst()
                .orElseThrow()
                .kept();
    }

    @Test
    void anAnswerAfterTheSwitchOffIsRefusedAndChangesNothingWhileOneBeforeStands()
            throws Exception {
        // Harm: a deputy the person switched off still decides in their place.
        try (WritePathRig rig = rig()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            rig.joinedByItsDeputy(plan);
            final MockMvc deputy = rig.reports();
            final JsonNode needs =
                    call(deputy, "GET", "/projects/{project}/plans/{plan}/work", "", plan)
                            .path("needsYou");
            final String path = "/projects/{project}/plans/{plan}/issues/{issue}/needs-you";
            final String issue = needs.get(0).path("issue").asString();
            final String body =
                    "{\"answer\":\"RETRY_START\",\"reason\":\"echo marker\",\"seen\":"
                            + needs.get(0).path("versions")
                            + "}";
            call(deputy, "POST", path, body, plan, issue);
            assertThat(acts(rig, plan)).as("the answer before").hasSize(1);

            final JsonNode off =
                    rig.call("PUT", "/plans/{plan}/deputy", List.of(plan), "{\"on\":false}");
            assertThat(off.path("deputy").path("state").asString()).isEqualTo("OFF");
            assertThat(off.path("deputy").path("switches").findValuesAsString("on"))
                    .as("the switches the plan's answer names, the one of the setup first")
                    .containsExactly("true", "false");
            final Snapshot before = rig.work().snapshot();
            final int events = events(rig, plan).size();
            final var refused = answered(deputy, "POST", path, body, plan, issue);
            assertThat(refused.getStatus()).isEqualTo(404);
            assertThat(refused.getContentAsString()).contains("NotThisPlan");
            assertThat(
                            answered(
                                            deputy,
                                            "GET",
                                            "/projects/{project}/plans/{plan}/work",
                                            "",
                                            plan)
                                    .getContentAsString())
                    .as("the plan's work")
                    .contains("NotThisPlan");
            assertThat(rig.work().snapshot()).as("the record").isEqualTo(before);
            assertThat(events(rig, plan)).as("the log").hasSize(events);
            assertThat(acts(rig, plan)).as("the answer before stands").hasSize(1);

            rig.call("PUT", "/plans/{plan}/deputy", List.of(plan), "{\"on\":false}");
            assertThat(events(rig, plan)).as("the same value writes no event").hasSize(events);
        }
    }

    @Test
    void theFirstCallOfADeputyIsAnsweredAndToldAtOnceWithNoLookInBetween() throws Exception {
        // Harm: the window says that the deputy is starting beside one that already decides.
        try (WritePathRig rig = rig()) {
            final String plan = rig.watchedPlan(1);
            rig.records
                    .open(WritePathRig.PROJECT, StandInBoard.CLONE, "another")
                    .locked(
                            session -> {
                                final Snapshot read = session.read();
                                final PlanDeputy.Current runs =
                                        Objects.requireNonNull(
                                                Objects.requireNonNull(read.deputies().get(plan))
                                                        .current());
                                session.write(
                                        read.withRuns(read.generation() + 1, read.runs())
                                                .withDeputies(
                                                        Map.of(
                                                                plan,
                                                                PlanDeputy.NONE
                                                                        .switched(true, runs.sent())
                                                                        .ordered(
                                                                                new PlanDeputy
                                                                                        .Current(
                                                                                        runs.key(),
                                                                                        runs.role(),
                                                                                        runs
                                                                                                .sent()))
                                                                        .running(
                                                                                "deputy-box",
                                                                                runs.sent()))));
                                return null;
                            });
            final Clock clock = Clock.systemUTC();
            final PlanChanges changes = new PlanChanges();
            try (PlanDeputyService deputies =
                    new PlanDeputyService(
                            rig.projects,
                            () ->
                                    new PlanDeputies.Porelo(
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            (project, key) -> null,
                                            null,
                                            null),
                            Set::of,
                            project -> {},
                            changes::told,
                            project -> null,
                            new LiveDeputy(new ObservedTime(clock), clock),
                            Duration.ZERO,
                            clock)) {
                final MockMvc window = rig.plansKeptBy(deputies);
                assertThat(standing(window, plan))
                        .as("before its first call")
                        .isEqualTo("STARTING");
                final long told = changes.number();

                call(
                        rig.deputyOperations(
                                new PlanCallers(
                                        (project, task) -> WritePathRig.DEPUTY, deputies::called)),
                        "GET",
                        "/projects/{project}/plans/{plan}/watch",
                        "",
                        plan);

                assertThat(changes.await(told, Duration.ZERO))
                        .as("the change the windows' stream waits for")
                        .isGreaterThan(told);
                assertThat(standing(window, plan)).as("with its first call").isEqualTo("RUNNING");
            }
        }
    }

    private static String standing(final MockMvc window, final String plan) throws Exception {
        return call(window, "GET", "/projects/{project}/plans/{plan}", "", plan)
                .path("deputy")
                .path("state")
                .asString();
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
        final var answer = answered(served, method, path, body, ids);
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
        return WritePathRig.JSON.readTree(answer.getContentAsString());
    }

    private static MockHttpServletResponse answered(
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
        return served.perform(
                        MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path, values)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body)
                                .requestAttr(Caller.ATTRIBUTE, new Caller(DEPUTY))
                                .requestAttr(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS))
                .andReturn()
                .getResponse();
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
