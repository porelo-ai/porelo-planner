package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** A project an adapter's tracker keeps, given a new issue and an idea as the window posts them. */
class TrackerAddsHttpTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final String IDEA =
            "{\"story\": {\"title\": \"Tag stories\", \"gain\": \"People find stories\","
                    + " \"test\": \"Tag one\", \"priority\": \"High\"}, \"issues\":"
                    + " [{\"repository\": \"porelo-other\", \"title\": \"Tags\", \"mustBeTrue\":"
                    + " \"A story can be tagged.\", \"size\": \"S\", \"worker\": \"Manual\"}]}";

    private static final String FORGE = "https://github.com";

    private static final String BOARD = FORGE + "/orgs/example-org/projects/7";

    private static final String TOKEN = "github_pat_http_test_0123456789";

    private static final Workflow WORKFLOW =
            new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished"));

    @TempDir Path state;

    private final StandInTracker tracker =
            new StandInTracker(new VirtualClock(), WORKFLOW.states(), () -> false);

    private MockMvc mvc;

    private ChangesRegistry changes;

    @BeforeEach
    void serve() throws Exception {
        for (final String repository : List.of("porelo-store", "porelo-other")) {
            tracker.labelsBut(repository, 0);
        }
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        "example-org",
                        "adapter",
                        "7",
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("porelo-store", "porelo-other")),
                        WORKFLOW,
                        "c0ffee0",
                        states -> null,
                        "github",
                        BOARD);
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> TOKEN, Duration.ofSeconds(30), System::nanoTime);
        final Projects projects =
                TestProjects.of(
                        (name, repository, branch) ->
                                StoreConfiguration.adapters(
                                                tokens,
                                                adapter -> (access, board) -> tracker,
                                                Duration.ofSeconds(5))
                                        .open(name, project, () -> project),
                        new WorkRecord(
                                Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime),
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        // The outbox's queues, as the planner writes a tracked board's saves.
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                new EditsController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                queues,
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
    }

    /** The scopes the tracker was asked to make an issue in, in order. */
    private List<String> made() {
        return tracker.take().stream()
                .filter(StandInTracker.Request::write)
                .flatMap(request -> request.batches().stream())
                .flatMap(List::stream)
                .filter(command -> command.startsWith("CreateIssue "))
                .map(command -> command.split(" ")[1])
                .toList();
    }

    @Test
    void aNewIssueIsAnsweredByItsTrackerReference() throws Exception {
        // Harm: a project an adapter keeps answering the window that it adds no issues.
        mvc.perform(
                        post("/projects/alpha/issues")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"repository\": \"porelo-other\", \"title\": \"An"
                                                + " idea\", \"mustBeTrue\": \"It holds.\","
                                                + " \"seen\": {}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("porelo-other#1"))
                .andExpect(jsonPath("$.revision").isNotEmpty());
        assertThat(made()).as("the issues the tracker made").containsExactly("porelo-other");
    }

    @Test
    void aNewStoryIsAnsweredByItsAndItsIssuesTrackerReferences() throws Exception {
        // Harm: a project an adapter keeps answering the window that it makes no stories.
        mvc.perform(
                        post("/projects/alpha/stories")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"idea\": " + IDEA + ", \"seen\": {}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("porelo-store#1"))
                .andExpect(jsonPath("$.issues[0]").value("porelo-other#1"))
                .andExpect(jsonPath("$.revision").isNotEmpty());
        assertThat(made())
                .as("the issues the tracker made, the story first")
                .containsExactly("porelo-store", "porelo-other");
    }
}
