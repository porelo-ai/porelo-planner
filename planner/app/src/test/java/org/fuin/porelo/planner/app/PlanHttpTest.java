package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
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

    /** The project's work rules. */
    private static final Work RULES =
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
                    List.of());

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PLANS = "/projects/project/plans";
    private static final String START =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;

    private MockMvc mvc;
    private Board board;

    /** Whether the store holds its board; while it does not, a read of the whole board fails. */
    private volatile boolean boardHeld = true;

    private ChangesRegistry changes;
    private Projects projects;
    private final List<String> announced = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void serveAFakeBoardThroughTheRealControllersAndAdvice() {
        board =
                new Board(
                        new Revision("board@1"),
                        new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of())
                                .marked(List.of("Building"), "Review"),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1"),
                                        "Description",
                                        null),
                                new Story(
                                        "ST2",
                                        "Other",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA2"),
                                        "Description",
                                        null)),
                        List.of(
                                new Issue(
                                        "AA1",
                                        "alpha",
                                        "Parent",
                                        "Backlog",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        org.fuin.porelo.planner.store.Worker.AGENT,
                                        org.fuin.porelo.planner.store.Risk.ORDINARY,
                                        60.0,
                                        null),
                                new Issue(
                                        "AA2",
                                        "alpha",
                                        "Other",
                                        "Backlog",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        org.fuin.porelo.planner.store.Worker.AGENT,
                                        org.fuin.porelo.planner.store.Risk.ORDINARY,
                                        30.0,
                                        null)),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha")));
        final PlanningStore store =
                new PlanningStore() {
                    /** The board keeps the field Plan, which a release marks. */
                    @Override
                    public boolean keepsPlanMarks() {
                        return true;
                    }

                    @Override
                    public Board board() {
                        if (!boardHeld) {
                            throw new AssertionError("the whole first board read was waited for");
                        }
                        return board;
                    }

                    @Override
                    public java.util.Optional<org.fuin.porelo.planner.store.Revision> held() {
                        return boardHeld
                                ? java.util.Optional.of(board.revision())
                                : java.util.Optional.empty();
                    }

                    @Override
                    public Board refresh() {
                        return board;
                    }
                };
        projects = TestProjects.of(Openers.ruled(() -> store, () -> RULES));
        projects.put("project", "https://example.org/p/project.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        projects.onReacted(announced::add);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                RunOperations.over(projects, changes),
                                new PlanController(new PlanService(projects, changes)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @Test
    void aProjectThatNeverStartedWorkHasNoPlan() throws Exception {
        // Harm: a plan is shown that nobody started, or the read fails as unexpected.
        final JsonNode refused = json(read(plan()), 404);

        assertThat(refused.path("title").asString()).as("the refusal").isEqualTo("NoPlan");
        assertThat(refused.path("type").asString())
                .as("its type")
                .isEqualTo("urn:porelo-planner:NoPlan");
    }

    @Test
    void aStartOnAStoryMakesNoPlanAndJoinsNone() throws Exception {
        // Harm: a Start on a story makes a plan or joins one, so its tasks wait on a plan's lanes
        // and limits the person never released.
        json(start("ST1"), 200);

        json(startWork("ST2"), 200);

        final JsonNode listed = json(read(PLANS), 200).path("plans");
        assertThat(listed).as("the released plan alone").hasSize(1);
        assertThat(
                        json(read(PLANS + "/" + listed.get(0).path("id").asString()), 200)
                                .path("stories"))
                .as("its stories, joined by no Start")
                .extracting(story -> story.path("story").asString())
                .containsExactly("ST1");
        assertThat(projects.work("project").snapshot().runs().get("ST2").plan())
                .as("the Start's run belongs to no plan")
                .isNull();
    }

    @Test
    void theProjectsPlansAreListedEachWithItsIdStateAndTimesAndEachIsReadUnderItsOwnPath()
            throws Exception {
        // Harm: a project's second plan hides its first, or a plan is read, ended or named under
        // another plan's path, so the person cannot tell or reach each piece of work.
        assertThat(json(read(PLANS), 200).path("plans")).as("no plan before a release").isEmpty();
        json(start("ST1"), 200);
        json(start("ST2"), 200);

        final JsonNode listed = json(read(PLANS), 200).path("plans");
        assertThat(listed).as("a plan of each release").hasSize(2);
        assertThat(java.time.Instant.parse(listed.get(0).path("started").asString()))
                .as("in the order they started")
                .isBeforeOrEqualTo(
                        java.time.Instant.parse(listed.get(1).path("started").asString()));
        final Map<String, String> storyOf = new java.util.LinkedHashMap<>();
        for (final JsonNode each : listed) {
            assertThat(each.path("state").asString()).as("running").isEqualTo("RUNNING");
            assertThat(each.has("ended")).as("no end while it runs").isFalse();
            assertThat(each.has("name")).as("no name the person never gave").isFalse();
            final String id = each.path("id").asString();
            final JsonNode one = json(read(PLANS + "/" + id), 200);
            assertThat(one.path("id").asString()).as("the plan its path names").isEqualTo(id);
            storyOf.put(id, one.path("stories").get(0).path("story").asString());
        }
        assertThat(storyOf.values())
                .as("each released story in a plan of its own")
                .containsExactlyInAnyOrder("ST1", "ST2");
        final String first =
                storyOf.entrySet().stream()
                        .filter(entry -> entry.getValue().equals("ST1"))
                        .findFirst()
                        .orElseThrow()
                        .getKey();

        final long seen = json(read(PLANS + "/" + first), 200).path("revision").asLong();
        json(
                mvc.perform(
                                post(PLANS + "/" + first + "/end")
                                        .contentType("application/json")
                                        .content("{\"seen\":{\"revision\":" + seen + "}}")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse(),
                200);

        final JsonNode after = json(read(PLANS), 200).path("plans");
        assertThat(after).as("both still listed").hasSize(2);
        for (final JsonNode each : after) {
            if (each.path("id").asString().equals(first)) {
                assertThat(each.path("state").asString()).as("the one ended").isEqualTo("ENDED");
                assertThat(each.path("ended").asString()).as("when it ended").isNotBlank();
            } else {
                assertThat(each.path("state").asString())
                        .as("the other runs on")
                        .isEqualTo("RUNNING");
                assertThat(each.has("ended")).as("and has no end").isFalse();
            }
        }
    }

    @Test
    void aPathOfAPlanTheProjectDoesNotHoldAnswersNoPlanAndAnIdOfNoFormInvalidName()
            throws Exception {
        // Harm: a path naming a plan the project never had makes one, or answers another plan.
        json(start(), 200);

        for (final String path :
                List.of(PLANS + "/no-such-plan", PLANS + "/no-such-plan/events?since=1")) {
            assertThat(title(read(path), 404)).as("%s", path).isEqualTo("NoPlan");
        }
        assertThat(
                        title(
                                mvc.perform(
                                                post(PLANS + "/no-such-plan/end")
                                                        .contentType("application/json")
                                                        .content("{\"seen\":{\"revision\":1}}")
                                                        .with(PersonCalls.mvc()))
                                        .andReturn()
                                        .getResponse(),
                                404))
                .as("an end of a plan the project does not hold")
                .isEqualTo("NoPlan");
        assertThat(title(read(PLANS + "/Not_A_Plan"), 400))
                .as("an id of no form")
                .isEqualTo("InvalidName");
        assertThat(json(read(PLANS), 200).path("plans")).as("no plan made by the reads").hasSize(1);
    }

    @Test
    void theOldPathsOfTheProjectsOnePlanAnswerNotFound() throws Exception {
        // Harm: a caller of the single plan's paths is answered some plan it never named.
        json(start(), 200);

        assertThat(read("/projects/project/plan").getStatus()).as("the plan").isEqualTo(404);
        assertThat(read("/projects/project/plan/events?since=1").getStatus())
                .as("its events")
                .isEqualTo(404);
        assertThat(
                        mvc.perform(
                                        post("/projects/project/plan/end")
                                                .contentType("application/json")
                                                .content("{\"seen\":{\"revision\":1}}")
                                                .with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .as("its end")
                .isEqualTo(404);
    }

    @Test
    void aReleaseMakesARunningPlanWhosePlacementsAreNamedOnlyWhenAskedFor() throws Exception {
        // Harm: a release leaves no plan, or a reader gets placements it did not ask for.
        json(start(), 200);

        final JsonNode plan = json(read(plan()), 200);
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
        assertThat(plan.has("lanes")).as("no lanes before an analysis").isFalse();

        final JsonNode placed = json(read(plan() + "?placements=true"), 200);
        assertThat(placed.path("placements").size()).as("the placements").isPositive();
        for (final JsonNode placement : placed.path("placements")) {
            // The steps beside the build are placements of their own kinds.
            if (!placement.path("kind").asString().equals("GROUP")) {
                continue;
            }
            assertThat(placement.path("reason").path("code").asString())
                    .as("a placement's reason code")
                    .isEqualTo("LANE_FREE");
            assertThat(placement.path("group").asString())
                    .as("its group, by story and issue")
                    .isEqualTo("ST1:AA1");
            assertThat(placement.path("startsNow").asBoolean())
                    .as("whether it starts now")
                    .isTrue();
            assertThat(placement.path("reason").path("text").asString())
                    .as("a placement's reason text")
                    .isNotBlank();
            assertThat(placement.path("kind").asString()).as("its kind").isEqualTo("GROUP");
            assertThat(placement.path("lane").asString())
                    .as("its lane, the repository, as the project names no owners")
                    .isEqualTo("alpha");
            assertThat(placement.path("repository").asString())
                    .as("its repository")
                    .isEqualTo("alpha");
            assertThat(placement.has("subLane")).as("on the agent's own row").isFalse();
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
                        board.repositories());
        json(start(), 200);

        final JsonNode placed = json(read(plan() + "?placements=true"), 200);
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
        assertThat(step.path("parent").asString()).as("its issue's group").isEqualTo("ST1:AA1");
        assertThat(critical).as("the groups on the critical path").isPositive();
    }

    @Test
    void eachPlacedIssueAndStoryIsNamedByTheBoardsFacts() throws Exception {
        // Harm: the window shows bare numbers on the plan's bars and stories, or a step shows
        // its parent's facts.
        board =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1"),
                                        "Description",
                                        java.net.URI.create("https://example.org/ST1"))),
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
                                        java.net.URI.create("https://example.org/AA1.1"),
                                        "")),
                        board.repositories());
        json(start(), 200);

        final JsonNode plan = json(read(plan() + "?placements=true"), 200);
        assertThat(plan.path("stories").get(0).path("title").asString())
                .as("the story's title")
                .isEqualTo("Story");
        assertThat(plan.path("stories").get(0).path("link").asString())
                .as("the story's link")
                .isEqualTo("https://example.org/ST1");
        JsonNode step = null;
        JsonNode issue = null;
        for (final JsonNode placement : plan.path("placements")) {
            if (placement.has("step")) {
                step = placement;
            } else {
                issue = placement;
            }
        }
        assertThat(step).as("the step's placement").isNotNull();
        assertThat(step.path("title").asString()).as("the step's title").isEqualTo("Contract");
        assertThat(step.path("size").asString()).as("its size").isEqualTo("S");
        assertThat(step.path("link").asString())
                .as("its link")
                .isEqualTo("https://example.org/AA1.1");
        assertThat(step.has("priority")).as("no priority the board does not hold").isFalse();
        assertThat(issue).as("the issue's placement").isNotNull();
        assertThat(issue.path("group").asString()).as("its group").isEqualTo("ST1:AA1");
        assertThat(issue.path("title").asString()).as("the issue's title").isEqualTo("Parent");
        assertThat(issue.path("size").asString()).as("its size").isEqualTo("M");
        assertThat(issue.has("link")).as("no link the board does not hold").isFalse();
    }

    @Test
    void aPlanIsAnsweredWithoutFactsWhileTheStoreHoldsNoBoardYet() throws Exception {
        // Harm: a read of the plan waits for the whole first read of a large board, or fails,
        // when the facts it adds are only words on the bars.
        json(start(), 200);
        boardHeld = false;

        final JsonNode plan = json(read(plan() + "?placements=true"), 200);
        assertThat(plan.path("placements").size()).as("the placements").isPositive();
        assertThat(plan.path("stories").get(0).has("title")).as("no story title").isFalse();
        for (final JsonNode placement : plan.path("placements")) {
            assertThat(placement.has("title")).as("no issue title").isFalse();
        }
    }

    @Test
    void aPlacementsValueOtherThanTrueOrFalseIsRefused() throws Exception {
        // Harm: a typo silently answers without placements.
        assertThat(json(read(plan() + "?placements=yes"), 400).path("title").asString())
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
        final long revision = json(read(plan()), 200).path("revision").asLong();

        assertThat(
                        json(end("{\"seen\":{\"revision\":" + (revision - 1) + "}}"), 409)
                                .path("title")
                                .asString())
                .as("an end on a revision not the plan's")
                .isEqualTo("PlanChanged");
        assertThat(json(read(plan()), 200).path("state").asString())
                .as("the plan runs on after the refused end")
                .isEqualTo("RUNNING");
        announced.clear();

        final JsonNode ended = json(end("{\"seen\":{\"revision\":" + revision + "}}"), 200);
        assertThat(ended.path("state").asString()).as("the plan as ended").isEqualTo("ENDED");
        assertThat(json(read(plan()), 200).path("state").asString())
                .as("the plan read after its end")
                .isEqualTo("ENDED");
        assertThat(announced).as("the project's change streams told").contains("project");
    }

    @Test
    void thePersonSetsThePlansInputsAndIsAnsweredTheirPlacementsWithoutTheBoardWritten()
            throws Exception {
        // Harm: the person's order is not kept, or the answer names placements of the old inputs.
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        announced.clear();

        final JsonNode placed =
                json(
                        inputs(
                                "{\"issueOrder\":[\"AA1\"],\"subAgents\":{\"alpha\":1},"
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
                .isEqualTo("ST1:AA1");
        final JsonNode plan = json(read(plan() + "?placements=true"), 200);
        assertThat(plan.path("revision").asLong())
                .as("the plan read at the answer's revision")
                .isEqualTo(placed.path("revision").asLong());
        assertThat(plan.path("bounds").path("tokens").asLong())
                .as("the usage bound set")
                .isEqualTo(1000);
        // The answer to the inputs reads no board, so it names no facts; a read adds them.
        final tools.jackson.databind.node.ArrayNode bare =
                (tools.jackson.databind.node.ArrayNode) plan.path("placements").deepCopy();
        bare.forEach(
                each ->
                        ((tools.jackson.databind.node.ObjectNode) each)
                                .remove(List.of("title", "size", "priority", "link", "shortName")));
        assertThat(bare).as("the placements read").isEqualTo(placed.path("placements"));
        assertThat(board.revision().value()).as("the board's revision").isEqualTo("board@1");
        // Harm: offers the new placements start or take back wait for another change.
        assertThat(announced)
                .as("the project is told, so its offers are placed anew")
                .contains("project");
    }

    @Test
    void inputsOnAStaleRevisionOrNamingAnIssueWronglyOrOfAnotherShapeAreRefused() throws Exception {
        // Harm: the person's change lands on a plan they never saw, or on what they never sent.
        assertThat(title(inputs("{\"seen\":{\"revision\":1}}"), 404))
                .as("inputs of no plan")
                .isEqualTo("NoPlan");
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";

        assertThat(title(inputs("{\"wip\":1,\"seen\":{\"revision\":" + (seen + 5) + "}}"), 409))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        final JsonNode unknown = json(inputs("{\"issueOrder\":[\"AA9\"]" + at), 400);
        assertThat(unknown.path("title").asString())
                .as("an issue the plan does not hold")
                .isEqualTo("InvalidInput");
        assertThat(unknown.path("parameters").path("story").asString())
                .as("the issue named")
                .isEqualTo("AA9");
        assertThat(title(inputs("{\"issueOrder\":[\"AA1\",\"AA1\"]" + at), 400))
                .as("an issue named twice")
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
        assertThat(json(read(plan()), 200).path("revision").asLong())
                .as("nothing set")
                .isEqualTo(seen);
    }

    @Test
    void anEndLaterThanAPlanMayRunIsRefusedInEveryInputsAlsoOfNoPlan() throws Exception {
        // Harm: a plan of 168 hours at most is made to run for weeks through its inputs, or the
        // person is told of a missing plan where the end they sent was the fault.
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = "\"seen\":{\"revision\":" + seen + "}}";
        final String end =
                "\"end\":\"" + java.time.Instant.now().plus(java.time.Duration.ofDays(8)) + "\"";

        for (final String path : List.of(plan(), PLANS + "/no-such-plan")) {
            assertThat(title(variant(patch(path + "/inputs"), "{" + end + "," + at), 400))
                    .as("the inputs of %s", path)
                    .isEqualTo("InvalidSettings");
            assertThat(
                            title(
                                    variant(
                                            post(path + "/preview"),
                                            "{\"inputs\":{" + end + "}," + at),
                                    400))
                    .as("a preview of %s", path)
                    .isEqualTo("InvalidSettings");
            assertThat(
                            title(
                                    variant(
                                            put(path + "/variants"),
                                            "{\"name\":\"A\",\"inputs\":{" + end + "}," + at),
                                    400))
                    .as("a variant of %s", path)
                    .isEqualTo("InvalidSettings");
        }

        assertThat(json(read(plan()), 200).path("revision").asLong())
                .as("nothing set")
                .isEqualTo(seen);
        assertThat(json(read(plan() + "/variants"), 200).path("variants"))
                .as("no variant kept")
                .isEmpty();
    }

    @Test
    void aPreviewAnswersTheInputsAndAFurtherStoryAndChangesNoPlanEventOrBoard() throws Exception {
        // Harm: a caller weighing inputs or a story changes the plan, its events or the board, or
        // the windows are told of a change that never was.
        json(start(), 200);
        final JsonNode before = json(read(plan() + "?placements=true"), 200);
        final long seen = before.path("revision").asLong();
        final JsonNode events = json(read(plan() + "/events?since=1"), 200);
        announced.clear();

        final JsonNode preview =
                json(
                        preview(
                                "?placements=true",
                                "{\"inputs\":{\"issueOrder\":[\"AA2\",\"AA1\"],\"wip\":1},"
                                        + "\"story\":\"ST2\",\"seen\":{\"revision\":"
                                        + seen
                                        + "}}"),
                        200);

        assertThat(preview.path("revision").asLong()).as("computed at").isEqualTo(seen);
        assertThat(preview.path("ends").findValuesAsString("story"))
                .as("each story's ends, the further one's too, in the order weighed")
                .containsExactly("ST2", "ST1");
        assertThat(preview.path("placements").findValuesAsString("group"))
                .as("the further story's issues placed")
                .contains("ST2:AA2");
        assertThat(preview.path("moved").isArray()).as("what moved").isTrue();
        final List<JsonNode> flagged = new java.util.ArrayList<>();
        preview.path("placements")
                .forEach(
                        placement -> {
                            if (placement.path("critical").asBoolean(false)) {
                                flagged.add(placement);
                            }
                        });
        flagged.sort(
                java.util.Comparator.comparing(
                        (JsonNode placement) ->
                                java.time.Instant.parse(placement.path("end").asString())));
        assertThat(preview.path("critical").valueStream().map(JsonNode::asString).toList())
                .as("the critical path: the placements flagged, in the order they end")
                .isNotEmpty()
                .isEqualTo(flagged.stream().map(p -> p.path("group").asString()).toList());
        assertThat(
                        json(
                                        preview(
                                                "",
                                                "{\"inputs\":{},\"seen\":{\"revision\":"
                                                        + seen
                                                        + "}}"),
                                        200)
                                .has("placements"))
                .as("placements only when asked for")
                .isFalse();
        assertThat(json(read(plan() + "?placements=true"), 200))
                .as("the plan read after")
                .isEqualTo(before);
        assertThat(json(read(plan() + "/events?since=1"), 200))
                .as("the plan's events after")
                .isEqualTo(events);
        assertThat(board.revision().value()).as("the board's revision").isEqualTo("board@1");
        assertThat(announced).as("no window told").isEmpty();
    }

    @Test
    void aPreviewOfNoPlanOnAStaleRevisionOrOfAnotherShapeIsRefused() throws Exception {
        // Harm: a caller weighs inputs against a plan it never saw, or against what it never sent.
        assertThat(title(preview("", "{\"inputs\":{},\"seen\":{\"revision\":1}}"), 404))
                .as("a preview of no plan")
                .isEqualTo("NoPlan");
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = "\"seen\":{\"revision\":" + seen + "}}";

        assertThat(
                        title(
                                preview(
                                        "",
                                        "{\"inputs\":{},\"seen\":{\"revision\":"
                                                + (seen + 5)
                                                + "}}"),
                                409))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        assertThat(title(preview("", "{\"inputs\":{},\"story\":\"ST9\"," + at), 400))
                .as("a story the board does not hold")
                .isEqualTo("InvalidInput");
        assertThat(title(preview("", "{\"inputs\":{},\"story\":\"not a story\"," + at), 400))
                .as("a story id of no form")
                .isEqualTo("InvalidName");
        assertThat(title(preview("", "{\"inputs\":{\"issueOrder\":[\"AA1\",\"AA2\"]}," + at), 400))
                .as("an order naming an issue outside the plan and the preview")
                .isEqualTo("InvalidInput");
        assertThat(title(preview("", "{\"inputs\":{\"seen\":{\"revision\":1}}," + at), 400))
                .as("inputs that name a revision")
                .isEqualTo("InvalidSettings");
        assertThat(title(preview("", "{" + at), 400)).as("no inputs").isEqualTo("InvalidSettings");
        assertThat(title(preview("", "{\"inputs\":{},\"more\":1," + at), 400))
                .as("a member not described")
                .isEqualTo("InvalidSettings");
        assertThat(title(preview("?placements=maybe", "{\"inputs\":{}," + at), 400))
                .as("a placements value other than true or false")
                .isEqualTo("InvalidName");
    }

    private MockHttpServletResponse preview(final String query, final String body)
            throws Exception {
        return mvc.perform(
                        post(plan() + "/preview" + query)
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    @Test
    void thePersonRenamesThePlanTheySawAndEveryReadNamesItWithoutTheBoardOrWindowsTold()
            throws Exception {
        // Harm: the person's name is lost on the next read, or a rename reads the board or makes
        // the
        // windows read it.
        json(start(), 200);
        final JsonNode before = json(read(plan()), 200);
        assertThat(before.has("name")).as("a plan never named answers none").isFalse();
        final long seen = before.path("revision").asLong();
        announced.clear();

        final JsonNode renamed =
                json(
                        rename(
                                "{\"name\":\" The host round \",\"seen\":{\"revision\":"
                                        + seen
                                        + "}}"),
                        200);

        assertThat(renamed.path("name").asString())
                .as("the name answered")
                .isEqualTo("The host round");
        assertThat(renamed.path("revision").asLong()).as("one revision on").isEqualTo(seen + 1);
        assertThat(renamed.has("placements")).as("no placements answered").isFalse();
        assertThat(json(read(plan()), 200).path("name").asString())
                .as("the name read")
                .isEqualTo("The host round");
        assertThat(board.revision().value()).as("the board's revision").isEqualTo("board@1");
        assertThat(announced).as("no window told").isEmpty();
    }

    @Test
    void aRenameOfNoPlanOnAStaleRevisionWithANameOutsideItsRulesOrOfAnotherShapeIsRefused()
            throws Exception {
        // Harm: a name lands on a plan the person never saw, on what they never sent, or on no
        // line.
        assertThat(title(rename("{\"name\":\"A\",\"seen\":{\"revision\":1}}"), 404))
                .as("a rename of no plan")
                .isEqualTo("NoPlan");
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";

        assertThat(
                        title(
                                rename(
                                        "{\"name\":\"A\",\"seen\":{\"revision\":"
                                                + (seen + 5)
                                                + "}}"),
                                409))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        assertThat(title(rename("{\"name\":\"   \"" + at), 400))
                .as("only blanks")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"" + "a".repeat(121) + "\"" + at), 400))
                .as("too long")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"two\\nlines\"" + at), 400))
                .as("a line break")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"a\\tb\"" + at), 400))
                .as("a tab")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"a\\u2028b\"" + at), 400))
                .as("a line separator")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"a\\ud800b\"" + at), 400))
                .as("a lone surrogate")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"" + "\\ud83d\\ude00".repeat(121) + "\"" + at), 400))
                .as("121 code points")
                .isEqualTo("InvalidInput");
        assertThat(title(rename("{\"name\":\"A\",\"more\":1" + at), 400))
                .as("a member not described")
                .isEqualTo("InvalidSettings");
        assertThat(title(rename("{\"seen\":{\"revision\":" + seen + "}}"), 400))
                .as("no name")
                .isEqualTo("InvalidSettings");
        assertThat(json(read(plan()), 200).path("revision").asLong())
                .as("nothing renamed")
                .isEqualTo(seen);
        assertThat(
                        json(rename("{\"name\":\"" + "\\ud83d\\ude00".repeat(120) + "\"" + at), 200)
                                .path("name")
                                .asString()
                                .codePointCount(0, 240))
                .as("120 code points, 240 UTF-16 units, taken")
                .isEqualTo(120);
    }

    @Test
    void aVariantIsKeptReadTakenOverAndRemovedAsTheDescriptionSays() throws Exception {
        // Harm: the window cannot read back what the person kept, or a take-over leaves the plan
        // as it was while the answer says it changed.
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = "\"seen\":{\"revision\":" + seen + "}}";
        announced.clear();

        final JsonNode kept =
                json(
                        variant(
                                put(plan() + "/variants"),
                                "{\"name\":\"Friday / two\",\"inputs\":{\"wip\":2}," + at),
                        200);

        assertThat(kept.path("name").asString()).as("its name").isEqualTo("Friday / two");
        assertThat(kept.path("revision").asLong()).as("computed at").isEqualTo(seen);
        assertThat(kept.path("inputs").path("wip").asLong()).as("the input given").isEqualTo(2);
        assertThat(kept.path("inputs").path("usage").path("tokens").asLong())
                .as("an input left out is the plan's own")
                .isEqualTo(600_000_000L);
        assertThat(kept.path("estimates").toString())
                .as("the estimates used")
                .isEqualTo("[{\"issue\":\"AA1\",\"estimate\":60,\"source\":\"TRACKER\"}]");
        assertThat(kept.path("ends")).as("each story's ends").hasSize(1);
        assertThat(kept.path("ends").get(0).path("story").asString())
                .as("the story")
                .isEqualTo("ST1");
        assertThat(kept.path("calibration").path("source").asString())
                .as("its calibration")
                .isEqualTo("NONE");
        final JsonNode page = json(read(plan() + "/variants"), 200);
        assertThat(page.path("variants")).as("the variants read").containsExactly(kept);
        assertThat(page.has("next")).as("no further page").isFalse();
        assertThat(json(read(plan() + "/variants?after=Friday / two"), 200).path("variants"))
                .as("after the last")
                .isEmpty();
        assertThat(announced).as("no window told of a change that is none").isEmpty();

        final JsonNode placed =
                json(
                        variant(
                                post(plan() + "/variants/take"),
                                "{\"name\":\"Friday / two\"," + at),
                        200);

        assertThat(placed.path("revision").asLong()).as("a new revision").isGreaterThan(seen);
        assertThat(placed.path("placements")).as("the placements").isNotEmpty();
        assertThat(announced).as("the project is told").contains("project");
        final JsonNode events = json(read(plan() + "/events?since=" + (seen + 1)), 200);
        assertThat(events.path("events").get(0).path("change").path("variant").asString())
                .as("the variant the event names")
                .isEqualTo("Friday / two");

        assertThat(remove("Friday / two").getStatus()).as("removed").isEqualTo(204);
        assertThat(json(read(plan() + "/variants"), 200).path("variants"))
                .as("the variants left")
                .isEmpty();
    }

    @Test
    void aVariantOfAnotherShapeNameRevisionOrPlanIsRefusedWithItsLimits() throws Exception {
        // Harm: the window cannot tell why nothing was kept, or something is kept that was never
        // sent.
        final String first = "{\"name\":\"A\",\"seen\":{\"revision\":1}}";
        assertThat(title(variant(put(PLANS + "/no-such-plan/variants"), first), 404))
                .as("of no plan")
                .isEqualTo("NoPlan");
        json(start(), 200);
        final long seen = json(read(plan()), 200).path("revision").asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";
        final String variants = plan() + "/variants";

        assertThat(
                        title(
                                variant(
                                        put(variants),
                                        "{\"name\":\"A\",\"seen\":{\"revision\":"
                                                + (seen + 5)
                                                + "}}"),
                                409))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        for (final String wrong :
                List.of(
                        "{\"name\":\"A\",\"more\":1" + at,
                        "{\"name\":\"A\",\"inputs\":null" + at,
                        "{\"name\":\"A\",\"inputs\":{\"wip\":0}" + at,
                        "{\"name\":\"A\",\"inputs\":{\"seen\":{}}" + at,
                        "{\"inputs\":{}" + at)) {
            assertThat(title(variant(put(variants), wrong), 400))
                    .as("%s", wrong)
                    .isEqualTo("InvalidSettings");
        }
        assertThat(title(variant(put(variants), "{\"name\":\"a\\tb\"" + at), 400))
                .as("a name against the rules")
                .isEqualTo("InvalidInput");
        assertThat(
                        title(
                                variant(
                                        put(variants),
                                        "{\"name\":\"A\",\"inputs\":{\"subAgents\":{\"alpha\":5}}"
                                                + at),
                                400))
                .as("too many sub-agents")
                .isEqualTo("InvalidInput");
        assertThat(title(variant(post(variants + "/take"), "{\"name\":\"A\"" + at), 404))
                .as("a take-over of a name not kept")
                .isEqualTo("NoVariant");
        assertThat(title(remove("A"), 404)).as("a removal of one").isEqualTo("NoVariant");
        assertThat(title(read(variants + "?after="), 400)).as("no name").isEqualTo("InvalidName");
        for (int each = 0; each < 10; each++) {
            json(variant(put(variants), "{\"name\":\"" + each + "\"" + at), 200);
        }
        final JsonNode limit = json(variant(put(variants), "{\"name\":\"A\"" + at), 409);
        assertThat(limit.path("title").asString()).as("an eleventh").isEqualTo("VariantLimit");
        assertThat(limit.path("parameters").path("most").asLong()).as("the most").isEqualTo(10);
        // As long as a body may be, it is longer with what the variant holds beside its inputs.
        final String opening =
                "{\"name\":\"0\",\"inputs\":{\"usage\":{\"tokens\":1,\"perModel\":{\"";
        final String closing = "\":1000}}}" + at;
        final String model = "m".repeat(SentBody.MOST - opening.length() - closing.length());
        final JsonNode large = json(variant(put(variants), opening + model + closing), 400);
        assertThat(large.path("title").asString()).as("a long one").isEqualTo("VariantTooLarge");
        assertThat(large.path("parameters").path("most").asLong())
                .as("the most bytes")
                .isEqualTo(65536);
    }

    private MockHttpServletResponse variant(
            final org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder call,
            final String body)
            throws Exception {
        return mvc.perform(
                        call.contentType("application/json").content(body).with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse remove(final String name) throws Exception {
        return mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                        plan() + "/variants")
                                .queryParam("name", name)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse rename(final String body) throws Exception {
        return mvc.perform(
                        put(plan() + "/name")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse inputs(final String body) throws Exception {
        return mvc.perform(
                        patch(plan() + "/inputs")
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
        return start("ST1");
    }

    /**
     * Starts a story's work through its Start, then orders it into a plan of its own, as the
     * release of the plan's draft does.
     */
    private MockHttpServletResponse start(final String story) throws Exception {
        final MockHttpServletResponse started = startWork(story);
        if (started.getStatus() == 200) {
            final String plan = "plan-" + story.toLowerCase(java.util.Locale.ROOT);
            // The release writes the plan's mark on its issues before the plan runs.
            final List<String> marked = board.story(story).orElseThrow().issues();
            final String mark = projects.host() + "/" + plan;
            board =
                    new Board(
                            board.revision(),
                            board.workflow(),
                            board.stories(),
                            board.issues().stream()
                                    .map(i -> marked.contains(i.id()) ? i.withPlan(mark) : i)
                                    .toList(),
                            board.repositories());
            final org.fuin.porelo.planner.core.WorkRun work = projects.work("project");
            final org.fuin.porelo.planner.core.work.Run run =
                    java.util.Objects.requireNonNull(work.work(story), "the story's run");
            // A release orders a run of its own; the run of no plan the Start made ends first.
            work.stop(story, run.id());
            work.order(
                    story,
                    run.to(),
                    new org.fuin.porelo.planner.core.WorkOrder.Decision(
                            run.mode(),
                            org.fuin.porelo.planner.store.Basis.of(board),
                            null,
                            "",
                            run.readingRounds(),
                            null),
                    org.fuin.porelo.planner.core.work.Start.into(plan));
        }
        return started;
    }

    /** Starts a story's work through its Start alone. */
    private MockHttpServletResponse startWork(final String story) throws Exception {
        return mvc.perform(
                        post("/projects/project/stories/" + story + "/work")
                                .contentType("application/json")
                                .content(
                                        START.replace("\"ST1\"", "\"" + story + "\"")
                                                .replace(
                                                        "\"seen\":\"SEEN\"",
                                                        "\"seen\":" + Seens.of(board)))
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    /**
     * The path of the project's newest plan as its list names it, or of a plan it does not hold
     * while it has none.
     */
    private String plan() throws Exception {
        final JsonNode listed = json(read(PLANS), 200).path("plans");
        return listed.isEmpty()
                ? PLANS + "/no-such-plan"
                : PLANS + "/" + listed.get(listed.size() - 1).path("id").asString();
    }

    private MockHttpServletResponse end(final String body) throws Exception {
        return mvc.perform(
                        post(plan() + "/end")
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
