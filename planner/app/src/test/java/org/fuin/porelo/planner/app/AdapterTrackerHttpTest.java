package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.IssueMapping;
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
 * it over HTTP, with an in-memory issue tracker standing in for the adapter's: its board is read, a
 * move is saved and shown, a change made at the tracker meanwhile is refused as GitHub's is, an
 * unknown outcome is held and never sent again, a refused credential is told, and the token is lent
 * to the tracker alone, with github.com's own API, and is in no answer and no log line.
 */
class AdapterTrackerHttpTest {

    private static final String TOKEN = "github_pat_adapter_http_0123456789";

    private static final String FORGE = "https://github.com";

    private static final String OWNER = "example-org";

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final String STORY = "example-project#1";

    private static final String ISSUE = "example-lib#1";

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

    private final StandInTracker tracker =
            new StandInTracker(
                    new VirtualClock(),
                    WORKFLOW.states().stream().filter(state -> !state.equals("Rejected")).toList(),
                    () -> false);

    /** Every access the tracker was opened with. */
    private final List<Access> lent = new java.util.concurrent.CopyOnWriteArrayList<>();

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
        final StandInTracker.Held story =
                tracker.add("example-project", IssueMapping.STORY_TYPE, "Backlog");
        tracker.describe(story, "The story", "", "M");
        final StandInTracker.Held issue = tracker.add("example-lib", null, "Idea");
        tracker.describe(issue, "The issue", "", "S");
        tracker.under(story, issue);
    }

    /** The issue as the tracker holds it. */
    private Issue held() {
        final IssueRef ref = new IssueRef(tracker.held(ISSUE).reference());
        return tracker.read(new View.Issues(ref)).issue(ref).orElseThrow();
    }

    private static TrackedProject project() {
        return new TrackedProject(
                URI.create(FORGE),
                OWNER,
                "adapter",
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("example-project", "example-lib")),
                WORKFLOW,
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
                TestProjects.of(
                        (name, repository, branch) -> {
                            final PlanningStore store =
                                    StoreConfiguration.adapters(
                                                    tokens,
                                                    adapter ->
                                                            (access, board) -> {
                                                                lent.add(access);
                                                                return tracker;
                                                            },
                                                    java.time.Duration.ofSeconds(5),
                                                    // The labels' first read on the answer's
                                                    // thread, so no read of them lands among
                                                    // the requests a test takes after it.
                                                    opener -> opener.labelling(Runnable::run))
                                            .open(name, project, () -> project);
                            return store;
                        },
                        records,
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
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
            "{\"moves\": [{\"issue\": \"example-lib#1\", \"to\": \"Backlog\"}]}";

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

    /** How the queued save an answer names ended, read as the window and an agent read it. */
    private JsonNode ended(final MockHttpServletResponse answer) throws Exception {
        assertThat(answer.getStatus()).as("the save: %s", body(answer)).isEqualTo(202);
        return SaveEnds.ended(
                mvc, "alpha", JSON.readTree(answer.getContentAsString()).path("save").asText());
    }

    /** The saves the person is shown as held. */
    private int heldSaves() {
        return projects.tracker().held("alpha").groups().size();
    }

    /** The log lines so far, copied under the appender's own lock, as other threads still log. */
    private List<ILoggingEvent> logged() {
        synchronized (lines) {
            return List.copyOf(lines.list);
        }
    }

    private void assertTokenNowhere(final String... answers) {
        assertThat(String.join("\n", answers)).as("the answers").doesNotContain(TOKEN);
        assertThat(logged())
                .as("the log lines")
                .noneMatch(line -> line.getFormattedMessage().contains(TOKEN));
        assertThat(lent)
                .as("every access lent the person's token, with github.com's web address")
                .isNotEmpty()
                .allSatisfy(
                        access -> {
                            assertThat(access.token()).as("the token").isEqualTo(TOKEN);
                            assertThat(access.api())
                                    .as("github.com's web address")
                                    .isEqualTo(java.net.URI.create("https://github.com/"));
                        });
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
        assertThat(issue.path("id").asText()).isEqualTo(ISSUE);
        assertThat(issue.path("state").asText()).isEqualTo("Idea");
        assertThat(issue.path("size").asText()).isEqualTo("S");
        assertTokenNowhere(stories.toString(), issues.toString());
    }

    @Test
    void theBoardOfATrackerWithKeysIsReadByTheIdsItGives() throws Exception {
        // Harm: a tracker that names its issues in another form shows an empty or broken board.
        tracker.keyed("NOMBA", 123456);
        board();
        serve();

        final JsonNode stories = read("/projects/alpha/stories");
        final JsonNode issues = read("/projects/alpha/stories/{story}/issues", "NOMBA-123456");

        assertThat(stories.path("stories")).as("the one story").hasSize(1);
        assertThat(stories.path("stories").get(0).path("id").asText()).isEqualTo("NOMBA-123456");
        assertThat(issues.path("issues")).as("the story's one issue").hasSize(1);
        assertThat(issues.path("issues").get(0).path("id").asText()).isEqualTo("NOMBA-123457");
        assertThat(issues.path("issues").get(0).path("repository").asText())
                .isEqualTo("example-lib");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"other/repo#12", "example-org/.github#3"})
    void anIssueWhoseIdThePlannerCannotTakeIsLeftOutWithAFaultAndTheRestIsRead(final String id)
            throws Exception {
        // Harm: one item of another repository on the board takes the whole board from the person.
        board();
        tracker.nextNamed(id);
        tracker.describe(tracker.add("example-lib", null, "Idea"), "Elsewhere", "", "S");
        serve();

        final JsonNode stories = read("/projects/alpha/stories");
        final JsonNode issues = read("/projects/alpha/stories/{story}/issues", STORY);

        assertThat(stories.path("stories")).as("the board's story").hasSize(1);
        assertThat(issues.path("issues")).as("the story's issue").hasSize(1);
        assertThat(projects.tracker().store("alpha").board().faults())
                .as("the person is told that one is left out")
                .anyMatch(fault -> fault.contains("is left out"));
        assertThat(stories.toString()).as("nothing of the other").doesNotContain("Elsewhere");
    }

    @Test
    void aMoveIsSavedAsOneExecuteAtTheVersionReadAndTheBoardShowsIt() throws Exception {
        // Harm: a move that writes more than the one change, or at a version nobody read, or that
        // the board does not show after it.
        board();
        serve();
        read("/projects/alpha/stories");
        final String version = held().version().value();
        tracker.take();

        final MockHttpServletResponse answer = move();

        assertThat(ended(answer).path("state").asText())
                .as("the move: %s", body(answer))
                .isEqualTo("SAVED");
        assertThat(tracker.take().stream().filter(StandInTracker.Request::write))
                .as("one execute that moves the issue; no edit, the state is open")
                .singleElement()
                .satisfies(
                        request -> {
                            assertThat(request.sends("MoveTo " + ISSUE + " Backlog"))
                                    .as("the move: %s", request.detail())
                                    .isTrue();
                            assertThat(request.edits()).as("an edit").isFalse();
                        });
        assertThat(held().version().value())
                .as("the tracker's version moved")
                .isNotEqualTo(version);
        final JsonNode issues = read("/projects/alpha/stories/{story}/issues", STORY);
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
        tracker.personEdits(ISSUE, "state", STORY);
        tracker.take();

        final MockHttpServletResponse answer = save(Previewed.moves(MOVE, preview));

        final JsonNode held = ended(answer);
        assertThat(held.path("state").asText())
                .as(
                        "the save: %s %s",
                        held,
                        logged().stream()
                                .map(l -> l.getLevel() + " " + l.getFormattedMessage())
                                .toList())
                .isEqualTo("HELD");
        assertThat(held.path("reason").asText())
                .as("held as changed elsewhere")
                .isEqualTo(ISSUE + " was changed elsewhere since it was read.");
        assertThat(tracker.take().stream().filter(StandInTracker.Request::write))
                .as("one execute at most, which the tracker refuses whole on its expectation")
                .hasSizeLessThanOrEqualTo(1);
        assertThat(tracker.personKept(ISSUE, "state", STORY))
                .as("the person's move stands")
                .isTrue();
        assertTokenNowhere(body(answer));
    }

    @Test
    void aSaveWhoseWriteEndsWithAnUnknownOutcomeIsHeldAndNotSentAgain() throws Exception {
        // Harm: a write the tracker may have made, sent a second time, so an issue is changed
        // twice or a comment posted twice.
        board();
        serve();
        read("/projects/alpha/stories");
        tracker.unknownOutcome(command -> command.startsWith("MoveTo "));
        tracker.take();

        final MockHttpServletResponse answer = move();
        final JsonNode held = ended(answer);
        changes.refresh("alpha");
        read("/projects/alpha/stories");

        assertThat(held.path("state").asText()).as("the save: %s", held).isEqualTo("HELD");
        assertThat(tracker.take().stream().filter(StandInTracker.Request::write))
                .as("one write, never resent, and no edit")
                .singleElement()
                .satisfies(request -> assertThat(request.edits()).as("an edit").isFalse());
        assertThat(heldSaves()).as("held for the person").isEqualTo(1);
        assertTokenNowhere(body(answer));
    }

    @Test
    void aRefusedCredentialIsToldAsNoForgeAccessNamingTheInstance() throws Exception {
        // Harm: a refused login shown as a broken board, so the person is not told to sign in.
        board();
        serve();
        tracker.failNextRead(new Failure.CredentialRefused("Bad credentials"));

        final MockHttpServletResponse answer =
                mvc.perform(get("/projects/alpha/stories")).andReturn().getResponse();

        final JsonNode problem = JSON.readTree(answer.getContentAsString());
        assertThat(problem.path("title").asText()).as(body(answer)).isEqualTo("NoForgeAccess");
        assertThat(answer.getStatus()).isEqualTo(502);
        assertThat(answer.getContentAsString()).as("names the instance").contains(FORGE);
        assertTokenNowhere(body(answer));
    }

    @Test
    void anUnchangedBoardPolledAgainIsAskedOnlyForItsChanges() throws Exception {
        // Harm: every poll of a quiet board reads all of it again.
        board();
        serve();
        read("/projects/alpha/stories");
        tracker.take();

        projects.store("alpha").poll();

        final List<String> asked =
                tracker.take().stream()
                        .filter(request -> request != StandInTracker.BEGIN)
                        .map(StandInTracker.Request::kind)
                        .toList();
        assertThat(asked)
                .as("the board's changes since its token, and the lists of its scopes at most")
                .contains("ChangedSince")
                .doesNotContain("WholeBoard", StandInTracker.EXECUTE)
                .allMatch(kind -> kind.equals("ChangedSince") || kind.equals("Unlisted"));
        assertTokenNowhere();
    }

    @Test
    void theMeasureOfTheHeldCommandsCountsWhatTheProjectsHold() throws Exception {
        // Harm: saves nobody sent lie for days, and the dashboard says there are none.
        board();
        serve();
        final var measures = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        new TelemetryConfiguration()
                .heldMeasure(
                        measures,
                        new org.springframework.beans.factory.support.StaticListableBeanFactory(
                                        Map.of("projects", projects.tracker()))
                                .getBeanProvider(TrackerProjects.class))
                .afterSingletonsInstantiated();
        final var held = measures.get(TelemetryMeasures.HELD).gauge();
        assertThat(held.value()).as("before a save").isZero();
        read("/projects/alpha/stories");
        tracker.unknownOutcome(command -> command.startsWith("MoveTo "));

        final JsonNode save = ended(move());

        assertThat(save.path("state").asText()).as("the save: %s", save).isEqualTo("HELD");
        assertThat(held.value()).as("its one command held").isEqualTo(1);
    }
}
