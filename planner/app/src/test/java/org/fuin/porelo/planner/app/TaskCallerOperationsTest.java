package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Every write a task may call, as its operation is marked {@code x-mcp: true}, names the task on
 * what it writes: each reaches the store's record with the task's name, through the controllers and
 * queues the planner serves them with. The corrections, written through the project's work run, are
 * held to it in {@link CorrectionsEndpointTest}; an issue made outside the project is added through
 * the same service call and queue as a text edit.
 */
class TaskCallerOperationsTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final String TASK = "task:walk357:coord";

    private static final String IDEA =
            "{\"story\": {\"title\": \"Tag stories\", \"gain\": \"People find stories\","
                    + " \"test\": \"Tag one\", \"priority\": \"High\"}, \"issues\":"
                    + " [{\"repository\": \"porelo-store\", \"title\": \"Tags\", \"mustBeTrue\":"
                    + " \"A story can be tagged.\", \"size\": \"S\", \"worker\": \"Manual\"}]}";

    private final List<String> named = new ArrayList<>();

    private final Map<String, Issue> issues = new LinkedHashMap<>();

    private final List<Story> stories = new ArrayList<>();

    private int revision = 1;

    private Board current;

    private ChangesRegistry changes;

    private MockMvc mvc;

    private static Issue made(final String id) {
        return new Issue(id, "porelo-store", "An issue", "Backlog", "S", List.of(), null, null, "");
    }

    private Board board() {
        return new Board(
                new Revision("r" + revision),
                new Workflow(
                                List.of("Backlog", "Implementing", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Implementing"), null),
                List.copyOf(stories),
                List.copyOf(issues.values()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")));
    }

    /** Any write: the board moves to its next revision. */
    private Board written() {
        revision++;
        current = board();
        return current;
    }

    @BeforeEach
    void serve() throws Exception {
        issues.put("AB1", made("AB1"));
        issues.put("AB2", made("AB2"));
        stories.add(new Story("ST1", "A story", "Backlog", "High", null, List.of("AB1"), "", null));
        current = board();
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
                    public Board save(final Revision at, final Writes writes) {
                        return written();
                    }

                    @Override
                    public Board setFields(
                            final Revision at, final String issue, final Fields fields) {
                        return written();
                    }

                    @Override
                    public Board setText(final Revision at, final String id, final TextEdit edit) {
                        return written();
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision at, final String issue, final List<String> blockedBy) {
                        return written();
                    }

                    @Override
                    public Board setStoryIssues(
                            final Revision at, final String story, final List<String> ids) {
                        return written();
                    }

                    @Override
                    public NewIssue.Added createIssue(final Revision at, final NewIssue made) {
                        issues.put("AB9", made("AB9"));
                        return new NewIssue.Added("AB9", written());
                    }

                    @Override
                    public NewIdea.Added createIdea(final Revision at, final NewIdea idea) {
                        issues.put("AB8", made("AB8"));
                        stories.add(
                                new Story(
                                        "ST8",
                                        "Tag stories",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AB8"),
                                        "",
                                        null));
                        return new NewIdea.Added("ST8", List.of("AB8"), written());
                    }

                    @Override
                    public void comment(final String issue, final String text) {}

                    @Override
                    public String storyState(final List<String> states) {
                        return states.isEmpty() ? "Backlog" : states.getFirst();
                    }

                    @Override
                    public Map<String, String> callerComments(
                            final String caller,
                            final Map<String, String> from,
                            final List<Command> written,
                            final Map<String, CommandOutcome.Created> created) {
                        named.add(caller);
                        return Map.of();
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        // The queues the planner serves its calls with.
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        final BoardService service =
                BoardService.of(
                        projects.tracker(), changes, queues, Problems.ITEMS, CallBudget.DEFAULT);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                RunOperations.over(projects, changes),
                                new EditsController(service),
                                new FieldsOfManyController(projects.tracker(), changes, queues),
                                new BoardChangeController(projects.tracker(), changes, service))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    /**
     * Each write a task may call, by its operation: method, path and body ({@code SEEN} for the
     * versions).
     */
    static Stream<Arguments> writes() {
        return Stream.of(
                Arguments.of(
                        "moveIssues",
                        "POST",
                        "/states",
                        "{\"moves\":[{\"issue\":\"AB1\",\"to\":\"Implementing\"}]}"),
                Arguments.of("comment", "POST", "/issues/AB1/comments", "{\"text\": \"A note.\"}"),
                Arguments.of(
                        "setIssueFields",
                        "PUT",
                        "/issues/AB1/fields",
                        "{\"size\":\"M\",\"seen\":SEEN}"),
                Arguments.of(
                        "setIssueText",
                        "PUT",
                        "/issues/AB1/text",
                        "{\"title\":\"One\",\"seen\":SEEN}"),
                Arguments.of(
                        "setBlockedBy",
                        "PUT",
                        "/issues/AB1/blockedBy",
                        "{\"blockedBy\":[\"AB2\"],\"seen\":SEEN}"),
                Arguments.of(
                        "setWorker",
                        "PUT",
                        "/issues/AB1/worker",
                        "{\"worker\":\"MANUAL\",\"seen\":SEEN}"),
                Arguments.of(
                        "setStoryIssues",
                        "PUT",
                        "/stories/ST1/issues",
                        "{\"issues\":[\"AB1\",\"AB2\"],\"seen\":SEEN}"),
                Arguments.of(
                        "setStoryText",
                        "PUT",
                        "/stories/ST1/text",
                        "{\"title\":\"Story one\",\"seen\":SEEN}"),
                Arguments.of(
                        "setPriority",
                        "PUT",
                        "/stories/ST1/priority",
                        "{\"priority\":\"Low\",\"seen\":SEEN}"),
                Arguments.of(
                        "createIssue",
                        "POST",
                        "/issues",
                        "{\"repository\": \"porelo-store\", \"title\": \"New\","
                                + " \"mustBeTrue\": \"It holds.\", \"seen\": {}}"),
                Arguments.of(
                        "createStory",
                        "POST",
                        "/stories",
                        "{\"idea\": " + IDEA + ", \"seen\": {}}"),
                Arguments.of(
                        "applyBoardChange",
                        "POST",
                        "/changes",
                        "{\"updates\":[{\"issue\":\"AB1\",\"size\":\"M\"}]}"),
                Arguments.of(
                        "setFieldsOfMany",
                        "PUT",
                        "/fields",
                        "{\"issues\":[{\"issue\":\"AB1\",\"size\":\"M\"}]}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("writes")
    void aTasksWriteReachesTheStoreNamingTheTask(
            final String operation, final String method, final String path, final String body)
            throws Exception {
        // Harm: a task's write through an operation open to it that the tracker shows unnamed.
        final String sent = body.replace("SEEN", Seens.of(current));
        mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                                        HttpMethod.valueOf(method), "/projects/alpha" + path)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(sent)
                                .requestAttr(Caller.ATTRIBUTE, new Caller(TASK)))
                .andExpect(status().is2xxSuccessful());

        assertThat(named).as("%s names the task", operation).isNotEmpty().containsOnly(TASK);
    }
}
