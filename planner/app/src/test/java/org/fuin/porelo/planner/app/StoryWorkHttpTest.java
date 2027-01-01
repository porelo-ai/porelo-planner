package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.BoardAssistant;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StoryWorkHttpTest {

    /** The project's work rules. */
    private Work work =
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
    private static final String BASE = "/projects/project/stories/ST1";
    private static final String MINIMAL =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;
    private static final String SELECTED =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN",
             "repositories":[{"repository":"alpha","issues":["AA1","AA1.1"],
              "main":{"name":"main","role":{"name":"author"},"agent":"codex","model":"model-a",
                      "brief":"Build {story}: {issues}; {tasks}"}}],
             "comment":"Keep the proposal.","readingRounds":2,"issueReadingRounds":[{"issue":"AA1.1","rounds":3}]}
            """;
    private @Nullable RuntimeException failure;
    private MockMvc mvc;
    private Projects projects;
    private String projectFile = "";
    private Board board;

    @BeforeEach
    void serveAFakeBoardThroughTheRealControllerAndAdvice() {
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
                                        null)),
                        List.of(
                                new Issue(
                                        "AA1", "alpha", "Parent", "Backlog", null, List.of(), null,
                                        null, ""),
                                new Issue(
                                        "AA1.1",
                                        "alpha",
                                        "Child",
                                        "Backlog",
                                        null,
                                        List.of(),
                                        "AA1",
                                        null,
                                        "**What must be true.** Keep the data.\n\nNotes")),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha")));
        final PlanningStore store =
                new PlanningStore() {
                    /** Supplies the immutable board or the scenario's refusal. */
                    @Override
                    public Board board() {
                        if (failure != null) {
                            throw failure;
                        }
                        return board;
                    }

                    /** Preserves the board because preparing work never saves it. */
                    @Override
                    public Board refresh() {
                        return board();
                    }
                };
        projects = TestProjects.of(Openers.ruled(() -> store, () -> work, () -> projectFile));
        projects.tools(TestProjects.RELEASED);
        projects.put("project", "https://example.org/p/project.git", null);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                RunOperations.over(projects, changes))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @Test
    void theWorkRulesAreAnsweredSoundOnesWithTheFaultsOfTheOthersAndTheBoardNamesNeither()
            throws Exception {
        // Harm: a start offered by a rule that cannot be followed, or a project's board read as
        // faulty for a rule only a start needs.
        final WorkRule sound = work.rules().get("Building");
        work =
                new Work(
                        Map.of("Building", sound, "Elsewhere", sound),
                        List.of("stories/work.yml: role x: end is missing"));

        final JsonNode rules =
                json(
                        mvc.perform(get("/projects/project/work/rules").with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse(),
                        200);

        assertThat(rules.propertyNames())
                .as("the answer's members")
                .containsExactlyInAnyOrder("rules", "faults");
        assertThat(rules.get("rules").size()).as("the sound rule alone").isEqualTo(1);
        assertThat(rules.get("rules").get(0).get("state").asString())
                .as("the state it works in")
                .isEqualTo("Building");
        assertThat(rules.get("rules").get(0).get("per").asString())
                .as("one task for each repository")
                .isEqualTo("repository");
        assertThat(rules.get("rules").get(0).get("then").isNull())
                .as("no work after it, said as null")
                .isTrue();
        assertThat(rules.get("rules").get(0).get("models").get("codex").asString())
                .as("the model of its agent")
                .isEqualTo("model-a");
        assertThat(rules.get("faults").toString())
                .as("the fault read and the rule of no state of the workflow")
                .contains("role x: end is missing", "Elsewhere");
        final JsonNode workflow =
                json(
                        mvc.perform(get("/projects/project/workflow").with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse(),
                        200);
        assertThat(workflow.has("work")).as("the workflow names no work rule").isFalse();
        assertThat(workflow.get("faults").size()).as("the board is without fault").isZero();
    }

    @Test
    void theWindowsExactBodiesProduceAProposalAndStartArguments() throws Exception {
        // Misreading the window's body can launch the wrong participant or lose its work.
        final JsonNode proposal = json(call(BASE + "/proposal", "{\"to\":\"Building\"}"), 200);
        assertThat(proposal.propertyNames())
                .as("the window reads the proposal directly")
                .containsExactlyInAnyOrder(
                        "modes",
                        "repositories",
                        "coordinator",
                        "comment",
                        "readingRounds",
                        "issueReadingRounds",
                        "revision",
                        "manual",
                        "held",
                        "noModel",
                        "releaseRepositories",
                        "wholeProject");
        assertThat(proposal.at("/repositories/0/issues"))
                .as("the repository names the issue and its sub-issue")
                .extracting(JsonNode::asString)
                .containsExactly("AA1", "AA1.1");
        final JsonNode order = json(call(BASE + "/work", SELECTED), 200);
        assertThat(order.propertyNames())
                .as("the response is an order, not a fabricated running record")
                .containsExactlyInAnyOrder("revision", "tasks", "starts");
        assertThat(order.get("tasks").size()).as("one task for the repository").isEqualTo(1);
        assertThat(order.get("tasks").get(0).propertyNames())
                .as("each entry is the complete Start argument record")
                .containsExactlyInAnyOrder(
                        "offer",
                        "repository",
                        "repositoryKey",
                        "issues",
                        "kind",
                        "role",
                        "opensTerminal",
                        "agent",
                        "model",
                        "chosenBy",
                        "mode",
                        "prompt",
                        "screenGiven",
                        "rights",
                        "readLanded",
                        "projectServices");
        assertThat(order.get("tasks").get(0).get("prompt").asString())
                .as("the operator's comment and the sub-issue's text reach the task")
                .contains("Keep the proposal.", "Keep the data.", "Notes");
        assertThat(order.get("revision").asString())
                .as("no store revision changes")
                .isEqualTo("board@1");
        assertThat(board.stories().getFirst().state()).as("no story moves").isEqualTo("Backlog");
        assertThat(json(call(BASE + "/work", replacing(MINIMAL)), 200).get("tasks").size())
                .as("omitted repositories and limits use the recomputed proposal")
                .isEqualTo(1);
    }

    @Test
    void theServedProposalNamesTheIssuesAPersonWorksAndGivesThemNoTask() throws Exception {
        // A task served for a person's issue would put an agent on the work they are doing.
        final Story story = board.stories().getFirst();
        board =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        List.of("AA1", "BB1"),
                                        story.description(),
                                        story.link())),
                        java.util.stream.Stream.concat(
                                        board.issues().stream(),
                                        java.util.stream.Stream.of(
                                                new Issue(
                                                        "BB1",
                                                        "alpha",
                                                        "A person's",
                                                        "Backlog",
                                                        null,
                                                        List.of(),
                                                        null,
                                                        null,
                                                        "",
                                                        Worker.MANUAL,
                                                        Risk.ORDINARY)))
                                .toList(),
                        board.repositories());

        final JsonNode proposal = json(call(BASE + "/proposal", "{\"to\":\"Building\"}"), 200);

        assertThat(proposal.get("manual").toString())
                .as("the person's issue is named")
                .isEqualTo("[\"BB1\"]");
        assertThat(proposal.at("/repositories/0/issues").toString())
                .as("no task names it")
                .isEqualTo("[\"AA1\",\"AA1.1\"]");
        final JsonNode order = json(call(BASE + "/work", MINIMAL), 200);
        for (final JsonNode task : order.get("tasks")) {
            assertThat(task.get("issues").toString())
                    .as("no task of the order names the person's issue")
                    .doesNotContain("BB1");
        }
    }

    @Test
    void theAssistantIsOneTaskOverEveryRepositoryThatHoldsNoRight() throws Exception {
        // An assistant that named a repository would start in one checkout and miss the others.
        final JsonNode started =
                json(
                        call(
                                "/projects/project/assistant",
                                "{\"words\":\"Let people tag stories\"}"),
                        200);
        final JsonNode task = started.get("task");
        assertThat(started.get("start").get("offer").asString())
                .as("the answer names what became of the start of that offer")
                .isEqualTo(task.get("offer").asString());

        assertThat(task.propertyNames())
                .as(
                        "a Start argument record without a repository, a file it hands back or"
                                + " readOnly, which Start refuses beside allRepositories")
                .containsExactlyInAnyOrder(
                        "offer",
                        "issues",
                        "kind",
                        "opensTerminal",
                        "agent",
                        "model",
                        "chosenBy",
                        "mode",
                        "prompt",
                        "screenGiven",
                        "allRepositories",
                        "rights",
                        "readLanded",
                        "projectServices");
        assertThat(
                        List.of(
                                task.get("kind").asString(),
                                task.get("mode").asString(),
                                task.get("agent").asString(),
                                task.get("model").asString()))
                .as("a conversation with the rule's agent")
                .containsExactly("assistant", "AGENT", "codex", "model-a");
        assertThat(
                        List.of(
                                task.get("rights").toString(),
                                task.get("readLanded").toString(),
                                task.get("projectServices").asBoolean(),
                                task.get("allRepositories").asBoolean()))
                .as("every repository read only, with the project's services, and no right")
                .containsExactly("[]", "[]", true, true);
        assertThat(task.get("issues").size()).as("no issue is the assistant's").isZero();
        assertThat(task.get("prompt").asString())
                .as("the brief names both repositories and the person's words")
                .contains("/workspace/project/", "/workspace/alpha/", "Let people tag stories");
        assertThat(board.stories()).as("nothing on the board changes").hasSize(1);
        // Harm: an assistant whose offer is not noted is no assistant of the person to its calls.
        assertThat(projects.work("project").snapshot().boardAssistants())
                .as("the offer answered is noted")
                .containsOnlyKeys(task.get("offer").asString());
    }

    @Test
    void aFileThatDoesNotReleaseTheToolsRefusesTheStartWithTheLinesItLacks() throws Exception {
        // Harm: the person starts an assistant that can change nothing, or is not told why.
        projects.tools(released(new ToolReleases.Answer.NotReleased("planner", "getOutline")));
        projectFile = "tools:\n  other: {tools: [x]}\n";

        final JsonNode lines = json(lines(), 200);
        final JsonNode refused =
                json(call("/projects/project/assistant", "{\"words\":\"An idea\"}"), 400);

        assertThat(lines.get("projectFileLines").get(0).asString())
                .as("the first line lacking")
                .isEqualTo("signed: [planner]");
        assertThat(refused.get("title").asString()).isEqualTo("ProjectFileLacks");
        assertThat(refused.at("/parameters/projectFileLines"))
                .as("the same lines")
                .isEqualTo(lines.get("projectFileLines"));
        assertThat(projects.work("project").snapshot().boardAssistants())
                .as("nothing recorded")
                .isEmpty();
    }

    @Test
    void theProjectsWordsForAPreAnalysisAreAnsweredAsTheFileGivesThem() throws Exception {
        // Harm: the window opens the start with other words than the project decided.
        assertThat(json(lines(), 200).has("preAnalysisWords")).as("no words given").isFalse();
        work =
                new Work(
                        work.rules(),
                        work.faults(),
                        work.roles(),
                        work.plan(),
                        work.analysis(),
                        work.deputy(),
                        work.watch(),
                        work.assistant(),
                        "Talk of {story}.");
        assertThat(json(lines(), 200).path("preAnalysisWords").asString())
                .as("the words, the variable kept")
                .isEqualTo("Talk of {story}.");
    }

    @Test
    void whatCannotBeReadIsNeverAnsweredAsNothingLacking() throws Exception {
        // Harm: the window says all is there, and the start then fails, or the file is unread.
        projects.tools(released(new ToolReleases.Answer.NotJudged("Porelo did not answer.")));
        assertThat(json(lines(), 503).at("/parameters/view").asString())
                .as("Porelo silent")
                .isEqualTo("assistant");

        projects.tools(released(new ToolReleases.Answer.NotReleased("planner", null)));
        projectFile = "tools: [";
        assertThat(json(lines(), 503).get("title").asString())
                .as("a file that is no YAML")
                .isEqualTo("ViewUnavailable");
    }

    @Test
    void toolsOnlyTheOwnRepositorysFileNamesAreToldAsMissingInTheFilePoreloStartsBy()
            throws Exception {
        // Harm: Porelo starts by the organization's file, and the person is told that nothing
        // lacks.
        projectFile =
                "signed: [planner]\ntools:\n  planner: {tools: ["
                        + String.join(", ", BoardAssistant.OPERATIONS)
                        + "]}\n";

        projects.tools(released(new ToolReleases.Answer.NotReleased("planner", null)));
        assertThat(json(lines(), 503).get("detail").asString())
                .as("no tool of the planner")
                .contains("does not list planner under signed")
                .contains("organization's file")
                .endsWith("took its last change.");

        projects.tools(
                released(new ToolReleases.Answer.NotReleased("planner", "applyBoardChange")));
        assertThat(json(lines(), 503).get("detail").asString())
                .as("one tool")
                .contains("does not release applyBoardChange of planner")
                .endsWith("took its last change.");
    }

    private static org.fuin.porelo.planner.core.ToolCheck released(
            final ToolReleases.Answer answer) {
        return new org.fuin.porelo.planner.core.ToolCheck((project, tools) -> answer);
    }

    @Test
    void theAssistantTakesTheAgentAndModelThePersonChoseAndRefusesAnAgentNoRuleOffers()
            throws Exception {
        // Harm: the form's choice is dropped, or an agent the project never allowed is started.
        final JsonNode chosen =
                json(
                        call(
                                "/projects/project/assistant",
                                "{\"words\":\"An idea\",\"agent\":\"codex\",\"model\":\"mine\"}"),
                        200);
        assertThat(
                        List.of(
                                chosen.get("task").get("agent").asString(),
                                chosen.get("task").get("model").asString()))
                .as("the person's choice")
                .containsExactly("codex", "mine");

        assertThat(
                        json(
                                        call(
                                                "/projects/project/assistant",
                                                "{\"words\":\"An idea\",\"agent\":\"rogue\",\"model\":\"x\"}"),
                                        400)
                                .get("type")
                                .asString())
                .as("refused before anything is recorded")
                .isEqualTo("urn:porelo-planner:InvalidSettings");
    }

    @Test
    void theAssistantsWordsAreCheckedAndAnUnknownProjectIsNotFound() throws Exception {
        // Unchecked words would start an agent with no topic, or a body of any size.
        for (final String body :
                List.of(
                        "{\"words\":\"\"}",
                        "{\"words\":\" \\n \"}",
                        "{\"words\":\"" + "x".repeat(4001) + "\"}",
                        "{\"words\":1}",
                        "{\"words\":\"An idea\",\"agent\":\"\"}",
                        "{\"words\":\"An idea\",\"model\":\" \"}",
                        "{\"words\":\"An idea\",\"agent\":1}",
                        "{\"words\":\"An idea\",\"agent\":\"" + "a".repeat(129) + "\"}",
                        "{\"words\":\"An idea\",\"model\":\"a\\u0007b\"}",
                        "{\"words\":\"An idea\",\"repository\":\"alpha\"}",
                        "[]",
                        "{\"words\":\"" + "x".repeat(70000) + "\"}")) {
            assertThat(json(call("/projects/project/assistant", body), 400).get("type").asString())
                    .as("the refusal of %s", body.length() > 80 ? body.length() + " chars" : body)
                    .isEqualTo("urn:porelo-planner:InvalidSettings");
        }
        assertThat(
                        json(call("/projects/other/assistant", "{\"words\":\"An idea\"}"), 404)
                                .get("type")
                                .asString())
                .as("a project the planner does not hold")
                .isEqualTo("urn:porelo-planner:NoSuchProject");
        assertThat(json(call("/projects/BAD%20name/assistant", "{"), 400).get("type").asString())
                .as("the path is checked before the body, as every work call does")
                .isEqualTo("urn:porelo-planner:InvalidName");
    }

    @Test
    void aDatedWordForTheAssistantIsRefusedAndOneNamingWhoAskedIsOfferedOnlyConfirmed()
            throws Exception {
        // Harm: an assistant seeds the board with history or who asked, unseen by the person.
        final JsonNode dated =
                json(
                        call(
                                "/projects/project/assistant",
                                "{\"words\":\"Tag stories\\nAs discussed on November 26.\"}"),
                        422);
        assertThat(
                        List.of(
                                dated.path("title").asString(),
                                dated.at("/parameters/item").asString(),
                                dated.at("/parameters/part").asString(),
                                dated.at("/parameters/line").asString()))
                .as("the dated line named")
                .containsExactly("TextDated", "new", "words", "2");
        final String asked = "{\"words\":\"Tag stories, at the request of a reviewer.\"";
        assertThat(
                        json(call("/projects/project/assistant", asked + "}"), 409)
                                .at("/parameters/warnings/0")
                                .asString())
                .as("the line naming who asked")
                .isEqualTo("words line 1: Tag stories, at the request of a reviewer.");
        assertThat(
                        json(call("/projects/project/assistant", asked + ",\"confirm\":true}"), 200)
                                .path("task")
                                .path("kind")
                                .asString())
                .as("the confirmed words taken")
                .isEqualTo("assistant");
    }

    @Test
    void aHarmTasksRuleEffortIsProposedAndStartedAndAChangedOneReachesStartInstead()
            throws Exception {
        // The planner starting another effort than the rule set or the person chose.
        harm();
        final JsonNode proposal = json(call(BASE + "/proposal", "{\"to\":\"Building\"}"), 200);
        assertThat(proposal.at("/repositories/0/main/effort").asString())
                .as("the rule's effort for harm is proposed for the main")
                .isEqualTo("max");
        assertThat(proposal.at("/repositories/0/main/chosenBy").asString())
                .as("with where the choice came from")
                .isEqualTo("Building, risk harm");
        final JsonNode kept = json(call(BASE + "/work", withMain(",\"effort\":\"max\"")), 200);
        assertThat(kept.at("/tasks/0/effort").asString())
                .as("the effort sent back is the one Start gets")
                .isEqualTo("max");
        assertThat(kept.at("/tasks/0/chosenBy").asString())
                .as("Start is told where the choice came from")
                .isEqualTo("Building, risk harm");
        final JsonNode changed =
                json(
                        call(
                                BASE + "/work",
                                replacing(withMain(",\"effort\":\"low\",\"chosenBy\":\"Forged\""))),
                        200);
        assertThat(changed.at("/tasks/0/effort").asString())
                .as("an effort the person changed reaches Start")
                .isEqualTo("low");
        assertThat(changed.at("/tasks/0/chosenBy").asString())
                .as("a chosenBy sent back is not taken")
                .isEqualTo("Building, risk harm");
        assertThat(
                        json(call(BASE + "/work", replacing(withMain(""))), 200)
                                .at("/tasks/0")
                                .has("effort"))
                .as("a main sent back without an effort starts with none")
                .isFalse();
    }

    @Test
    void theProposalOffersTheRulesAgentsInItsOrderAndAnOfferSentBackIsNotTaken() throws Exception {
        // The window preselects from this list; without it, or in another order, it preselects an
        // agent that cannot work on the machine or passes over the one the rule prefers.
        final WorkRule rule = work.rules().get("Building");
        final Map<String, String> models = new LinkedHashMap<>();
        models.put("codex", "model-a");
        models.put("claude", "model-c");
        work =
                new Work(
                        Map.of(
                                "Building",
                                new WorkRule(
                                        rule.from(),
                                        rule.done(),
                                        rule.then(),
                                        rule.blocked(),
                                        rule.per(),
                                        rule.modes(),
                                        rule.order(),
                                        models,
                                        rule.role())),
                        List.of());
        final JsonNode proposal = json(call(BASE + "/proposal", "{\"to\":\"Building\"}"), 200);
        assertThat(proposal.at("/repositories/0/main/offered").toString())
                .as("every offered agent with its model, in the rule's order, the proposed first")
                .isEqualTo(
                        "[{\"agent\":\"codex\",\"model\":\"model-a\"},"
                                + "{\"agent\":\"claude\",\"model\":\"model-c\"}]");
        final String forgedOffer = ",\"offered\":[{\"agent\":\"forged\",\"model\":\"x\"}]";
        final JsonNode refused =
                json(
                        call(
                                BASE + "/work",
                                withMain(forgedOffer)
                                        .replace(
                                                "\"role\":{\"name\":\"author\"},\"agent\":\"codex\",\"model\":\"model-a\"",
                                                "\"role\":{\"name\":\"author\"},\"agent\":\"forged\",\"model\":\"x\"")),
                        400);
        assertThat(refused.get("type").asString())
                .as(
                        "an agent the rule does not offer is refused, whatever offered list is sent back")
                .isEqualTo("urn:porelo-planner:WorkNotAllowed");
        final JsonNode order = json(call(BASE + "/work", withMain(forgedOffer)), 200);
        assertThat(order.at("/tasks/0/agent").asString())
                .as("an offered list sent back changes nothing that starts")
                .isEqualTo("codex");
        final JsonNode work =
                JSON.readTree(
                        mvc.perform(get(BASE + "/work").with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        assertThat(work.at("/work/repositories/0/main").has("offered"))
                .as("the run records no offered list, neither the rule's nor one sent back")
                .isFalse();
        assertThat(work.at("/work/repositories/0/main/agent").asString())
                .as("the run is read back")
                .isEqualTo("codex");
    }

    @Test
    void anEffortThatIsNoStringOrNoSoundNameIsRefusedAndStartsNothing() throws Exception {
        // A name reaching the planner's Start unchecked.
        harm();
        for (final String effort :
                List.of(
                        ",\"effort\":\"\"",
                        ",\"effort\":\"  \"",
                        ",\"effort\":\"high\\u0001\"",
                        ",\"effort\":\"high\\u2028\"",
                        ",\"effort\":\"" + "x".repeat(WorkRule.LONGEST + 1) + "\"",
                        ",\"effort\":3",
                        ",\"effort\":[\"high\"]",
                        ",\"chosenBy\":3",
                        ",\"offered\":3")) {
            final MockHttpServletResponse response = call(BASE + "/work", withMain(effort));
            assertThat(response.getStatus()).as("refused: %s", effort).isEqualTo(400);
            assertThat(response.getContentAsString())
                    .as("no task is offered: %s", effort)
                    .doesNotContain("\"tasks\"");
        }
    }

    /** {@link #SELECTED} with these members added to its main. */
    /** Names the run whose unstarted offers a repeated Start replaces, as the board reports it. */
    private String replacing(final String body) throws Exception {
        final String run =
                JSON.readTree(
                                mvc.perform(get(BASE + "/work").with(PersonCalls.mvc()))
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .at("/work/run")
                        .asString();
        return body.substring(0, body.lastIndexOf('}')) + ",\"replaces\":\"" + run + "\"}";
    }

    private static String withMain(final String members) {
        return SELECTED.replace(
                "\"brief\":\"Build {story}: {issues}; {tasks}\"}",
                "\"brief\":\"Build {story}: {issues}; {tasks}\"" + members + "}");
    }

    /** Makes both issues harm and gives the rule an effort for harm. */
    private void harm() {
        final WorkRule rule = work.rules().get("Building");
        work =
                new Work(
                        Map.of(
                                "Building",
                                new WorkRule(
                                        rule.from(),
                                        rule.done(),
                                        rule.then(),
                                        rule.blocked(),
                                        rule.per(),
                                        rule.modes(),
                                        rule.order(),
                                        rule.models(),
                                        Map.of(Risk.HARM, new WorkRule.ForRisk(Map.of(), "max")),
                                        null,
                                        rule.role())),
                        List.of());
        board =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream()
                                .map(
                                        issue ->
                                                new Issue(
                                                        issue.id(),
                                                        issue.repository(),
                                                        issue.title(),
                                                        issue.state(),
                                                        issue.size(),
                                                        issue.blockedBy(),
                                                        issue.parent(),
                                                        issue.link(),
                                                        issue.text(),
                                                        issue.worker(),
                                                        Risk.HARM))
                                .toList(),
                        board.repositories());
    }

    @Test
    void forgedFactsChoicesAndLimitsAreRefusedAsTypedProblems() throws Exception {
        // A refused decision must not turn into successful or unreviewed work over HTTP.
        for (final String body :
                List.of(
                        SELECTED.replace("Build {story}", "Forged {story}"),
                        SELECTED.replace("\"readingRounds\":2", "\"readingRounds\":1.5"),
                        SELECTED.replace("\"readingRounds\":2", "\"readingRounds\":11"),
                        SELECTED.replace("\"rounds\":3", "\"rounds\":0"),
                        SELECTED.replace(
                                "\"issue\":\"AA1.1\",\"rounds\":3",
                                "\"issue\":\"ZZ9\",\"rounds\":3"))) {
            final JsonNode problem = json(call(BASE + "/work", body), 400);
            assertThat(problem.get("type").asString())
                    .as("semantic refusal type")
                    .isEqualTo("urn:porelo-planner:WorkNotAllowed");
            assertThat(problem.get("parameters").propertyNames())
                    .as("workflow context and safe reason")
                    .containsExactlyInAnyOrder("from", "to", "reason");
        }
        final JsonNode stale = json(call(BASE + "/work", MINIMAL.replace("SEEN", "STALE")), 409);
        assertThat(stale.at("/parameters/changed/0").asString())
                .as("the story changed since it was seen")
                .isEqualTo("ST1");
        // A stale decision must be told as stale, whatever else it holds, so the window reloads.
        for (final String rounds :
                List.of(
                        "\"readingRounds\":1.5",
                        "\"issueReadingRounds\":[{\"issue\":\"AA1\",\"rounds\":0.5}]")) {
            final JsonNode staleAnyway =
                    json(
                            call(
                                    BASE + "/work",
                                    MINIMAL.replace("SEEN", "STALE")
                                            .replace("}", "," + rounds + "}")),
                            409);
            assertThat(staleAnyway.get("title").asString())
                    .as("stale before a round count is judged: " + rounds)
                    .isEqualTo("ItemChanged");
        }
        failure = WorkRefusal.workRunning("ST1", List.of("main", "builder"));
        final JsonNode running = json(call(BASE + "/work", MINIMAL), 409);
        assertThat(running.at("/parameters/tasks").isArray())
                .as("task names keep their array type over HTTP")
                .isTrue();
        assertThat(running.at("/parameters/tasks/1").asString())
                .as("recorded task names survive the mapping")
                .isEqualTo("builder");
    }

    @Test
    void malformedOrOversizedBodiesAndPathDisagreementNeverEchoUncheckedText() throws Exception {
        // Parser messages and unchecked identifiers can expose private text in refusal parameters.
        for (final String malformed :
                List.of(
                        "{\"private-password\":",
                        "null",
                        "[]",
                        "{}",
                        "{} {}",
                        "{\"to\":false}",
                        "{\"to\":\"Building\",\"to\":\"Review\"}",
                        MINIMAL.replace(
                                "\"project\":\"project\"", "\"project\":\"private-password\""),
                        MINIMAL.replace("\"to\":\"Building\"", "\"to\":\"private-password\""),
                        MINIMAL.strip() + " ".repeat(65536),
                        // A role sent back is an object whose name the work rules define.
                        SELECTED.replace("{\"name\":\"author\"}", "\"author\""),
                        SELECTED.replace("{\"name\":\"author\"}", "{\"name\":7}"),
                        SELECTED.replace("{\"name\":\"author\"}", "{\"end\":\"push\"}"),
                        SELECTED.replace(
                                "{\"name\":\"author\"}", "{\"name\":\"private-password\"}"))) {
            final MockHttpServletResponse response = call(BASE + "/work", malformed);
            final JsonNode problem = json(response, 400);
            assertThat(problem.get("type").asString())
                    .as("unreadable work uses its own refusal")
                    .isEqualTo("urn:porelo-planner:InvalidSettings");
            assertThat(response.getContentAsString())
                    .as("fixed details exclude the parser's input")
                    .doesNotContain("private-password", "JsonParse", "NotACloneUrl");
        }
        final JsonNode badPath = json(call("/projects/BAD/stories/ST1/work", "{"), 400);
        assertThat(badPath.get("type").asString())
                .as("path validation precedes body refusal")
                .isEqualTo("urn:porelo-planner:InvalidName");
        assertThat(badPath.get("parameters").isEmpty())
                .as("an invalid project is never echoed")
                .isTrue();
        final JsonNode badStory = json(call("/projects/project/stories/-BAD/work", "{"), 400);
        assertThat(badStory.get("parameters").propertyNames())
                .as("only the checked project survives")
                .containsExactly("project");
        final MockHttpServletResponse privatePath =
                call("/projects/project/stories/-private-password/work", "{");
        assertThat(json(privatePath, 400).get("title").asString())
                .as("an invalid story path remains InvalidName")
                .isEqualTo("InvalidName");
        assertThat(privatePath.getContentAsString())
                .as("invalid story text never enters the full problem")
                .doesNotContain("private-password");
    }

    @Test
    void missingSubjectsAndStoreFailuresKeepTheirExistingProblems() throws Exception {
        // New endpoints must preserve failures without exposing store details.
        assertThat(
                        json(
                                        call(
                                                "/projects/unknown/stories/ST1/proposal",
                                                "{\"to\":\"Building\"}"),
                                        404)
                                .get("title")
                                .asString())
                .as("unknown project")
                .isEqualTo("NoSuchProject");
        assertThat(
                        json(
                                        call(
                                                "/projects/project/stories/ST9/proposal",
                                                "{\"to\":\"Building\"}"),
                                        404)
                                .at("/parameters/story")
                                .asString())
                .as("checked absent story")
                .isEqualTo("ST9");
        for (final RuntimeException refusal :
                List.of(
                        new StoreException.WorkflowMissing("alpha"),
                        new StoreException.CredentialRefused("alpha"),
                        new StoreException.Unreadable("alpha", "Unreadable"),
                        new StoreException.Unreachable("alpha", "Unreachable"))) {
            failure = refusal;
            final int status = refusal instanceof StoreException.Unreachable ? 504 : 502;
            assertThat(
                            json(call(BASE + "/proposal", "{\"to\":\"Building\"}"), status)
                                    .at("/parameters/repository")
                                    .asString())
                    .as("store failure names only its repository")
                    .isEqualTo("alpha");
        }
    }

    @Test
    void unsignedTaskCallsOrUnmarkedOnesRefuseBothOperationsBeforeTheRulesReadTheBody()
            throws Exception {
        // Work bodies of a caller that is not the person, nor a certified task, must never reach
        // the planning rules.
        for (final String operation : List.of("proposal", "work")) {
            for (final boolean tasks : List.of(false, true)) {
                final MockHttpServletRequestBuilder request =
                        post(BASE + "/" + operation)
                                .contentType("application/json")
                                .content("{private-password");
                if (tasks) {
                    request.with(PersonCalls.socket(PlannerSocket.TASKS))
                            .header("Authorization", "Bearer person");
                }
                final MockHttpServletResponse response =
                        mvc.perform(request).andReturn().getResponse();
                assertThat(response.getStatus()).as("authentication status").isEqualTo(401);
                assertThat(response.getContentAsByteArray())
                        .as("authentication refuses with an empty body")
                        .isEmpty();
            }
        }
    }

    @Test
    void mockModeServesTheOperationsThroughARealHttpServer() throws Exception {
        // Standalone controller tests cannot show that the executable wires the new operations.
        final Path runtime = RuntimeDirectories.create();
        try (ConfigurableApplicationContext context =
                PlannerApplication.run("--planner.runtime-directory=" + runtime, "--mock")) {
            final RuntimeDirectories.Address address = RuntimeDirectories.read(runtime);
            final String path = "/projects/any/stories/ST14";
            final HttpResponse<String> proposal =
                    http(address, "POST", path + "/proposal", "{\"to\":\"Implementing\"}");
            assertThat(proposal.statusCode())
                    .as("mock proposal over real HTTP: %s", proposal.body())
                    .isEqualTo(200);
            final String seen =
                    Seens.ofAnswer(http(address, "GET", "/projects/any/stories", null).body());
            final HttpResponse<String> order =
                    http(
                            address,
                            "POST",
                            path + "/work",
                            "{\"project\":\"any\",\"story\":\"ST14\",\"to\":\"Implementing\","
                                    + "\"mode\":\"AGENT\",\"seen\":"
                                    + seen
                                    + "}");
            assertThat(order.statusCode()).as("mock work order over real HTTP").isEqualTo(200);
            assertThat(JSON.readTree(order.body()).get("revision").asString())
                    .as("the mock revision stays unchanged")
                    .isEqualTo("mock@1");
        } finally {
            RuntimeDirectories.delete(runtime);
        }
    }

    /**
     * Posts a body, its {@code "seen":"SEEN"} standing for the versions of the board as it stands
     * and {@code "seen":"STALE"} for versions none of its items stands at.
     */
    private MockHttpServletResponse call(final String path, final String body) throws Exception {
        return mvc.perform(
                        post(path)
                                .contentType("application/json")
                                .content(
                                        body.replace(
                                                        "\"seen\":\"SEEN\"",
                                                        "\"seen\":" + Seens.of(board))
                                                .replace(
                                                        "\"seen\":\"STALE\"",
                                                        "\"seen\":" + Seens.stale(board)))
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    /** The lines the project file lacks for the assistant. */
    private MockHttpServletResponse lines() throws Exception {
        return mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                                        "/projects/project/assistant")
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus())
                .as("HTTP status with body %s", response.getContentAsString())
                .isEqualTo(status);
        assertThat(response.getContentType())
                .as("the documented content type")
                .startsWith(status == 200 ? "application/json" : "application/problem+json");
        return JSON.readTree(response.getContentAsString());
    }

    private static HttpResponse<String> http(
            final RuntimeDirectories.Address address,
            final String method,
            final String path,
            final String body)
            throws Exception {
        return PersonCalls.call(address, method, path, "application/json", body).send();
    }
}
