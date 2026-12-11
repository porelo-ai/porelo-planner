package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The plan is read over the person's socket as the description answers it. */
class PlanHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PLAN = "/projects/project/plan";
    private static final String START =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;

    private MockMvc mvc;
    private Board board;
    private ChangesRegistry changes;
    private final List<String> announced = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void serveAFakeBoardThroughTheRealControllersAndAdvice() {
        board =
                new Board(
                        new Revision("board@1"),
                        new Workflow(
                                List.of("Backlog", "Building", "Review"), List.of(), List.of()),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1"),
                                        "Description",
                                        null)),
                        List.of(
                                new Issue(
                                        "AA1", "alpha", "Parent", "Backlog", null, List.of(), null,
                                        null, "")),
                        new Work(
                                Map.of(
                                        "Building",
                                        new WorkRule(
                                                List.of("Backlog"),
                                                "Review",
                                                null,
                                                null,
                                                WorkRule.Per.REPOSITORY,
                                                List.of("AGENT"),
                                                "Build {story}: {issues}; {tasks}",
                                                Map.of("codex", "model-a"),
                                                Roles.forRule(null, null))),
                                List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha")));
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return board;
                    }

                    @Override
                    public Board refresh() {
                        return board;
                    }
                };
        final Projects projects = new Projects((project, repository, branch) -> store);
        projects.put("project", "https://example.org/p/project.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        changes.onAnnounced(announced::add);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                new PlanController(new PlanService(projects, changes)))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @Test
    void aProjectThatNeverStartedWorkHasNoPlan() throws Exception {
        // Harm: a plan is shown that nobody started, or the read fails as unexpected.
        final JsonNode refused = json(read(PLAN), 404);

        assertThat(refused.path("title").asString()).as("the refusal").isEqualTo("NoPlan");
        assertThat(refused.path("type").asString())
                .as("its type")
                .isEqualTo("urn:porelo-planner:NoPlan");
    }

    @Test
    void startWorkMakesARunningPlanWhosePlacementsAreNamedOnlyWhenAskedFor() throws Exception {
        // Harm: the window's Start leaves no plan, or a reader gets placements it did not ask for.
        json(start(), 200);

        final JsonNode plan = json(read(PLAN), 200);
        assertThat(plan.path("state").asString()).as("the state").isEqualTo("RUNNING");
        assertThat(plan.path("bounds").path("tokens").asLong())
                .as("the built-in token bound")
                .isEqualTo(600_000_000L);
        assertThat(plan.path("stories").get(0).path("story").asString())
                .as("the story")
                .isEqualTo("ST1");
        assertThat(plan.path("stories").get(0).path("milestones").toString())
                .as("its milestones")
                .isEqualTo("[\"JOINED\"]");
        assertThat(plan.has("placements")).as("placements unasked").isFalse();
        assertThat(plan.has("ended")).as("no end of a running plan").isFalse();

        final JsonNode placed = json(read(PLAN + "?placements=true"), 200);
        assertThat(placed.path("placements").size()).as("the placements").isPositive();
        for (final JsonNode placement : placed.path("placements")) {
            assertThat(placement.path("reason").path("code").asString())
                    .as("a placement's reason code")
                    .isEqualTo("LANE_FREE");
            assertThat(placement.path("group").asString())
                    .as("its group, by story and repository")
                    .isEqualTo("ST1:alpha");
            assertThat(placement.path("startsNow").asBoolean())
                    .as("whether it starts now")
                    .isTrue();
            assertThat(placement.path("reason").path("text").asString())
                    .as("a placement's reason text")
                    .isNotBlank();
            assertThat(placement.path("kind").asString()).as("its kind").isEqualTo("GROUP");
        }
    }

    @Test
    void anOpenSubIssueIsPlacedAsAStepOfItsIssueAndThePlanNamesItsCriticalPath() throws Exception {
        // Harm: the window draws no step, or a group's needs and the critical path are missing.
        board =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        List.of(
                                new Issue(
                                        "AA1", "alpha", "Parent", "Backlog", "M", List.of(), null,
                                        null, ""),
                                new Issue(
                                        "AA1.1",
                                        "alpha",
                                        "Contract",
                                        "Backlog",
                                        "S",
                                        List.of(),
                                        "AA1",
                                        null,
                                        "")),
                        board.work(),
                        board.repositories());
        json(start(), 200);

        final JsonNode placed = json(read(PLAN + "?placements=true"), 200);
        JsonNode step = null;
        int critical = 0;
        for (final JsonNode placement : placed.path("placements")) {
            if (placement.has("step")) {
                step = placement;
            }
            if (placement.path("critical").asBoolean(false)) {
                critical++;
            }
            assertThat(placement.has("needs") && placement.path("needs").isEmpty())
                    .as("no empty needs written")
                    .isFalse();
        }
        assertThat(step).as("the step's placement").isNotNull();
        assertThat(step.path("group").asString()).as("its group").isEqualTo("ST1:AA1:AA1.1");
        assertThat(step.path("step").asString()).as("the sub-issue it is").isEqualTo("AA1.1");
        assertThat(step.path("parent").asString()).as("its issue's group").isEqualTo("ST1:alpha");
        assertThat(critical).as("the groups on the critical path").isPositive();
    }

    @Test
    void aPlacementsValueOtherThanTrueOrFalseIsRefused() throws Exception {
        // Harm: a typo silently answers without placements.
        assertThat(json(read(PLAN + "?placements=yes"), 400).path("title").asString())
                .as("the refusal")
                .isEqualTo("InvalidName");
    }

    @Test
    void anEndThatNamesNoRevisionSeenIsRefusedAndAnEndOfNoPlanIsNoPlan() throws Exception {
        // Harm: a plan is ended on a body the person never sent, or on no plan at all.
        assertThat(json(end("{}"), 400).path("title").asString())
                .as("an end without seen")
                .isEqualTo("InvalidSettings");
        assertThat(
                        json(end("{\"seen\":{\"revision\":1},\"more\":1}"), 400)
                                .path("title")
                                .asString())
                .as("an end with another member")
                .isEqualTo("InvalidSettings");
        assertThat(json(end("{\"seen\":{\"revision\":1}}"), 404).path("title").asString())
                .as("an end of no plan")
                .isEqualTo("NoPlan");
    }

    @Test
    void thePersonEndsThePlanTheySawAndTheBoardsWindowsAreTold() throws Exception {
        // Harm: a plan is ended on a revision the person never saw, or the window's board goes on
        // naming a plan that has ended.
        json(start(), 200);
        final long revision = json(read(PLAN), 200).path("revision").asLong();

        assertThat(
                        json(end("{\"seen\":{\"revision\":" + (revision - 1) + "}}"), 409)
                                .path("title")
                                .asString())
                .as("an end on a revision not the plan's")
                .isEqualTo("PlanChanged");
        assertThat(json(read(PLAN), 200).path("state").asString())
                .as("the plan runs on after the refused end")
                .isEqualTo("RUNNING");
        announced.clear();

        final JsonNode ended = json(end("{\"seen\":{\"revision\":" + revision + "}}"), 200);
        assertThat(ended.path("state").asString()).as("the plan as ended").isEqualTo("ENDED");
        assertThat(json(read(PLAN), 200).path("state").asString())
                .as("the plan read after its end")
                .isEqualTo("ENDED");
        assertThat(announced).as("the project's change streams told").contains("project");
    }

    @Test
    void thePersonSetsThePlansInputsAndIsAnsweredTheirPlacementsWithoutTheBoardWritten()
            throws Exception {
        // Harm: the person's order is not kept, or the answer names placements of the old inputs.
        json(start(), 200);
        final long seen = json(read(PLAN), 200).path("revision").asLong();
        announced.clear();

        final JsonNode placed =
                json(
                        inputs(
                                "{\"storyOrder\":[\"ST1\"],\"subAgents\":{\"alpha\":1},"
                                        + "\"wip\":2,\"usage\":{\"tokens\":1000},"
                                        + "\"seen\":{\"revision\":"
                                        + seen
                                        + "}}"),
                        200);

        assertThat(placed.path("revision").asLong())
                .as("the revision after the inputs")
                .isGreaterThan(seen);
        assertThat(placed.path("placements").get(0).path("group").asString())
                .as("the group placed")
                .isEqualTo("ST1:alpha");
        final JsonNode plan = json(read(PLAN + "?placements=true"), 200);
        assertThat(plan.path("revision").asLong())
                .as("the plan read at the answer's revision")
                .isEqualTo(placed.path("revision").asLong());
        assertThat(plan.path("bounds").path("tokens").asLong())
                .as("the usage bound set")
                .isEqualTo(1000);
        assertThat(plan.path("placements"))
                .as("the placements read")
                .isEqualTo(placed.path("placements"));
        assertThat(board.revision().value()).as("the board's revision").isEqualTo("board@1");
        // Harm: offers the new placements start or take back wait for another change.
        assertThat(announced)
                .as("the project is told, so its offers are placed anew")
                .contains("project");
    }

    @Test
    void inputsOnAStaleRevisionOrNamingAStoryWronglyOrOfAnotherShapeAreRefused() throws Exception {
        // Harm: the person's change lands on a plan they never saw, or on what they never sent.
        assertThat(title(inputs("{\"seen\":{\"revision\":1}}"), 404))
                .as("inputs of no plan")
                .isEqualTo("NoPlan");
        json(start(), 200);
        final long seen = json(read(PLAN), 200).path("revision").asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";

        assertThat(title(inputs("{\"wip\":1,\"seen\":{\"revision\":" + (seen + 5) + "}}"), 409))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        final JsonNode unknown = json(inputs("{\"storyOrder\":[\"ST9\"]" + at), 400);
        assertThat(unknown.path("title").asString())
                .as("an unknown story")
                .isEqualTo("InvalidInput");
        assertThat(unknown.path("parameters").path("story").asString())
                .as("the story named")
                .isEqualTo("ST9");
        assertThat(title(inputs("{\"storyOrder\":[\"ST1\",\"ST1\"]" + at), 400))
                .as("a story named twice")
                .isEqualTo("InvalidInput");
        assertThat(title(inputs("{\"subAgents\":{\"alpha\":5}" + at), 400))
                .as("too many sub-agents")
                .isEqualTo("InvalidInput");
        assertThat(title(inputs("{\"more\":1" + at), 400))
                .as("a member not described")
                .isEqualTo("InvalidSettings");
        assertThat(title(inputs("{\"wip\":0" + at), 400))
                .as("a WIP limit below 1")
                .isEqualTo("InvalidSettings");
        assertThat(json(read(PLAN), 200).path("revision").asLong())
                .as("nothing set")
                .isEqualTo(seen);
    }

    private MockHttpServletResponse inputs(final String body) throws Exception {
        return mvc.perform(
                        patch(PLAN + "/inputs")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static String title(final MockHttpServletResponse response, final int status)
            throws Exception {
        return json(response, status).path("title").asString();
    }

    private MockHttpServletResponse read(final String path) throws Exception {
        return mvc.perform(get(path).with(PersonCalls.mvc())).andReturn().getResponse();
    }

    private MockHttpServletResponse start() throws Exception {
        return mvc.perform(
                        post("/projects/project/stories/ST1/work")
                                .contentType("application/json")
                                .content(
                                        START.replace(
                                                "\"seen\":\"SEEN\"", "\"seen\":" + Seens.of(board)))
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse end(final String body) throws Exception {
        return mvc.perform(
                        post(PLAN + "/end")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus())
                .as("HTTP status with body %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }
}
