package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every plan operation, including the MCP operations, refuses a computer without the homeserver.
 */
class InstallationHttpTest {

    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.homeserverMissing());

    @Test
    void everyPlanRouteRefusesBeforeItReadsOrWritesAPlanOrParsesItsPayload() throws Exception {
        // Harm: one plan route or MCP tool bypasses the installation refusal.
        final MockMvc mvc = serve();
        for (final Route route : routes()) {
            final var response =
                    mvc.perform(
                                    request(route.method(), "/projects/project" + route.path())
                                            .contentType("application/json")
                                            .content("{}")
                                            .with(PersonCalls.mvc()))
                            .andReturn()
                            .getResponse();
            assertThat(response.getStatus())
                    .as("%s %s: %s", route.method(), route.path(), response.getContentAsString())
                    .isEqualTo(403);
            final JsonNode problem =
                    JsonMapper.builder().build().readTree(response.getContentAsString());
            assertThat(problem.path("title").asString())
                    .as("one refusal for every plan route")
                    .isEqualTo("PlansNeedHomeserver");
            assertThat(problem.path("parameters").path("project").asString())
                    .as("the project asked for")
                    .isEqualTo("project");
        }
    }

    @Test
    void theListOfEveryProjectsPlansRefusesAMissingHomeserverAndAnUnreadableInstallation()
            throws Exception {
        // Harm: the list of every plan, which names no project, bypasses the installation's
        // refusal, or misreports a missing fact as a missing homeserver.
        final MockMvc mvc = serve();
        final var missing =
                mvc.perform(request(HttpMethod.GET, "/plans").with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(missing.getStatus())
                .as("missing: %s", missing.getContentAsString())
                .isEqualTo(403);
        assertThat(
                        JsonMapper.builder()
                                .build()
                                .readTree(missing.getContentAsString())
                                .path("title")
                                .asString())
                .as("the missing homeserver's refusal")
                .isEqualTo("PlansNeedHomeserver");

        installation.set(Installation.Fact.unreadable("The installation answer is missing."));
        final var unreadable =
                mvc.perform(request(HttpMethod.GET, "/plans").with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(unreadable.getStatus()).as("unreadable is unavailable").isEqualTo(503);
        final JsonNode problem =
                JsonMapper.builder().build().readTree(unreadable.getContentAsString());
        assertThat(problem.path("title").asString())
                .as("no guessed kind")
                .isEqualTo("InstallationUnreadable");
        assertThat(problem.path("parameters").path("reason").asString())
                .as("the port's reason")
                .isEqualTo("The installation answer is missing.");
    }

    @Test
    void anUnreadableInstallationRefusesWithItsReason() throws Exception {
        // Harm: a missing fact is misreported as a missing or installed homeserver.
        installation.set(Installation.Fact.unreadable("The installation answer is missing."));
        final var response =
                serve().perform(
                                request(HttpMethod.GET, "/projects/project/plans")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).as("unreadable is unavailable").isEqualTo(503);
        final JsonNode problem =
                JsonMapper.builder().build().readTree(response.getContentAsString());
        assertThat(problem.path("title").asString())
                .as("no guessed kind")
                .isEqualTo("InstallationUnreadable");
        assertThat(problem.path("parameters").path("reason").asString())
                .as("the port's reason")
                .isEqualTo("The installation answer is missing.");
    }

    private MockMvc serve() {
        final Projects projects =
                TestProjects.of(
                        (project, repository, branch) -> {
                            throw new AssertionError("a refused plan operation reaches no store");
                        },
                        new WorkRecord(Map.of(), true),
                        new RunnerQueues(),
                        PlanVelocities.NONE,
                        installation::get);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        return MockMvcBuilders.standaloneSetup(
                        new PlanController(new PlanService(projects, changes)),
                        new PlanListController(
                                new PlanListService(
                                        projects,
                                        (project, since) -> {
                                            throw new AssertionError(
                                                    "a refused list asks Porelo of no task");
                                        })))
                .setMessageConverters(AnswerMvc.converters())
                .setControllerAdvice(new Problems(projects.tracker()))
                .addFilters(new AccessFilter(PlannerRun.random()))
                .build();
    }

    private static List<Route> routes() {
        return List.of(
                new Route(HttpMethod.GET, "/plan-candidates"),
                new Route(HttpMethod.GET, "/plan-candidates?text="),
                new Route(HttpMethod.GET, "/plans"),
                new Route(HttpMethod.GET, "/plans/plan-1"),
                new Route(HttpMethod.GET, "/plans/plan-1/events"),
                new Route(HttpMethod.POST, "/plans/plan-1/preview"),
                new Route(HttpMethod.POST, "/plans/plan-1/end"),
                new Route(HttpMethod.PATCH, "/plans/plan-1/inputs"),
                new Route(HttpMethod.PUT, "/plans/plan-1/name"),
                new Route(HttpMethod.GET, "/plans/plan-1/variants"),
                new Route(HttpMethod.PUT, "/plans/plan-1/variants"),
                new Route(HttpMethod.DELETE, "/plans/plan-1/variants"),
                new Route(HttpMethod.POST, "/plans/plan-1/variants/take"),
                new Route(HttpMethod.POST, "/plans"),
                new Route(HttpMethod.GET, "/plans/plan-1/draft"),
                new Route(HttpMethod.PUT, "/plans/plan-1/draft"),
                new Route(HttpMethod.DELETE, "/plans/plan-1/draft"),
                new Route(HttpMethod.POST, "/plans/plan-1/release"));
    }

    private record Route(HttpMethod method, String path) {}
}
