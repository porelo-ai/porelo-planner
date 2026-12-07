package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.tracker.FakeIssues;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A project whose {@code planner.yml} names an adapter as its tracker, served as the window calls
 * it over HTTP, with an in-memory issues service standing in for the adapter: its board is read, a
 * move is saved and shown, a change made at the tracker meanwhile is refused as GitHub's is, an
 * unknown outcome is held and never sent again, a refused credential is told, and the token is in
 * no answer and no log line.
 */
class AdapterTrackerHttpTest {

    private static final String TOKEN = "github_pat_adapter_http_0123456789";

    private static final String FORGE = "https://github.com";

    private static final String OWNER = "example-org";

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final String OWN = FORGE + "/" + OWNER + "/example-project";

    private static final String LIB = FORGE + "/" + OWNER + "/example-lib";

    private static final String STORY = OWN + "#1";

    private static final String ISSUE = LIB + "#3";

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final JsonMapper JSON = new JsonMapper();

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished", "Rejected"),
                    List.of(
                            new Workflow.Phase(
                                    "All", List.of("Idea", "Backlog", "Finished", "Rejected"))),
                    List.of("Finished", "Rejected"));

    @TempDir Path state;

    private final FakeIssues fake = new FakeIssues();

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    private Projects projects;

    private ChangesRegistry changes;

    private MockMvc mvc;

    @BeforeEach
    void readTheLog() {
        lines.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(lines);
    }

    @AfterEach
    void close() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(lines);
        if (changes != null) {
            changes.close();
        }
    }

    private void board() {
        final FakeIssues.BoardBuilder board =
                fake.board(BOARD)
                        .field(
                                FieldNames.STATUS,
                                BoardField.Kind.SELECT,
                                WORKFLOW.states().toArray(String[]::new))
                        .field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                        .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual")
                        .field(
                                FieldNames.SIZE,
                                BoardField.Kind.SELECT,
                                IssueMapping.SIZES.toArray(String[]::new));
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            board.field(number, BoardField.Kind.NUMBER);
        }
        board.issue(STORY)
                .type(IssueMapping.STORY_TYPE)
                .title("The story")
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "M");
        board.issue(ISSUE)
                .title("The issue")
                .field(FieldNames.STATUS, "Idea")
                .field(FieldNames.SIZE, "S")
                .parent(STORY);
    }

    private static TrackedProject project() {
        return new TrackedProject(
                URI.create(FORGE),
                OWNER,
                "adapter",
                "7",
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("example-project", "example-lib")),
                WORKFLOW,
                new Work(Map.of(), List.of()),
                "c0ffee0",
                states -> states.isEmpty() ? null : states.get(0),
                "github",
                BOARD);
    }

    private void serve() throws Exception {
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> TOKEN, Duration.ofSeconds(30), System::nanoTime);
        final TrackedProject project = project();
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime);
        projects =
                new Projects(
                        (name, repository, branch) -> {
                            final PlanningStore store =
                                    StoreConfiguration.adapters(
                                                    tokens,
                                                    adapter -> fake,
                                                    java.time.Duration.ofSeconds(5))
                                            .open(name, project, () -> project);
                            return store;
                        },
                        records,
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects);
        mvc =
                MockMvcBuilders.standaloneSetup(new BoardController(projects, changes, queues))
                        .setControllerAdvice(new Problems(projects))
                        .build();
        mvc.perform(put("/projects/alpha").contentType(MediaType.APPLICATION_JSON).content(SOURCE))
                .andExpect(status().isNoContent());
    }

    private JsonNode read(final String path, final Object... variables) throws Exception {
        final MockHttpServletResponse answer =
                mvc.perform(get(path, variables)).andReturn().getResponse();
        assertThat(answer.getStatus()).as("%s answered %s", path, body(answer)).isEqualTo(200);
        return JSON.readTree(answer.getContentAsString());
    }

    private static String body(final MockHttpServletResponse answer) throws Exception {
        return answer.getContentAsString();
    }

    private static final String MOVE =
            "{\"moves\": [{\"issue\": \"example-lib#3\", \"to\": \"Backlog\"}]}";

    private MockHttpServletResponse move() throws Exception {
        final String preview =
                mvc.perform(
                                post("/projects/alpha/moves/preview")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(MOVE))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return save(Previewed.moves(MOVE, preview));
    }

    private MockHttpServletResponse save(final String batch) throws Exception {
        return mvc.perform(
                        MockMvcRequestBuilders.post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(batch))
                .andReturn()
                .getResponse();
    }

    /** The saves the person is shown as held. */
    private int held() {
        return projects.held("alpha").groups().size();
    }

    private void assertTokenNowhere(final String... answers) {
        assertThat(String.join("\n", answers)).as("the answers").doesNotContain(TOKEN);
        assertThat(lines.list)
                .as("the log lines")
                .noneMatch(line -> line.getFormattedMessage().contains(TOKEN));
        assertThat(fake.tokens()).as("the token every call was lent").containsOnly(TOKEN);
    }

    @Test
    void theBoardOfOneStoryAndOneIssueIsReadAsTheWindowSeesIt() throws Exception {
        // Harm: an adapter project that opens but shows the window another board than the tracker
        // holds, or none.
        board();
        serve();

        final JsonNode stories = read("/projects/alpha/stories");
        final JsonNode issues = read("/projects/alpha/stories/{story}/issues", "example-project#1");

        assertThat(stories.path("stories")).as("the one story").hasSize(1);
        final JsonNode story = stories.path("stories").get(0);
        assertThat(story.path("id").asText()).isEqualTo("example-project#1");
        assertThat(story.path("state").asText())
                .as("a story takes the state of its issues")
                .isEqualTo("Idea");
        assertThat(story.path("size").asText()).isEqualTo("M");
        assertThat(issues.path("issues")).as("the story's one issue").hasSize(1);
        final JsonNode issue = issues.path("issues").get(0);
        assertThat(issue.path("id").asText()).isEqualTo("example-lib#3");
        assertThat(issue.path("state").asText()).isEqualTo("Idea");
        assertThat(issue.path("size").asText()).isEqualTo("S");
        assertTokenNowhere(stories.toString(), issues.toString());
    }

    @Test
    void aMoveIsSavedAsOneEditAtTheVersionReadAndTheBoardShowsIt() throws Exception {
        // Harm: a move that writes more than the one change, or at a version nobody read, or that
        // the board does not show after it.
        board();
        serve();
        read("/projects/alpha/stories");
        final String version = fake.current(ISSUE).version();

        final MockHttpServletResponse answer = move();

        assertThat(answer.getStatus()).as("the move: %s", body(answer)).isEqualTo(200);
        assertThat(fake.log().stream().filter(call -> call.fn().write()))
                .as("one write, a board write that carries the status; no edit, the state is open")
                .extracting(FakeIssues.Call::fn, FakeIssues.Call::target)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(FakeIssues.Fn.BOARD_WRITE, BOARD));
        assertThat(fake.current(ISSUE).fieldsSet()).containsKey(FieldNames.STATUS);
        assertThat(fake.current(ISSUE).version())
                .as("the tracker's version moved")
                .isNotEqualTo(version);
        final JsonNode issues = read("/projects/alpha/stories/{story}/issues", "example-project#1");
        assertThat(issues.path("issues").get(0).path("state").asText())
                .as("the board shows the move")
                .isEqualTo("Backlog");
        assertTokenNowhere(body(answer), issues.toString());
    }

    @Test
    void aChangeMadeAtTheTrackerBetweenReadAndSaveIsRefusedAsGitHubsIs() throws Exception {
        // Harm: a save written over what a person changed at the tracker since the window read it.
        board();
        serve();
        read("/projects/alpha/stories");
        final String preview =
                mvc.perform(
                                post("/projects/alpha/moves/preview")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(MOVE))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        // A person moves the issue elsewhere at the tracker: the place the move changes.
        fake.board(BOARD).issue(ISSUE).field(FieldNames.STATUS, "Finished");
        final int writes = fake.writeCalls();

        final MockHttpServletResponse answer = save(Previewed.moves(MOVE, preview));

        assertThat(answer.getStatus())
                .as(
                        "the save: %s %s",
                        body(answer),
                        lines.list.stream()
                                .map(l -> l.getLevel() + " " + l.getFormattedMessage())
                                .toList())
                .isEqualTo(409);
        assertThat(JSON.readTree(answer.getContentAsString()).path("title").asText())
                .isEqualTo("ItemChanged");
        assertThat(fake.writeCalls()).as("nothing written").isEqualTo(writes);
        assertThat(fake.current(ISSUE).fields())
                .as("the person's move stands")
                .containsEntry(FieldNames.STATUS, "Finished");
        assertTokenNowhere(body(answer));
    }

    @Test
    void aSaveWhoseWriteEndsWithAnUnknownOutcomeIsHeldAndNotSentAgain() throws Exception {
        // Harm: a write the tracker may have made, sent a second time, so an issue is changed
        // twice or a comment posted twice.
        board();
        serve();
        read("/projects/alpha/stories");
        fake.unknownWithoutWrite(FakeIssues.Fn.BOARD_WRITE);

        final MockHttpServletResponse answer = move();
        changes.refresh("alpha");
        read("/projects/alpha/stories");

        assertThat(answer.getStatus()).as("the save: %s", body(answer)).isGreaterThanOrEqualTo(400);
        assertThat(JSON.readTree(answer.getContentAsString()).path("title").asText())
                .isEqualTo("PartlySaved");
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE))
                .as("one write, never resent")
                .isEqualTo(1);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("no edit").isZero();
        assertThat(held()).as("held for the person").isEqualTo(1);
        assertTokenNowhere(body(answer));
    }

    @Test
    void aRefusedCredentialIsToldAsNoForgeAccessNamingTheInstance() throws Exception {
        // Harm: a refused login shown as a broken board, so the person is not told to sign in.
        board();
        serve();
        fake.failNext(
                FakeIssues.Fn.BOARD,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED));

        final MockHttpServletResponse answer =
                mvc.perform(get("/projects/alpha/stories")).andReturn().getResponse();

        final JsonNode problem = JSON.readTree(answer.getContentAsString());
        assertThat(problem.path("title").asText()).as(body(answer)).isEqualTo("NoForgeAccess");
        assertThat(answer.getStatus()).isEqualTo(502);
        assertThat(answer.getContentAsString()).as("names the instance").contains(FORGE);
        assertTokenNowhere(body(answer));
    }

    @Test
    void anUnchangedBoardPolledAgainReadsNoPageBeyondTheUnchangedAnswer() throws Exception {
        // Harm: every poll of a quiet board reads all of it again.
        board();
        // One issue to a page, so a whole read of the two issues would ask two pages.
        fake.pageSize(1);
        serve();
        read("/projects/alpha/stories");
        final int before = fake.calls();

        projects.store("alpha").poll();

        final List<FakeIssues.Call> asked = fake.log().subList(before, fake.calls());
        assertThat(asked)
                .as(
                        "the board's first page asked with the change token, then each repository's list")
                .extracting(FakeIssues.Call::fn, FakeIssues.Call::target)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(FakeIssues.Fn.BOARD, BOARD),
                        org.assertj.core.groups.Tuple.tuple(FakeIssues.Fn.BOARD, OWN),
                        org.assertj.core.groups.Tuple.tuple(FakeIssues.Fn.BOARD, LIB));
        assertThat(asked.getFirst().target()).as("the board is asked first").isEqualTo(BOARD);
        assertTokenNowhere();
    }
}
