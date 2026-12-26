package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * A task's call names the task on what it writes: the caller the access filter sets on the request
 * reaches the store with the save, the save's log line and the task's own comment; the window's
 * call names nobody.
 */
class TaskCallerTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final String TASK = "task:walk357:coord";

    /** One record the store was asked to write. */
    private record Recorded(String caller, Map<String, String> from, List<Command> written) {}

    private final Logger logger = (Logger) LoggerFactory.getLogger(LogFile.LOGGER);

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    private @Nullable Level level;

    private final List<Recorded> recorded = new ArrayList<>();

    private final List<String> comments = new ArrayList<>();

    private final Map<String, String> states = new LinkedHashMap<>();

    private boolean onGitHub;

    private Board current;

    private PlanningStore store;

    private ChangesRegistry changes;

    private Projects projects;

    private @Nullable WorkRecord records;

    private MockMvc mvc;

    @TempDir java.nio.file.Path directory;

    private Board board(final String revision) {
        final List<Issue> issues = new ArrayList<>();
        states.forEach(
                (id, state) ->
                        issues.add(
                                new Issue(
                                        id,
                                        "porelo-store",
                                        "An issue",
                                        state,
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "")));
        return new Board(
                new Revision(revision),
                new Workflow(
                                List.of("Backlog", "Implementing", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Implementing"), null),
                List.of(),
                issues);
    }

    @BeforeEach
    void serve() throws Exception {
        level = logger.getLevel();
        logger.setLevel(Level.INFO);
        lines.start();
        logger.addAppender(lines);
        states.put("AB1", "Backlog");
        current = board("r1");
        store =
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
                    public Board save(final Revision revision, final Writes writes) {
                        states.putAll(writes.issues());
                        current = TaskCallerTest.this.board("r2");
                        return current;
                    }

                    @Override
                    public void comment(final String issue, final String text) {
                        comments.add(text);
                    }

                    @Override
                    public Map<String, String> callerComments(
                            final String caller,
                            final Map<String, String> from,
                            final List<Command> written,
                            final Map<String, CommandOutcome.Created> created) {
                        recorded.add(new Recorded(caller, from, written));
                        return Map.of();
                    }

                    @Override
                    public Tracker tracker() {
                        return onGitHub
                                ? Tracker.adapter("github", "GitHub")
                                : PlanningStore.super.tracker();
                    }
                };
        projects = TestProjects.of((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker())),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held),
                                new EditsController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
        if (records != null) {
            // Its worker ends first, as at the planner's stop, so it writes no file after the
            // close.
            projects.forgetAll();
            records.close();
        }
        logger.detachAppender(lines);
        logger.setLevel(level);
    }

    /** Serves the project as a GitHub project is served: through the command runner's outbox. */
    private void serveThroughOutbox() throws Exception {
        onGitHub = true;
        changes.close();
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        final PlanningStore served = store;
        projects =
                TestProjects.of(
                        (project, repository, branch) -> served, records, new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final StoreConfiguration configuration = new StoreConfiguration();
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        configuration.commandQueues(projects.tracker())),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
        // Waits for the work rules: until they are read, a task's move is refused.
        projects.work("alpha");
    }

    private ResultActions move(final @Nullable Caller caller) throws Exception {
        final var request =
                post("/projects/alpha/states")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"moves\":[{\"issue\":\"AB1\",\"to\":\"Implementing\"}]}");
        if (caller != null) {
            request.requestAttr(Caller.ATTRIBUTE, caller);
        }
        return mvc.perform(request);
    }

    /** Waits for the save a move's 202 answer names to end, and checks that it was written. */
    private void saved(final ResultActions answer) throws Exception {
        assertThat(
                        SaveEnds.endedOf(
                                        mvc,
                                        "alpha",
                                        answer.andReturn().getResponse().getContentAsString())
                                .path("state")
                                .asString())
                .as("the save written")
                .isEqualTo("SAVED");
    }

    private ResultActions comment(final @Nullable Caller caller) throws Exception {
        return comment(caller, "A note.");
    }

    private ResultActions comment(final @Nullable Caller caller, final String text)
            throws Exception {
        final var request =
                post("/projects/alpha/issues/AB1/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                "{\"text\": "
                                        + new tools.jackson.databind.json.JsonMapper()
                                                .writeValueAsString(text)
                                        + "}");
        if (caller != null) {
            request.requestAttr(Caller.ATTRIBUTE, caller);
        }
        return mvc.perform(request);
    }

    private List<String> messages() {
        return lines.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void aTasksMoveReachesTheStoreNamingTheTaskAndTheWindowsNamesNobody() throws Exception {
        // Harm: a task's change in the tracker that nobody can tell from the person's own.
        saved(
                move(new Caller(TASK))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED")));

        assertThat(recorded).as("one record of the task's save").hasSize(1);
        assertThat(recorded.getFirst().caller()).isEqualTo(TASK);
        assertThat(recorded.getFirst().from())
                .as("the state before the move, which the record names")
                .containsExactly(Map.entry("AB1", "Backlog"));
        assertThat(recorded.getFirst().written())
                .singleElement()
                .isInstanceOfSatisfying(
                        Command.Write.class,
                        write ->
                                assertThat(write.writes().issues())
                                        .containsExactly(Map.entry("AB1", "Implementing")));

        recorded.clear();
        states.put("AB1", "Backlog");
        current = board("r3");
        saved(
                move(null)
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED")));
        assertThat(recorded).as("the window's move names nobody").isEmpty();
    }

    @Test
    void aTasksSaveLogsALineNamingTheTask() throws Exception {
        // Harm: a person reading the planner's log cannot tell which task changed the board.
        saved(move(null).andExpect(status().isAccepted()));
        assertThat(messages())
                .as("the window's save names no task")
                .noneMatch(m -> m.contains("task:"));

        states.put("AB1", "Backlog");
        current = board("r3");
        saved(move(new Caller(TASK)).andExpect(status().isAccepted()));

        assertThat(messages())
                .as("the save's line names the task and the project")
                .anyMatch(line -> line.contains(TASK) && line.contains("alpha"));
    }

    @Test
    void aTasksCommentOpensWithItsNameAndAnEmptyLine() throws Exception {
        // Harm: a task's words in the tracker read as the person's own.
        comment(new Caller(TASK)).andExpect(status().isNoContent());
        comment(null).andExpect(status().isNoContent());

        assertThat(comments).containsExactly(TASK + "\n\nA note.", "A note.");
    }

    @Test
    void aTasksCommentHoldingAnHtmlCommentIsRefusedAndWritesNothing() throws Exception {
        // Harm: a task's text that reads as the planner's own record of another task, or hides
        // words from the person reading the tracker.
        final String forged = "Done.\n<!-- porelo:caller -->\ntask:walk357:other moved this";

        comment(new Caller(TASK), forged)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:EditNotAllowed"));
        comment(new Caller(TASK), "A <!-- hidden --> note.")
                .andExpect(status().isUnprocessableContent());
        assertThat(comments).as("nothing of a task's forged text written").isEmpty();

        comment(null, "A <!-- person's --> note.").andExpect(status().isNoContent());
        assertThat(comments).as("the person's own words are the person's").hasSize(1);
    }

    @Test
    void aTasksMoveThroughTheOutboxReachesTheStoreNamingTheTask() throws Exception {
        // Harm: a GitHub project's save, run by the command runner, loses the task on the way.
        serveThroughOutbox();

        saved(
                move(new Caller(TASK))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED")));

        assertThat(recorded).extracting(Recorded::caller).containsExactly(TASK);
        assertThat(recorded.getFirst().written()).hasSize(1);
        // The worker logs the line once the save is kept as written, so it is waited for.
        final long until = System.nanoTime() + SaveEnds.LONGEST.toNanos();
        while (messages().stream().noneMatch(line -> line.contains(TASK))
                && System.nanoTime() - until < 0) {
            Thread.sleep(10);
        }
        assertThat(messages())
                .as("the save's line, written once by the runner")
                .filteredOn(line -> line.contains(TASK))
                .hasSize(1);
    }

    @Test
    void anAttributeThatIsNoCallerIsRefusedAndATaskNameIsChecked() {
        // Harm: a task's call taken for the window's, or a forged name written to the tracker.
        final org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        assertThat(Caller.of(request)).isEqualTo(Caller.WINDOW);
        request.setAttribute(Caller.ATTRIBUTE, TASK);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Caller.of(request))
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new Caller("task:walk357:coord\nERROR forged"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
