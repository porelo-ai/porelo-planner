package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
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
import tools.jackson.databind.JsonNode;

/** The moves call as the window posts it: checked, saved through the store, refused by name. */
class MovesEndpointTest {

    /** The project's work rules. */
    private static final Work RULES =
            new Work(
                    Map.of(
                            "Building",
                            new WorkRule(
                                    List.of("Backlog"),
                                    "Review",
                                    null,
                                    null,
                                    WorkRule.Per.STORY,
                                    List.of("AGENT"),
                                    "Build it.",
                                    Map.of("claude", "claude-opus-5-5"),
                                    Roles.forRule(null, null))),
                    List.of());

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private final List<Writes> saved = new ArrayList<>();

    private @Nullable RuntimeException failure;

    private boolean keeps;

    private Board current = board("r1", "Backlog");

    private MockMvc mvc;

    private ChangesRegistry changes;

    private static Board board(final String revision, final String state) {
        return board(revision, state, state);
    }

    private static Board board(final String revision, final String state, final String issueState) {
        return new Board(
                new Revision(revision),
                new Workflow(
                                List.of("Backlog", "Building", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "ST1", "A story", state, "High", null, List.of("AB01"), "", null)),
                List.of(
                        new Issue(
                                "AB01",
                                "porelo-store",
                                "An issue",
                                issueState,
                                "S",
                                List.of(),
                                null,
                                null,
                                "")));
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
                        if (failure instanceof StoreException.PartlySaved) {
                            // The repositories pushed first now hold the save.
                            current = MovesEndpointTest.board("r2", "Backlog");
                        }
                        if (failure != null) {
                            throw failure;
                        }
                        saved.add(writes);
                        current =
                                MovesEndpointTest.board(
                                        "r2", writes.issues().getOrDefault("AB01", "Backlog"));
                        return current;
                    }

