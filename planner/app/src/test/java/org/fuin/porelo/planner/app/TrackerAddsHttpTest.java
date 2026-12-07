package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TopicLabels;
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

    private final FakeIssues fake = new FakeIssues();

    private MockMvc mvc;

    private ChangesRegistry changes;

    @BeforeEach
    void serve() throws Exception {
        final FakeIssues.BoardBuilder board = fake.board(BOARD);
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
        board.field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                .field(FieldNames.STATUS, BoardField.Kind.SELECT, "Idea", "Finished")
                .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual")
                .field(
                        FieldNames.SIZE,
                        BoardField.Kind.SELECT,
                        IssueMapping.SIZES.toArray(String[]::new))
                .field(
                        FieldNames.PRIORITY,
                        BoardField.Kind.SELECT,
                        Story.PRIORITIES.toArray(String[]::new));
        for (final String repository : List.of("porelo-store", "porelo-other")) {
            for (final TopicLabels.Label label : TopicLabels.ALL) {
                fake.label(
                        FORGE + "/example-org/" + repository,
                        new IssueLabel(label.name(), label.color(), label.description()));
            }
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
                        new Work(Map.of(), List.of()),
                        "c0ffee0",
                        states -> null,
                        "github",
                        BOARD);
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> TOKEN, Duration.ofSeconds(30), System::nanoTime);
        final Projects projects =
                new Projects(
                        (name, repository, branch) ->
                                StoreConfiguration.adapters(
                                                tokens, adapter -> fake, Duration.ofSeconds(5))
                                        .open(name, project, () -> project),
                        new WorkRecord(
                                Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime),
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                new EditsController(
                                        BoardService.of(
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setControllerAdvice(new Problems(projects))
                        .build();
        mvc.perform(put("/projects/alpha").contentType(MediaType.APPLICATION_JSON).content(SOURCE))
                .andExpect(status().isNoContent());
    }

    @AfterEach
    void close() {
        changes.close();
    }

    /** The scopes the tracker was asked to make an issue in, in order. */
    private List<String> made() {
        return fake.log().stream()
                .filter(call -> call.fn() == FakeIssues.Fn.CREATE)
                .map(FakeIssues.Call::target)
                .map(String::valueOf)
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
        assertThat(made())
                .as("the issues the tracker made")
                .containsExactly(FORGE + "/example-org/porelo-other");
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
                .containsExactly(
                        FORGE + "/example-org/porelo-store", FORGE + "/example-org/porelo-other");
    }
}
