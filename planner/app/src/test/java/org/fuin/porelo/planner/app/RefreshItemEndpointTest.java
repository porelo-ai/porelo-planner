package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** One issue or story read anew from the tracker on request, mapped to HTTP. */
class RefreshItemEndpointTest {

    /** The ids the store was asked to read anew. */
    private final List<String> read = new ArrayList<>();

    /**
     * Whether the store reads single items, as the GitHub store does and a store that reads only
     * whole boards does not.
     */
    private boolean offered = true;

    /** A refusal the tracker gives, or null for none. */
    private @Nullable RuntimeException failure;

    /** Whether GitHub no longer holds porelo-lib#2. */
    private boolean gone;

    private Board current = board("r1", "Idea", "Two");

    private Board withoutIssue(final String revision) {
        return new Board(
                new Revision(revision),
                current.workflow(),
                current.stories(),
                List.of(),
                current.repositories(),
                List.of(),
                true,
                List.of());
    }

    private MockMvc mvc;

    private ChangesRegistry changes;

    /** A board of one story, porelo-lib#1, holding the issue porelo-lib#2. */
    private static Board board(final String revision, final String state, final String title) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story(
                                "porelo-lib#1",
                                "One",
                                state,
                                "High",
                                null,
                                List.of("porelo-lib#2"),
                                "",
                                null)),
                List.of(
                        new Issue(
                                        "porelo-lib#2",
                                        "porelo-lib",
                                        title,
                                        state,
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "")
                                .withNames(
                                        new org.fuin.porelo.planner.store.ItemNames(
                                                "porelo-lib#2",
                                                "porelo-lib#2",
                                                "example-org/porelo-lib#2"))),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-lib")),
                List.of(),
                true,
                List.of());
    }

    @BeforeEach
    void serve() {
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
                    public Board refreshItem(final String id) {
                        if (!offered) {
                            // As every store but the GitHub store answers it.
                            return PlanningStore.super.refreshItem(id);
                        }
                        final @Nullable RuntimeException refused = failure;
                        if (refused != null) {
                            throw refused;
                        }
                        read.add(id);
                        if (current.story(id).isEmpty() && current.issue(id).isEmpty()) {
                            throw new StoreException.NoSuchIssue(id);
                        }
                        if (gone) {
                            // Found gone on GitHub: dropped from the board, then refused.
                            current = withoutIssue("r3");
                            throw new StoreException.NoSuchIssue(id);
                        }
                        // The person changed the item by hand in the tracker.
                        current = RefreshItemEndpointTest.board("r2", "Finished", "Two, by hand");
                        return current;
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-lib.git", null);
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
    }

    @AfterEach
    void close() {
        changes.close();
    }

    private ResultActions refresh(final String item) throws Exception {
        return mvc.perform(post("/projects/alpha/items/{item}/refresh", item));
    }

    @Test
    void anIssueIsReadAnewAndAnsweredAsTheTrackerHoldsItNow() throws Exception {
        // Harm: an agent that changed an issue by hand is answered the board from before it.
        refresh("porelo-lib#2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"))
                .andExpect(jsonPath("$.issue.id").value("porelo-lib#2"))
                .andExpect(jsonPath("$.issue.title").value("Two, by hand"))
                .andExpect(jsonPath("$.story").doesNotExist());

        assertThat(read).as("the item asked of the store").containsExactly("porelo-lib#2");
    }

    @Test
    void aStoryIsReadAnewWithItsIssues() throws Exception {
        refresh("porelo-lib#1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"))
                .andExpect(jsonPath("$.story.id").value("porelo-lib#1"))
                .andExpect(jsonPath("$.story.state").value("Finished"))
                .andExpect(jsonPath("$.story.issues[0].title").value("Two, by hand"))
                .andExpect(jsonPath("$.issue").doesNotExist());
    }

    @Test
    void anItemNotHeldAnswersNoSuchIssue() throws Exception {
        refresh("porelo-lib#9")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title").value("NoSuchIssue"));
    }

    @Test
    void aStoreThatReadsNoSingleItemAnswersNotOffered() throws Exception {
        // Harm: a store that reads only whole boards answered a read it never made as done.
        offered = false;

        refresh("porelo-lib#2")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("NotOffered"));
        assertThat(read).as("nothing read").isEmpty();
    }

    @Test
    void anInvalidIdIsRefusedBeforeTheStoreIsAsked() throws Exception {
        refresh("not an id").andExpect(status().isBadRequest());
        assertThat(read).as("nothing read").isEmpty();
    }

    @Test
    void everyStreamOfTheProjectIsToldTheBoardReadAnew() throws Exception {
        // Harm: the window keeps showing the item as it stood before the read.
        final Changes.Subscription window = changes.subscribe("alpha");
        assertThat(window.first().revision().value()).as("the board before").isEqualTo("r1");

        refresh("porelo-lib#2").andExpect(status().isOk());

        assertThat(window.next(Duration.ofSeconds(5)))
                .as("the board the stream is told")
                .hasValueSatisfying(board -> assertThat(board.revision().value()).isEqualTo("r2"));
        window.close();
    }

    @Test
    void anItemFoundGoneIsDroppedFromTheStreamsThoughTheCallIsRefused() throws Exception {
        // Harm: an issue deleted on GitHub stays on the window's board after the planner knows.
        gone = true;
        final Changes.Subscription window = changes.subscribe("alpha");
        window.first();

        refresh("porelo-lib#2").andExpect(status().isNotFound());

        assertThat(window.next(Duration.ofSeconds(5)))
                .as("the board without the item")
                .hasValueSatisfying(board -> assertThat(board.issues()).isEmpty());
        window.close();
    }

    @Test
    void aTrackerOutOfReachAnswersUnreachable() throws Exception {
        failure = new StoreException.Unreachable("porelo-lib", "GitHub did not answer");

        refresh("porelo-lib#2")
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.title").value("Unreachable"));
    }
}