                    @Override
                    public boolean keepsReasons() {
                        return keeps;
                    }
                };
        final Projects projects = TestProjects.of(Openers.ruled(() -> store, () -> RULES));
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        // The app's own queues: a save is written on the call and its end read by getSave.
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker())),
                                RunOperations.over(projects, changes),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    @Test
    void aBatchIsSavedAndEveryFollowingWindowIsToldTheNewBoard() throws Exception {
        // A save the windows are not told of leaves every other window showing the old board.
        final Changes.Subscription window = changes.subscribe("alpha");

        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB01"))
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"));

        assertThat(saved).as("one save with the issue's new state").hasSize(1);
        assertThat(saved.get(0).issues()).containsExactly(Map.entry("AB01", "Review"));
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aBatchOverAnItemChangedSinceItWasSeenIsRefusedAndSavesNothing() throws Exception {
        // A save over an item the window no longer shows as it stands would undo someone else's
        // change.
        moves(
                        "{\"seen\": "
                                + Seens.stale(current)
                                + ", \"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:ItemChanged"))
                .andExpect(jsonPath("$.parameters.changed[0]").value("AB01"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aBatchWhoseSeenNamesMoreThan2000ItemsIsRefusedWithFixedWordsAndSavesNothing()
            throws Exception {
        // Harm: a caller makes the planner hold and walk an unbounded map of versions per write.
        final String batch = ", \"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}";
        moves("{\"seen\": " + Seens.padded(current, 2001) + batch)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(
                        jsonPath("$.detail")
                                .value(
                                        "The body names no versions seen by item id, or more"
                                                + " than 2000."));
        assertThat(saved).as("nothing saved").isEmpty();

        moves("{\"seen\": " + Seens.padded(current, 2000) + batch).andExpect(status().isAccepted());
        assertThat(saved).as("2000 versions are taken").hasSize(1);
    }

    @Test
    void aMoveIntoAWorkingStateIsRefusedByNameWithItsParameters() throws Exception {
        // The window offers the work only when it reads this refusal by its name.
        moves("{\"moves\": [{\"story\": \"ST1\", \"to\": \"Building\"}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:EnteredOnlyByWork"))
                .andExpect(jsonPath("$.parameters.item").value("ST1"))
                .andExpect(jsonPath("$.parameters.to").value("Building"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void anAgentsIssueNoRunWorksIsMovedIntoAWorkingStateAndReadsAsWorkStartedElsewhere()
            throws Exception {
        // Harm: work begun outside this planner kept off the board, or shown as this planner's.
        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Building\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB01"));
        assertThat(saved).as("one save").hasSize(1);
        assertThat(saved.get(0).issues())
                .as("the issue's new state")
                .containsExactly(Map.entry("AB01", "Building"));

        mvc.perform(get("/projects/alpha/stories/ST1/issues"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issues[0].state").value("Building"));
        mvc.perform(get("/projects/alpha/issues/AB01/work"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.work.noRunHere").value(true));
    }

    @Test
    void aMoveNamingBothOrNeitherItemIsRefusedBeforeTheStoreIsAsked() throws Exception {
        // A move naming both would save whichever the planner happened to read.
        moves("{\"moves\": [{\"story\": \"ST1\", \"issue\": \"AB01\"," + " \"to\": \"Review\"}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        moves("{\"moves\": [{\"to\": \"Review\"}]}")
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        moves("{\"seen\": " + Seens.of(current) + "}")
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aBodyOrStateThatIsNoNameIsRefusedWithoutRepeatingIt() throws Exception {
        // A refusal repeating the body would show whatever a caller put there, a secret too.
        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"/home/x:pw\"}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.to").value(""));
        final String body =
                moves("{\"revision\": token123secret}")
                        .andExpect(status().isUnprocessableContent())
                        .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(body).as("the parser's words are not repeated").doesNotContain("token123secret");
        moves("{\"moves\": [{\"issue\": \"../x\", \"to\": \"Review\"}]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:InvalidName"));
    }

    @Test
    void anIssueTheStoreCannotSaveIsRefusedAsNotAllowedNamingIt() throws Exception {
        // The window must learn why a move stayed unsaved, and which issue holds it.
        failure =
                new StoreException.NotSavable(
                        "AB01", "AB01 cannot take the move: its stage record is not valid JSON");
        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("AB01"))
                .andExpect(jsonPath("$.parameters.from").value("Backlog"))
                .andExpect(jsonPath("$.parameters.to").value("Review"))
                .andExpect(
                        jsonPath("$.parameters.reason")
                                .value(
                                        "AB01 cannot take the move: its stage record is not"
                                                + " valid JSON"));
    }

    @Test
    void aPartlySavedBatchIsToldToEveryWindow() throws Exception {
        // The windows not told would show a board some repositories no longer hold.
        final Changes.Subscription window = changes.subscribe("alpha");
        failure =
                new StoreException.PartlySaved("porelo-store", List.of("porelo-other"), "refused");
        final String save =
                saveOf(
                        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                                .andExpect(status().isAccepted()));
        assertThat(SaveEnds.ended(mvc, "alpha", save).path("state").asString())
                .as("the save held for the person")
                .isEqualTo("HELD");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the board the pushed repositories hold")
                .contains("r2");
    }

    @Test
    void aPartlySavedBatchEndsHeldNamingTheRepositoryThatFailed() throws Exception {
        // A half-made move told as saved, or held without the repository the person must look at,
        // would hide what the remotes now hold.
        failure =
                new StoreException.PartlySaved(
                        "porelo-store", List.of("porelo-other", "porelo-third"), "refused");
        final JsonNode held =
                SaveEnds.ended(
                        mvc,
                        "alpha",
                        saveOf(
                                moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                                        .andExpect(status().isAccepted())));
        assertThat(held.path("state").asString()).isEqualTo("HELD");
        assertThat(held.path("reason").asString())
                .as("the reason names the repository that failed")
                .contains("porelo-store");
        assertThat(held.path("items").toString()).isEqualTo("[\"AB01\"]");
        assertThat(saved).as("nothing written through the fake").isEmpty();
    }

    @Test
    void aPreviewAnswersEveryIssueThatMovesWithItsDigestAndSavesNothing() throws Exception {
        // Harm: a preview that writes, so a person who cancels has moved the story already.
        current = board("r1", "Review", "Review");
        preview("{\"moves\": [{\"story\": \"ST1\", \"to\": \"Finished\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("r1"))
                .andExpect(
                        jsonPath("$.digest")
                                .value(org.hamcrest.Matchers.matchesPattern("[0-9a-f]{64}")))
                .andExpect(jsonPath("$.issues[0].id").value("AB01"))
                .andExpect(jsonPath("$.issues[0].repository").value("porelo-store"))
                .andExpect(jsonPath("$.issues[0].from").value("Review"))
                .andExpect(jsonPath("$.issues[0].to").value("Finished"))
                .andExpect(jsonPath("$.stories[0].id").value("ST1"))
                // A finish names every issue it takes along.
                .andExpect(jsonPath("$.warnings[0].kind").value("ISSUES_ALONG"));

        assertThat(saved).as("nothing saved").isEmpty();
        assertThat(current.revision().value()).as("the board as it was").isEqualTo("r1");
    }

    @Test
    void aSaveSentWithTheDigestOfAnotherBatchIsRefusedAndSavesNothing() throws Exception {
        // Harm: a confirmation given for one batch saving another.
        final String shown =
                preview("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        mvc.perform(
                        post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        Previewed.moves(
                                                "{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Finished\"}]}",
                                                shown)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:PreviewChanged"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aSaveWithoutAPreviewsDigestIsRefusedAndSavesNothing() throws Exception {
        // Harm: a window not built for the preview saving a move nobody was warned of.
        mvc.perform(
                        post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aPreviewOfAnUnknownProjectOrItemAnswers404AndMovesNothing() throws Exception {
        // Harm: a move saved where its preview could not be answered.
        mvc.perform(
                        post("/projects/unknown/moves/preview")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NoSuchProject"));
        preview("{\"moves\": [{\"issue\": \"AB99\", \"to\": \"Review\"}]}")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NoSuchIssue"));
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aStoryBreakingTheStoriesRulesIsPreviewedAndSavedAsAnyOther() throws Exception {
        // Harm: a breach that is only to be shown holds back or warns a move the person chose.
        current = ranked(board("r1", "Review", "Review"), "Lowest", "Highest");
        final String body = "{\"moves\": [{\"story\": \"ST1\", \"to\":" + " \"Finished\"}]}";

        // The finish's own warning alone: the breach adds none.
        preview(body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.warnings.length()").value(1))
                .andExpect(jsonPath("$.warnings[0].kind").value("ISSUES_ALONG"));
        moves(body)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB01"));

        assertThat(saved).as("the move saved as any other").hasSize(1);
        assertThat(saved.get(0).issues()).containsExactly(Map.entry("AB01", "Finished"));
    }

    @Test
    void aStorysReasonReachesTheStoreForTheStoryAndTheIssueItsMoveCloses() throws Exception {
        // Harm: the wire drops the person's sentence, or gives it to the wrong items.
        keeps = true;
        current = board("r1", "Review");
        final String body =
                "{\"moves\": [{\"story\": \"ST1\", \"to\":"
                        + " \"Finished\", \"reason\": \" Built as asked. \"}]}";

        moves(body).andExpect(status().isAccepted());

        final Writes.Reason kept = new Writes.Reason("Finished", "Built as asked.");
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).storyReasons()).containsExactly(Map.entry("ST1", kept));
        assertThat(saved.get(0).issueReasons()).containsExactly(Map.entry("AB01", kept));
    }

    @Test
    void aReasonOnAMoveIntoAnOpenStateIsRefusedInPreviewAndSaveWithNothingWritten()
            throws Exception {
        // Harm: a sentence for a close written to an open item, or refused only after a write.
        keeps = true;
        final String body =
                "{\"moves\": [{\"issue\": \"AB01\", \"to\":"
                        + " \"Review\", \"reason\": \"Why not.\"}], \"confirm\": true}";

        preview(body)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("AB01"));
        mvc.perform(
                        post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("MoveNotAllowed"));
        assertThat(saved).as("nothing written").isEmpty();
    }

    @Test
    void aStoryShownClosedAlreadyStillHandsItsReasonToTheStoreSoAFailedCommentIsWritten()
            throws Exception {
        // Harm: a reason whose comment failed after the close can never be written, since the
        // move changes no state any more.
        keeps = true;
        current = board("r1", "Finished");
        final String body =
                "{\"moves\": [{\"story\": \"ST1\", \"to\":"
                        + " \"Finished\", \"reason\": \"Built.\"}]}";

        moves(body).andExpect(status().isAccepted());

        assertThat(saved).as("handed to the store").hasSize(1);
        assertThat(saved.get(0).issues()).as("no state changes").isEmpty();
        assertThat(saved.get(0).storyReasons()).containsOnlyKeys("ST1");
    }

    @Test
    void aBatchThatChangesNothingQueuesNoSaveAndAnswersItsItemsUnchanged() throws Exception {
        // Harm: a save id that no save stands behind, which the window and an agent ask getSave
        // about and are told it does not exist.
        current = board("r1", "Review");
        final String body = "{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}";

        moves(body)
                .andExpect(jsonPath("$.save").doesNotExist())
                .andExpect(jsonPath("$.items[0].id").value("AB01"))
                .andExpect(jsonPath("$.items[0].state").value("UNCHANGED"));
        assertThat(saved).as("nothing written").isEmpty();
    }

    @Test
    void aReasonOnAStoreThatKeepsNoneIsRefusedInPreviewAndBeforeTheDigestOfTheSave()
            throws Exception {
        // Harm: a window that offered a reason anyway learns only after the person confirmed.
        current = board("r1", "Review");
        final String body =
                "{\"moves\": [{\"issue\": \"AB01\", \"to\":"
                        + " \"Finished\", \"reason\": \"Built.\"}], \"confirm\": true}";

        preview(body)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("MoveNotAllowed"))
                .andExpect(jsonPath("$.parameters.item").value("AB01"));
        mvc.perform(
                        post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        body.replace(
                                                "\"confirm\"",
                                                "\"seen\": "
                                                        + Seens.of(current)
                                                        + ", \"confirm\"")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(
                        jsonPath("$.detail")
                                .value(org.hamcrest.Matchers.containsString("keeps no reason")));
        assertThat(saved).as("nothing written").isEmpty();
    }

    @Test
    void theWorkflowSaysWhetherItsStoreKeepsAReason() throws Exception {
        // Harm: a window asking for a sentence its store drops, or never asking where it is kept.
        mvc.perform(get("/projects/alpha/workflow"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reasons").value(false));
        keeps = true;
        mvc.perform(get("/projects/alpha/workflow"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reasons").value(true));
    }

    /** The board with its story's priority and its issue's, the story ranked as given. */
    private static Board ranked(final Board board, final String story, final String issue) {
        final Story held = board.stories().get(0);
        final Issue own = board.issues().get(0);
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(
                        new Story(
                                held.id(),
                                held.title(),
                                held.state(),
                                story,
                                held.size(),
                                held.issues(),
                                held.description(),
                                held.link())),
                List.of(
                        new Issue(
                                own.id(),
                                own.repository(),
                                own.title(),
                                own.state(),
                                own.size(),
                                own.blockedBy(),
                                own.parent(),
                                own.link(),
                                own.text(),
                                own.worker(),
                                own.risk(),
                                own.estimate(),
                                own.minutes(),
                                issue,
                                List.of(),
                                List.of())));
    }

    private static String saveOf(final ResultActions answer) throws Exception {
        return new tools.jackson.databind.json.JsonMapper()
                .readTree(answer.andReturn().getResponse().getContentAsString())
                .path("save")
                .asString();
    }

    /** Posts a batch as the window does: its preview first, then the save with its digest. */
    private ResultActions moves(final String body) throws Exception {
        final String preview = preview(body).andReturn().getResponse().getContentAsString();
        return mvc.perform(
                post("/projects/alpha/moves")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(Previewed.moves(body, preview)));
    }

    /** Previews a batch as the window does: without the versions its save sends. */
    private ResultActions preview(final String body) throws Exception {
        return mvc.perform(
                post("/projects/alpha/moves/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(withoutSeen(body)));
    }

    private static String withoutSeen(final String body) {
        try {
            final tools.jackson.databind.JsonNode parsed =
                    new tools.jackson.databind.json.JsonMapper().readTree(body);
            if (parsed instanceof tools.jackson.databind.node.ObjectNode object) {
                object.remove("seen");
                return object.toString();
            }
        } catch (final tools.jackson.core.JacksonException e) {
            // A body that is no JSON goes as it is, so its own refusal is what the test reads.
        }
        return body;
    }
}
