package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The new issue call as the window posts it: checked, saved through the store, refused by name. */
class IssuesEndpointTest {

    /** The project's work rules. */
    private Work work =
            new Work(
                    Map.of(
                            "Working",
                            new WorkRule(
                                    List.of("Idea"),
                                    "Backlog",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("build"),
                                    "Build",
                                    Map.of("agent", "model"),
                                    Roles.forRule(null, null))),
                    List.of());

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private final List<NewIssue> added = new ArrayList<>();

    private @Nullable RuntimeException failure;

    private Board current = board("r1");

    private boolean createsInState;

    private @Nullable RuntimeException moveFailure;

    private boolean setsLabels = true;

    private final List<Writes> moves = new ArrayList<>();

    private final List<Map<String, String>> raised = new ArrayList<>();

    private MockMvc mvc;

    private ChangesRegistry changes;

    private static Board board(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(
                        List.of("Idea", "Working", "Backlog", "Finished"),
                        List.of(),
                        List.of("Finished")),
                List.of(),
                List.of(),
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("porelo-store", "porelo-other")));
    }

    @BeforeEach
    void serve() throws Exception {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public boolean createsInState() {
                        return createsInState;
                    }

                    @Override
                    public boolean setsLabels() {
                        return setsLabels;
                    }

                    @Override
                    public Board save(final Revision revision, final Writes writes) {
                        if (!writes.priorities().isEmpty()) {
                            raised.add(writes.priorities());
                            return current;
                        }
                        if (moveFailure != null) {
                            throw moveFailure;
                        }
                        moves.add(writes);
                        current = withIssue("r3", writes.issues().get("CD03"), Worker.AGENT);
                        return current;
                    }

                    @Override
                    public NewIssue.Added createIssue(
                            final Revision revision, final NewIssue issue) {
                        if (failure != null) {
                            throw failure;
                        }
                        added.add(issue);
                        final List<Story> parents = current.stories();
                        current =
                                withIssue(
                                        "r2",
                                        createsInState && issue.state() != null
                                                ? issue.state()
                                                : "Idea",
                                        issue.worker());
                        if (issue.story() != null) {
                            final List<Story> stories =
                                    parents.stream()
                                            .map(
                                                    story ->
                                                            new Story(
                                                                    story.id(),
                                                                    story.title(),
                                                                    story.state(),
                                                                    story.priority(),
                                                                    null,
                                                                    List.of("CD03"),
                                                                    "",
                                                                    null))
                                            .toList();
                            current =
                                    new Board(
                                            current.revision(),
                                            current.workflow(),
                                            stories,
                                            current.issues(),
                                            current.repositories());
                        }
                        return new NewIssue.Added("CD03", current);
                    }
                };
        final Projects projects = TestProjects.of(Openers.ruled(() -> store, () -> work));
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(new BoardController(projects.tracker(), changes))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    private static Board withIssue(final String revision, final String state, final Worker worker) {
        final Board empty = board(revision);
        return new Board(
                empty.revision(),
                empty.workflow(),
                List.of(),
                List.of(
                        new Issue(
                                "CD03",
                                "porelo-other",
                                "T",
                                state,
                                null,
                                List.of(),
                                null,
                                null,
                                "W",
                                worker,
                                Risk.ORDINARY)),
                empty.repositories());
    }

    @Test
    void aNewIssueAnswersItsOwnAndItsNamedStorysVersions() throws Exception {
        // Harm: the next edit needs another read to learn the new issue's or its parent's version.
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Parent", "Idea", "High", null, List.of(), "",
                                        null)),
                        current.issues(),
                        current.repositories());
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                                                + "\"story\":\"ST1\",\"seen\":"
                                                + Seens.of(current)
                                                + "}"))
                .andExpect(status().isCreated())
                .andExpect(
                        jsonPath("$.versions.CD03")
                                .value(current.issue("CD03").orElseThrow().version().value()))
                .andExpect(
                        jsonPath("$.versions.ST1")
                                .value(current.story("ST1").orElseThrow().version().value()));
    }

    @Test
    void aNewOpenIssueAboveItsStorysPriorityRaisesTheStoryInTheSameSave() throws Exception {
        // Harm: a story left below an issue made in it through the planner, shown as a breach.
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Parent", "Idea", "Low", null, List.of(), "", null)),
                        current.issues(),
                        current.repositories());
        postIssue(
                        "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                                + "\"story\":\"ST1\",\"priority\":\"High\",\"seen\":"
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.raised[0]")
                                .value("ST1"));
        assertThat(raised)
                .as("the story raised to the issue's priority")
                .containsExactly(Map.of("ST1", "High"));

        raised.clear();
        postIssue(
                        "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                                + "\"story\":\"ST1\",\"priority\":\"Lowest\",\"seen\":"
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated())
                .andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                                        "$.raised")
                                .doesNotExist());
        assertThat(raised).as("an issue below its story raises nothing").isEmpty();
    }

    /** A board whose one story has the priority Low, on a tracker that takes so much. */
    private void aLowStory(final org.fuin.porelo.planner.store.Takes takes) {
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Parent", "Idea", "Low", null, List.of(), "", null)),
                        List.of(),
                        current.repositories(),
                        current.faults(),
                        current.tracked(),
                        current.unlisted(),
                        current.repositoryWarnings(),
                        takes);
    }

    private ResultActions postIssueWithoutAPriority() throws Exception {
        return postIssue(
                "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                        + "\"story\":\"ST1\",\"seen\":"
                        + Seens.of(current)
                        + "}");
    }

    @Test
    void aNewIssueWithoutAPriorityRaisesItsLowStoryToTheOneTheStoreFillsIn() throws Exception {
        // Harm: the story stands below its new issue, which the store makes with Medium.
        aLowStory(org.fuin.porelo.planner.store.Takes.ALL);

        postIssueWithoutAPriority()
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.raised[0]").value("ST1"));

        assertThat(raised).as("the story raised").containsExactly(Map.of("ST1", "Medium"));
        assertThat(added)
                .as("the issue itself, sent without a priority")
                .singleElement()
                .satisfies(issue -> assertThat(issue.priority()).isNull());
    }

    @Test
    void aNewIssueWithoutAPriorityLeavesItsStoryAloneOnATrackerWithoutMedium() throws Exception {
        // Harm: no issue can be made in a low story, since its raise names an unknown priority.
        aLowStory(
                new org.fuin.porelo.planner.store.Takes(
                        "Elsewhere",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        List.of("High", "Low")));

        postIssueWithoutAPriority()
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.raised").doesNotExist());

        assertThat(raised).as("no story raised").isEmpty();
    }

    private ResultActions postIssue(final String body) throws Exception {
        return mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                                "/projects/alpha/issues")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    @Test
    void aNewIssueBodyAtItsBoundIsSavedAndOneByteMoreIsRefused() throws Exception {
        // Harm: a task's new issue is refused although a forge accepts its size.
        final String body =
                "{\"repository\":\"porelo-other\",\"title\":\""
                        + "T".repeat(256)
                        + "\",\"mustBeTrue\":\""
                        + "é".repeat(65536)
                        + "\",\"seen\": "
                        + Seens.of(current)
                        + "}";
        final String bounded =
                body + " ".repeat(1056672 - body.getBytes(StandardCharsets.UTF_8).length);
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(bounded + " "))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IssueNotAllowed"));
        assertThat(added).as("the oversized request saves nothing").isEmpty();
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(bounded))
                .andExpect(status().isCreated());
        assertThat(added).as("one new issue").hasSize(1);
        assertThat(added.getFirst().title()).as("the full title").isEqualTo("T".repeat(256));
        assertThat(added.getFirst().mustBeTrue())
                .as("the full multibyte text")
                .isEqualTo("é".repeat(65536));
    }

    @Test
    void aNewIssuesTopicLabelsReachTheStoreAndAnyOtherOrAStoreWithoutLabelsMakesNothing()
            throws Exception {
        // Harm: a new issue made without the labels asked, with a label the planner never sets,
        // or made on a store that drops them.
        final String base =
                "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                        + "\"seen\": "
                        + Seens.of(current)
                        + ",\"labels\": ";
        for (final String labels :
                List.of("[\"bug\"]", "[\"linux\"]", "[\"tests\",\"tests\"]", "\"tests\"")) {
            mvc.perform(
                            post("/projects/alpha/issues")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(base + labels + "}"))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("IssueNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("labels"));
        }
        setsLabels = false;
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(base + "[\"tests\"]}"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        assertThat(added).as("nothing made").isEmpty();
        setsLabels = true;
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(base + "[\"macos\",\"usability\",\"tests\"]}"))
                .andExpect(status().isCreated());
        assertThat(added)
                .as("the labels handed to the store in their fixed order, the platform last")
                .extracting(NewIssue::labels)
                .containsExactly(List.of("tests", "usability", "macos"));
    }

    @Test
    void aNewIssuesEstimateReachesTheStoreAndOneOutOfBoundsMakesNothing() throws Exception {
        // Harm: a new issue made without the estimate its caller gave, so the board shows no time
        // left for it, or made with an estimate the planner never takes.
        final String base =
                "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                        + "\"seen\": "
                        + Seens.of(current);
        for (final String bad : List.of("0", "100001", "1.5", "\"90\"")) {
            mvc.perform(
                            post("/projects/alpha/issues")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(base + ",\"estimateMinutes\": " + bad + "}"))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.title").value("IssueNotAllowed"))
                    .andExpect(jsonPath("$.parameters.field").value("estimateMinutes"));
        }
        assertThat(added).as("nothing made for an estimate out of bounds").isEmpty();

        for (final String given :
                List.of(
                        ",\"estimateMinutes\": 90",
                        ",\"estimateMinutes\": 90.0",
                        ",\"estimateMinutes\": null",
                        "")) {
            mvc.perform(
                            post("/projects/alpha/issues")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(base + given + "}"))
                    .andExpect(status().isCreated());
        }
        assertThat(added)
                .as("the estimate handed to the store, 90.0 as 90, none when null or left out")
                .extracting(NewIssue::estimateMinutes)
                .containsExactly(90, 90, null, null);
    }

    @Test
    void aStoreThatCreatesInAStatePlacesTheIssueInOneSave() throws Exception {
        // Harm: two revisions and an issue left half placed when a second save fails.
        createsInState = true;

        issueInState("Backlog")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(added)
                .as("the state handed to the single create")
                .extracting(NewIssue::state)
                .containsExactly("Backlog");
        assertThat(moves).as("no second save after creation").isEmpty();
        assertThat(current.issue("CD03").orElseThrow().state())
                .as("the saved placement")
                .isEqualTo("Backlog");
    }

    @Test
    void aStoreWithoutCreationInAStateStillCreatesThenMoves() throws Exception {
        // Harm: a store without the capability silently leaves the issue in its first state.
        issueInState("Backlog")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.revision").value("r3"));

        assertThat(added)
                .as("one create in the default state")
                .extracting(NewIssue::state)
                .containsExactly((String) null);
        assertThat(moves).as("the placement saved after creation").hasSize(1);
        assertThat(current.issue("CD03").orElseThrow().state())
                .as("the moved issue")
                .isEqualTo("Backlog");
    }

    @Test
    void aNewIssueWhoseMoveFailsIsNamedWithTheStateItStandsIn() throws Exception {
        // Harm: the window told part was written without which issue stands where, so the person
        // adds the issue again.
        moveFailure = new StoreException.Changed(List.of("CD03"));
        issueInState("Backlog")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:PartlySaved"))
                .andExpect(jsonPath("$.parameters.issues").value("CD03=Idea"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Finished", "token123secret"})
    void aForbiddenInitialStateIsRefusedBeforeAnythingIsCreated(final String state)
            throws Exception {
        // Harm: a refused placement leaves a newly made issue in the wrong state or leaks input.
        createsInState = true;
        final String answer =
                issueInState(state)
                        .andExpect(status().isUnprocessableContent())
                        .andExpect(jsonPath("$.type").value("urn:porelo-planner:StateNotAllowed"))
                        .andExpect(jsonPath("$.parameters.item").value(""))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(answer)
                .as("no synthetic id or unconfigured caller text in the refusal")
                .doesNotContain("porelo-other#1", "token123secret");
        assertThat(added).as("no issue created for any refused placement").isEmpty();
        assertThat(moves).as("no placement saved for any refused issue").isEmpty();
    }

    @Test
    void aStateTheWorkflowLacksIsRefusedBeforeCreationOnAStoreWithoutCreationInAState()
            throws Exception {
        // Harm: an issue made and left half placed, and the caller's text repeated in the answer.
        createsInState = false;
        final String answer =
                issueInState("token123secret")
                        .andExpect(status().isUnprocessableContent())
                        .andExpect(jsonPath("$.type").value("urn:porelo-planner:StateNotAllowed"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(answer).as("the caller's state in the refusal").doesNotContain("token123secret");
        assertThat(added).as("no issue created for a state the workflow lacks").isEmpty();
    }

    @Test
    void anExplicitClosedFirstStateIsRefusedBeforeCreation() throws Exception {
        // Harm: a closed first state bypasses the move refusal and produces the wrong contract
        // answer.
        createsInState = true;
        final Board empty = board("r1");
        current =
                new Board(
                        empty.revision(),
                        new Workflow(List.of("Finished", "Idea"), List.of(), List.of("Finished")),
                        List.of(),
                        List.of(),
                        empty.repositories());

        issueInState("Finished")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:StateNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value(""));

        assertThat(added).as("no closed issue created").isEmpty();
        assertThat(moves).as("no move saved").isEmpty();
    }

    @Test
    void aPersonMayCreateAnIssueInAWorkingStateInOneSave() throws Exception {
        // Harm: initial placement takes away a person's right to work an issue by hand.
        createsInState = true;

        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + ", \"state\": \"Working\", \"worker\": \"MANUAL\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(current.issue("CD03").orElseThrow().state())
                .as("the person's saved placement")
                .isEqualTo("Working");
        assertThat(moves).as("no move after creation").isEmpty();
    }

    @Test
    void anAgentsIssueNoRunWorksMayBeCreatedInAWorkingStateInOneSave() throws Exception {
        // Harm: work begun outside this planner cannot be recorded where it stands.
        createsInState = true;

        issueInState("Working")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(current.issue("CD03").orElseThrow().state())
                .as("the agent's issue saved in the working state")
                .isEqualTo("Working");
        assertThat(moves).as("no move after creation").isEmpty();
    }

    @Test
    void anIssueOutsideTheProjectNeverStandsInForTheIssueJustAdded() throws Exception {
        // Harm: an add into a later state fails with a server error once the repository holds a
        // hand-made issue, as the check names the issue it judges by that issue's reference.
        createsInState = true;
        final Board empty = board("r1");
        current =
                new Board(
                        empty.revision(),
                        empty.workflow(),
                        List.of(),
                        List.of(),
                        empty.repositories(),
                        List.of(),
                        false,
                        List.of(
                                new org.fuin.porelo.planner.store.UnlistedIssue(
                                        "porelo-other#1",
                                        "porelo-other",
                                        "By hand",
                                        org.fuin.porelo.planner.store.UnlistedIssue.Kind.ISSUE,
                                        java.net.URI.create(
                                                "https://github.com/a/porelo-other/issues/1"))));

        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + ", \"state\": \"Working\", \"worker\": \"MANUAL\"}")
                .andExpect(status().isCreated());

        assertThat(added).as("the issue added").hasSize(1);
    }

    @Test
    void aDefaultInitialStateNeedsNoMoveCheck() throws Exception {
        // Harm: a new check blocks ordinary creation because unrelated work rules have faults.
        createsInState = true;
        work = new Work(Map.of(), List.of("An unrelated work rule is unreadable"));
        current = board("r1");
        issueInState("Idea").andExpect(status().isCreated());
        current = board("r1");
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated());

        assertThat(added).as("both explicit and omitted first-state creates succeed").hasSize(2);
        assertThat(moves).as("neither create saves a move").isEmpty();
    }

    @Test
    void aConfirmMemberOfTheWrongTypeIsRefusedBeforeCreation() throws Exception {
        // Harm: malformed confirmation is accepted as consent or silently changes the request.
        for (final String confirm : List.of("null", "1", "\"true\"", "{}", "[]")) {
            refused(
                    "{\"repository\": \"porelo-other\", \"title\": \"T\","
                            + " \"mustBeTrue\": \"W\", \"seen\": "
                            + Seens.of(current)
                            + ", \"confirm\": "
                            + confirm
                            + "}",
                    "confirm");
        }
        assertThat(added).as("no malformed confirmation creates an issue").isEmpty();
    }

    @Test
    void aNewIssueWithADatedLineIsRefusedAndOneNamingWhoAskedIsMadeOnlyConfirmed()
            throws Exception {
        // Harm: a new issue carries history or who asked from its first save.
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"An idea\","
                                + " \"mustBeTrue\": \"It holds.\\nMeasured on 26 November 2026.\","
                                + " \"seen\": {}}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("TextDated"))
                .andExpect(jsonPath("$.parameters.item").value("new"))
                .andExpect(jsonPath("$.parameters.part").value("What must be true"))
                .andExpect(jsonPath("$.parameters.line").value(2))
                .andExpect(jsonPath("$.parameters.text").value("Measured on 26 November 2026."));
        final String asked =
                "{\"repository\": \"porelo-other\", \"title\": \"An idea asked for by a"
                        + " reviewer\", \"mustBeTrue\": \"It holds.\", \"seen\": {}";
        issue(asked + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("TextNeedsConfirm"))
                .andExpect(jsonPath("$.parameters.item").value("new"))
                .andExpect(
                        jsonPath("$.parameters.warnings[0]")
                                .value("title line 1: An idea asked for by a reviewer"));
        assertThat(added).as("nothing made").isEmpty();

        issue(asked + ", \"confirm\": true}").andExpect(status().isCreated());
        assertThat(added).as("the confirmed issue made").hasSize(1);
    }

    @Test
    void whatTheTrackerHasNoneOfIsRefusedBeforeTheIssueIsMadeWithItsName() throws Exception {
        // Harm: the issue is made first and then stands without the priority or the label asked.
        final Board held = current;
        current =
                new Board(
                        held.revision(),
                        held.workflow(),
                        held.stories(),
                        held.issues(),
                        held.repositories(),
                        held.faults(),
                        held.tracked(),
                        held.unlisted(),
                        held.repositoryWarnings(),
                        new org.fuin.porelo.planner.store.Takes(
                                "Elsewhere",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                8,
                                List.of("High", "Medium")));
        final String base =
                "{\"repository\":\"porelo-other\",\"title\":\"T\",\"mustBeTrue\":\"W\","
                        + "\"seen\": "
                        + Seens.of(current);

        issue(base + ",\"priority\":\"Lowest\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IssueNotAllowed"))
                .andExpect(jsonPath("$.parameters.field").value("priority"))
                .andExpect(
                        jsonPath("$.detail").value("A priority on Elsewhere is High or Medium."));
        issue(base + ",\"labels\":[\"documentation\"]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("IssueNotAllowed"))
                .andExpect(jsonPath("$.parameters.field").value("labels"))
                .andExpect(
                        jsonPath("$.detail")
                                .value(org.hamcrest.Matchers.containsString("Elsewhere takes")));
        assertThat(added).as("nothing made").isEmpty();
    }

    private ResultActions issueInState(final String state) throws Exception {
        return issue(
                "{\"repository\": \"porelo-other\", \"title\": \"T\","
                        + " \"mustBeTrue\": \"W\", \"seen\": "
                        + Seens.of(current)
                        + ", \"state\": \""
                        + state
                        + "\"}");
    }

    @Test
    void anIdeaIsAddedAnsweredAsCreatedAndToldToEveryWindow() throws Exception {
        // An idea the windows are not told of leaves every other window without it.
        final Changes.Subscription window = changes.subscribe("alpha");

        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \" An idea \","
                                + " \"mustBeTrue\": \"It holds.\", \"size\": \"S\", \"seen\":"
                                + " {}}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("CD03"))
                .andExpect(jsonPath("$.revision").value("r2"));

        assertThat(added)
                .as("one issue handed to the store, its title trimmed")
                .containsExactly(new NewIssue("porelo-other", "An idea", "It holds.", "S"));
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void anIdeaIsWorkedByAnAgentUnlessItNamesAPerson() throws Exception {
        // A new issue given to the wrong worker starts work a person did not ask for, or none.
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated());
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"worker\": \"MANUAL\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated());
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"worker\": \"AGENT\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated());

        assertThat(added)
                .as("the worker each new issue is handed to the store with")
                .extracting(NewIssue::worker)
                .containsExactly(Worker.AGENT, Worker.MANUAL, Worker.AGENT);
    }

    @Test
    void anIdeaACallerProposedIsHandedToTheStoreNamingThatCaller() throws Exception {
        // A caller's name lost on the way leaves the person without the one to ask.
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"proposedBy\": \"t-7.2\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isCreated());

        assertThat(added)
                .as("the caller handed to the store as it was sent")
                .extracting(NewIssue::proposedBy)
                .containsExactly("t-7.2");
    }

    @Test
    void anIdeaUnderAStoryChangedSinceItWasSeenIsRefusedAndAddsNothing() throws Exception {
        // Harm: an issue hung under a story the window no longer shows as it stands lands in a
        // story the person did not choose it for.
        current =
                withStories(
                        List.of(
                                new Story(
                                        "ST1", "S", "Idea", "Medium", null, List.of(), "", null)));
        issue(
                        "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"story\": \"ST1\", \"seen\": "
                                + Seens.stale(current)
                                + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"))
                .andExpect(jsonPath("$.parameters.changed[0]").value("ST1"));
        assertThat(added).as("nothing added").isEmpty();
    }

    @Test
    void aBodyOutOfBoundsIsRefusedNamingItsFieldWithoutRepeatingIt() throws Exception {
        // A refusal repeating the body would show whatever a caller put there, a secret too.
        refused(
                "{\"repository\": \"token123secret\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"seen\": "
                        + Seens.of(current)
                        + "}",
                "repository");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \""
                        + "T".repeat(1_001)
                        + "\", \"mustBeTrue\": \"W\", \"seen\": "
                        + Seens.of(current)
                        + "}",
                "title");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"size\": 3, \"seen\": "
                        + Seens.of(current)
                        + "}",
                "size");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\"}",
                "seen");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"seen\": "
                        + Seens.of(current)
                        + ", \"token123secret\": 1}",
                "");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"worker\": \"manual\", \"seen\": "
                        + Seens.of(current)
                        + "}",
                "worker");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"worker\": \"token123secret\", \"seen\": "
                        + Seens.of(current)
                        + "}",
                "worker");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                        + " \"worker\": 1, \"seen\": "
                        + Seens.of(current)
                        + "}",
                "worker");
        for (final String task :
                List.of(
                        "\"\"",
                        "\" token123secret\"",
                        "\"token123secret\\n## Forged\"",
                        "\"token123secret`\"",
                        "null",
                        "7",
                        "[\"token123secret\"]")) {
            refused(
                    "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \"W\","
                            + " \"proposedBy\": "
                            + task
                            + ", \"seen\": "
                            + Seens.of(current)
                            + "}",
                    "proposedBy");
        }
        refused("{\"revision\": token123secret}", "");
        refused(
                "{\"repository\": \"porelo-other\", \"title\": \"T\", \"mustBeTrue\": \""
                        + "W".repeat(1056672)
                        + "\", \"seen\": "
                        + Seens.of(current)
                        + "}",
                "");
        assertThat(added).as("nothing added").isEmpty();
    }

    @Test
    void anIssueTheStoreCannotWriteIsRefusedWithTheStoresWords() throws Exception {
        // The window must learn why the idea stayed unsaved.
        failure =
                new StoreException.NotSavable(
                        "", "the project's own repository uses no issue prefix");
        issue(
                        "{\"repository\": \"porelo-store\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:IssueNotAllowed"))
                .andExpect(jsonPath("$.parameters.field").value(""))
                .andExpect(
                        jsonPath("$.parameters.reason")
                                .value("the project's own repository uses no issue prefix"));
    }

    @Test
    void aTextTheStoreCannotKeepIsRefusedNamingItsField() throws Exception {
        // Harm: a text too long for the forge taken by the window as a passing fault and handed in
        // again at every start.
        failure =
                new StoreException.NotSavable(
                        "", "what must be true is longer than the tracker takes", "mustBeTrue");
        issue(
                        "{\"repository\": \"porelo-store\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:IssueNotAllowed"))
                .andExpect(jsonPath("$.parameters.field").value("mustBeTrue"));
    }

    @Test
    void aStoreThatAddsNoIssuesIsAnsweredAsNotOffered() throws Exception {
        // A bare server error would leave the window unable to tell a missing feature from a fault.
        failure = new UnsupportedOperationException("This store does not add issues");
        issue(
                        "{\"repository\": \"porelo-store\", \"title\": \"T\", \"mustBeTrue\":"
                                + " \"W\", \"seen\": "
                                + Seens.of(current)
                                + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NotOffered"));
    }

    @Test
    void anIssueUnderAStoryHeldBackOrNamedTwiceIsRefusedWithItsWords() throws Exception {
        // An issue added under a story the store could not fully read would be worked from it.
        final Story story = new Story("ST1", "S", "Idea", "Medium", null, List.of(), "", null);
        final String head =
                "{\"repository\": \"porelo-store\", \"title\": \"T\", \"mustBeTrue\":"
                        + " \"W\", \"story\": \"ST1\", \"seen\": ";
        current =
                withStories(
                        List.of(
                                story.withWarnings(
                                        List.of(
                                                org.fuin.porelo.planner.store.Warning
                                                        .wrongParent()))));
        final String seen = Seens.of(current);
        issue(head + seen + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:IssueNotAllowed"))
                .andExpect(jsonPath("$.parameters.field").value("story"))
                .andExpect(
                        jsonPath("$.parameters.reason")
                                .value(
                                        "ST1: "
                                                + org.fuin.porelo.planner.store.Warning
                                                        .wrongParent()
                                                        .text()));
        final Story copy =
                story.withWarnings(List.of(org.fuin.porelo.planner.store.Warning.idTwice()));
        current = withStories(List.of(copy, copy));
        // The story seen is no longer one item: the window is told it changed, to read it again.
        issue(head + seen + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"))
                .andExpect(jsonPath("$.parameters.changed[0]").value("ST1"));
        assertThat(added).as("nothing created").isEmpty();
    }

    private Board withStories(final List<Story> stories) {
        return new Board(
                current.revision(),
                current.workflow(),
                stories,
                current.issues(),
                current.repositories());
    }

    private void refused(final String body, final String field) throws Exception {
        final String answer =
                issue(body)
                        .andExpect(status().isUnprocessableContent())
                        .andExpect(jsonPath("$.type").value("urn:porelo-planner:IssueNotAllowed"))
                        .andExpect(jsonPath("$.parameters.field").value(field))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(answer).as("the body is not repeated").doesNotContain("token123secret");
    }

    private ResultActions issue(final String body) throws Exception {
        return mvc.perform(
                post("/projects/alpha/issues")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }
}
