package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The priority call as the window sends it: checked, saved through the store, refused by name. */
class PriorityEndpointTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private final List<Writes> saved = new ArrayList<>();

    private @Nullable RuntimeException failure;

    private Board current = board("r1", "High");

    private MockMvc mvc;

    private ChangesRegistry changes;

    /** ST1 at the given priority, with one issue. */
    private static Board board(final String revision, final String priority) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story(
                                "ST1",
                                "A story",
                                "Backlog",
                                priority,
                                null,
                                List.of("AB01"),
                                "",
                                null)),
                List.of(
                        new Issue(
                                "AB01",
                                "porelo-store",
                                "An issue",
                                "Backlog",
                                "S",
                                List.of(),
                                null,
                                null,
                                "",
                                Worker.AGENT,
                                Risk.ORDINARY)),
                new Work(Map.of(), List.of()));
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
                    public Board save(final Revision revision, final Writes writes) {
                        if (failure != null) {
                            throw failure;
                        }
                        saved.add(writes);
                        current =
                                PriorityEndpointTest.board(
                                        "r2", writes.priorities().getOrDefault("ST1", "High"));
                        return current;
                    }
                };
        final Projects projects = new Projects((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(new BoardController(projects, changes))
                        .setControllerAdvice(new Problems(projects))
                        .build();
        mvc.perform(put("/projects/alpha").contentType(MediaType.APPLICATION_JSON).content(SOURCE))
                .andExpect(status().isNoContent());
    }

    @AfterEach
    void close() {
        changes.close();
    }

    @Test
    void aPriorityIsSavedAnsweredWithTheNewRevisionAndToldToEveryWindow() throws Exception {
        // A priority the windows are not told of leaves every other window sorting the old way.
        final Changes.Subscription window = changes.subscribe("alpha");

        priority("ST1", "{\"priority\": \"Lowest\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r2"))
                // Without the new version an agent reads the story again before its next write.
                .andExpect(jsonPath("$.versions.ST1").isString());

        assertThat(saved).as("one save").hasSize(1);
        assertThat(saved.get(0).priorities())
                .as("the save sets the priority of the story named")
                .isEqualTo(Map.of("ST1", "Lowest"));
        assertThat(saved.get(0).stories()).as("the save moves no story").isEmpty();
        assertThat(saved.get(0).issues()).as("the save moves no issue").isEmpty();
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void thePriorityAStoryHasAlreadySavesNothingAndAnswersTheCurrentRevision() throws Exception {
        // A save of nothing would still commit and push an empty change to the store.
        priority("ST1", "{\"priority\": \"High\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r1"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aPriorityOverAStoryChangedSinceItWasSeenIsRefusedAndSavesNothing() throws Exception {
        // A save over an item the window no longer shows as it stands would undo someone else's
        // change.
        priority("ST1", "{\"priority\": \"Low\", \"seen\": " + Seens.stale(current) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"))
                .andExpect(jsonPath("$.parameters.changed[0]").value("ST1"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aStoryTheBoardNoLongerHoldsIsAnsweredAsGone() throws Exception {
        // A priority saved for no story would write a head the board does not hold; the window
        // that saw it is told it is gone, so it reads the board again.
        priority("ST9", "{\"priority\": \"Low\", \"seen\": {\"ST9\": \"" + "a".repeat(64) + "\"}}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"))
                .andExpect(jsonPath("$.parameters.items[0].id").value("ST9"))
                .andExpect(jsonPath("$.parameters.items[0].gone").value(true));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aBodyThatIsNoPriorityChangeIsRefusedAsABadRequestWithoutRepeatingIt() throws Exception {
        // A sixth value would write a head the stories index refuses, a server error would hide
        // why, and a refusal repeating the body would show whatever a caller put there.
        for (final String body :
                List.of(
                        "{\"priority\": \"Urgent\", \"seen\": " + Seens.of(current) + "}",
                        "{\"priority\": \"high\", \"seen\": " + Seens.of(current) + "}",
                        "{\"priority\": \"token123secret\", \"seen\": " + Seens.of(current) + "}",
                        "{\"priority\": 1, \"seen\": " + Seens.of(current) + "}",
                        "{\"priority\": \"Low\"}",
                        "{\"seen\": " + Seens.of(current) + "}",
                        "{\"priority\": \"Low\", \"revision\": 1}",
                        "{\"priority\": \"Low\", \"seen\": "
                                + Seens.of(current)
                                + ", \"token123secret\": 1}",
                        "{\"revision\": token123secret}",
                        "[]")) {
            final String answer =
                    priority("ST1", body)
                            .andExpect(status().isBadRequest())
                            .andExpect(
                                    jsonPath("$.type")
                                            .value("urn:porelo-planner:PriorityNotAllowed"))
                            .andExpect(jsonPath("$.parameters.story").value("ST1"))
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            assertThat(answer)
                    .as("the refusal of %s does not repeat it", body)
                    .doesNotContain("token123secret");
        }
        priority("st1", "{\"priority\": \"Low\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:InvalidName"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aStoryTheStoreCannotSaveIsRefusedAsNotAllowedNamingIt() throws Exception {
        // The window must learn why the priority stayed unsaved, and which story holds it.
        failure = new StoreException.NotSavable("ST1", "its head holds 2 priority members");
        priority("ST1", "{\"priority\": \"Low\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"));
    }

    @Test
    void aStoreThatSavesNoPriorityIsAnsweredAsNotOffered() throws Exception {
        // A bare server error would leave the window unable to tell a missing feature from a fault.
        failure = new UnsupportedOperationException("This store does not save");
        priority("ST1", "{\"priority\": \"Low\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NotOffered"));
    }

    @Test
    void aPriorityBelowTheStorysOpenIssuesIsRefusedAndOneAboveIsSaved() throws Exception {
        // Harm: a story saved below its issues, or a higher setting by hand refused.
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        current.stories(),
                        current.issues().stream().map(issue -> issue.withPriority("High")).toList(),
                        current.work(),
                        current.repositories());

        priority("ST1", "{\"priority\": \"Low\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("MoveNotAllowed"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("AB01")))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(jsonPath("$.parameters.from").value("Backlog"))
                .andExpect(
                        jsonPath("$.parameters.reason")
                                .value(org.hamcrest.Matchers.containsString("AB01")));
        assertThat(saved).as("nothing is written for the refused priority").isEmpty();

        priority("ST1", "{\"priority\": \"Highest\", \"seen\": " + Seens.of(current) + "}")
                .andExpect(status().isOk());
        assertThat(saved).as("the higher priority is saved").hasSize(1);
    }

    private ResultActions priority(final String story, final String body) throws Exception {
        return mvc.perform(
                put("/projects/alpha/stories/" + story + "/priority")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }
}
