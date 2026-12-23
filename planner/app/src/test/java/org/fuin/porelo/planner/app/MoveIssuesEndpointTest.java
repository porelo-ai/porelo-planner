package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Many issues moved to their states in one call, as an agent posts it. */
class MoveIssuesEndpointTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private final List<Writes> saved = new ArrayList<>();

    private int saveCalls;

    private int changedSaves;

    /** The save call, counted from 1, that the store fails as unreadable; 0 for none. */
    private int failingSave;

    private int edits;

    private boolean keeps;

    /** Each sub-issue's parent, by the sub-issue's id. */
    private final Map<String, String> parents = new LinkedHashMap<>();

    /** Each issue's priority, by its id; none for an issue not named. */
    private final Map<String, String> priorities = new LinkedHashMap<>();

    /** The issues that hold a warning that holds their work back. */
    private final java.util.Set<String> warned = new java.util.HashSet<>();

    private Map<String, String> states = initialStates();

    private Work work = work(List.of());

    /** The board's stories, none unless a test gives some. */
    private List<org.fuin.porelo.planner.store.Story> stories = List.of();

    private Board current = board("r1");

    private PlanningStore store;

    /** The issue another client moves right before the first save that writes it; empty: none. */
    private String underneath = "";

    /**
     * The issue another client holds back with a warning right before the first save that writes
     * it, so a move of it is refused when judged again; empty: none.
     */
    private String heldBack = "";

    /**
     * The issue whose state the store cannot hold, refused whenever a save writes it; empty: none.
     */
    private String unsavable = "";

    /** The issue another client rejects right after the first save stood; empty: none. */
    private String rejectedAfterFirstSave = "";

    /** Whether the store tells it tracks a GitHub project, whose saves go through an outbox. */
    private boolean onGitHub;

    private WorkRecord records;

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;

    private MockMvc mvc;

    private ChangesRegistry changes;

    private Projects projects;

    private static Map<String, String> initialStates() {
        final Map<String, String> states = new LinkedHashMap<>();
        states.put("AB1", "Backlog");
        states.put("AB2", "Review");
        states.put("AB3", "Review");
        states.put("AB4", "Backlog");
        states.put("AB5", "Idea");
        return states;
    }

    private static Work work(final List<String> faults) {
        return new Work(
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
                faults);
    }

    private Board board(final String revision) {
        final List<Issue> issues = new ArrayList<>();
        states.forEach(
                (id, state) ->
                        issues.add(
                                new Issue(
                                        id,
                                        "porelo-store",
                                        "An issue" + (id.equals("AB1") ? edits : ""),
                                        state,
                                        "S",
                                        List.of(),
                                        parents.get(id),
                                        null,
                                        "",
                                        org.fuin.porelo.planner.store.Worker.AGENT,
                                        org.fuin.porelo.planner.store.Risk.ORDINARY,
                                        null,
                                        null,
                                        priorities.get(id),
                                        warned.contains(id)
                                                ? List.of(
                                                        new org.fuin.porelo.planner.store.Warning(
                                                                "ParentUnreadable",
                                                                "Its parent cannot be read.",
                                                                java.util.Set.of(
                                                                        org.fuin.porelo.planner
                                                                                .store.Warning
                                                                                .Concern.PARENT)))
                                                : List.of(),
                                        List.of())));
        return new Board(
                new Revision(revision),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Backlog",
                                        "Building",
                                        "Review",
                                        "Finished",
                                        "Rejected"),
                                List.of(),
                                List.of("Finished", "Rejected"))
                        .marked(List.of("Building"), "Review"),
                stories,
                issues);
    }

    @BeforeEach
    void serve() throws Exception {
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
                        saveCalls++;
                        if (saveCalls == failingSave) {
                            throw new StoreException.Unreadable("porelo-store", "gone");
                        }
                        if (changedSaves > 0) {
                            // Another change reached the issue between the judging and the save.
                            changedSaves--;
                            edits++;
                            current = MoveIssuesEndpointTest.this.board("r1");
                            throw new StoreException.Changed(List.of("AB1"));
                        }
                        if (!unsavable.isEmpty() && writes.issues().containsKey(unsavable)) {
                            throw new StoreException.NotSavable(
                                    unsavable,
                                    unsavable + " cannot take the move: its record is not valid");
                        }
                        final String moved = underneath;
                        if (!moved.isEmpty() && writes.issues().containsKey(moved)) {
                            // Another client moved the issue between the judging and the save.
                            underneath = "";
                            states.put(moved, "Review");
                            current = MoveIssuesEndpointTest.this.board("r1");
                            throw new StoreException.Changed(List.of(moved));
                        }
                        final String held = heldBack;
                        if (!held.isEmpty() && writes.issues().containsKey(held)) {
                            // Another client left the issue held back before the save.
                            heldBack = "";
                            warned.add(held);
                            current = MoveIssuesEndpointTest.this.board("r1");
                            throw new StoreException.Changed(List.of(held));
                        }
                        saved.add(writes);
                        states.putAll(writes.issues());
                        stories =
                                stories.stream()
                                        .map(
                                                story ->
                                                        writes.priorities().containsKey(story.id())
                                                                ? story.withPriority(
                                                                        writes.priorities()
                                                                                .get(story.id()))
                                                                : story)
                                        .toList();
                        current = MoveIssuesEndpointTest.this.board("r2");
                        final Board answered = current;
                        final String rejected = rejectedAfterFirstSave;
                        if (!rejected.isEmpty()) {
                            // Another client rejects an issue the batch does not touch, after the
                            // save answered and before the next one.
                            rejectedAfterFirstSave = "";
                            states.put(rejected, "Rejected");
                            current = MoveIssuesEndpointTest.this.board("r3");
                        }
                        return answered;
                    }

                    @Override
                    public boolean keepsReasons() {
                        return keeps;
                    }

                    @Override
                    public org.fuin.porelo.planner.store.Tracker tracker() {
                        return onGitHub
                                ? org.fuin.porelo.planner.store.Tracker.adapter("github", "GitHub")
                                : PlanningStore.super.tracker();
                    }
                };
        projects = TestProjects.of(Openers.ruled(() -> store, () -> work));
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
                                        projects.tracker(), changes, projects.tracker()::held))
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
    }

    /**
     * Serves the project as a GitHub project is served: its saves through the command runner and
     * its outbox on disk.
     *
     * @return the registry
     */
    private Projects serveThroughOutbox() throws Exception {
        onGitHub = true;
        changes.close();
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        final PlanningStore served = store;
        projects =
                TestProjects.of(
                        Openers.ruled(() -> served, () -> work), records, new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, projects::queue),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
        return projects;
    }

    private ResultActions moveIssues(final String body) throws Exception {
        return mvc.perform(
                post("/projects/alpha/states")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    @Test
    void queuedAndRefusedItemsAnswerTheirStatesAndARefusalMatchesItsSchema() throws Exception {
        // Harm: a client rejects a whole batch when a refusal writes null into a string member.
        final String answer =
                moveIssues(
                                """
                                {"moves":[{"issue":"AB1","to":"Review"},
                                          {"issue":"AB2","to":"Review"},
                                          {"issue":"AB4","to":"Nowhere"}]}
                                """)
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                        .andExpect(jsonPath("$.items[1].state").value("UNCHANGED"))
                        .andExpect(jsonPath("$.items[2].state").value("REFUSED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        ItemResultSchema.matchesQueued(answer, 2);
        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).as("the queued move saved").isEqualTo("SAVED");
        assertThat(ended.path("revision").asString())
                .as("the revision the save left")
                .isEqualTo(current.revision().value());
    }

    @Test
    void fiveMovesOfWhichTwoBreakARuleSaveThreeTogetherAndNameTheTwoWithTheirReasons()
            throws Exception {
        // Harm: one broken move holding back the others, or dropped without its reason.
        keeps = true;

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB1\", \"to\": \"Review\"},"
                                + "{\"issue\": \"AB2\", \"to\": \"Rejected\"},"
                                + "{\"issue\": \"AB3\", \"to\": \"Rejected\","
                                + " \"reason\": \"Done.\"},"
                                + "{\"issue\": \"AB4\", \"to\": \"Nowhere\"},"
                                + "{\"issue\": \"AB5\", \"to\": \"Backlog\", \"reason\": \"Why.\"}"
                                + "]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].id").value("AB1"))
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[2].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[3].id").value("AB4"))
                .andExpect(jsonPath("$.items[3].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[3].refusal.type")
                                .value("urn:porelo-planner:StateNotAllowed"))
                .andExpect(jsonPath("$.items[3].refusal.status").value(422))
                .andExpect(jsonPath("$.items[3].refusal.parameters.item").value("AB4"))
                .andExpect(jsonPath("$.items[4].state").value("REFUSED"))
                .andExpect(jsonPath("$.items[4].refusal.title").value("MoveNotAllowed"))
                .andExpect(
                        jsonPath("$.items[4].refusal.detail")
                                .value("A reason is taken only with a move into a closed state."));

        final Map<String, String> written = new LinkedHashMap<>();
        final Map<String, Writes.Reason> reasons = new LinkedHashMap<>();
        saved.forEach(
                writes -> {
                    written.putAll(writes.issues());
                    reasons.putAll(writes.issueReasons());
                });
        assertThat(written)
                .as("the three moves the rules allow, and no other")
                .containsOnly(
                        Map.entry("AB1", "Review"),
                        Map.entry("AB2", "Rejected"),
                        Map.entry("AB3", "Rejected"));
        assertThat(reasons)
                .as("the reason of the closing move is kept with it")
                .containsOnlyKeys("AB3");
    }

    @Test
    void anIssueAlreadyInItsStateIsUnchangedAndNothingIsSaved() throws Exception {
        // Harm: a commit for a move that changes nothing.
        moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Backlog\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("UNCHANGED"))
                .andExpect(jsonPath("$.items[0].refusal").doesNotExist());

        assertThat(saveCalls).as("the store is not asked").isZero();
    }

    @Test
    void anIssueTheStoreCannotSaveIsRefusedAloneAndTheOthersAreSaved() throws Exception {
        // Harm: one issue the store cannot hold fails the whole batch, so the moves the rules allow
        // are lost and the caller never learns which issue held them back.
        unsavable = "AB4";

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB1\", \"to\": \"Review\"},"
                                + "{\"issue\": \"AB4\", \"to\": \"Review\"}"
                                + "]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB1"))
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].id").value("AB4"))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[1].refusal.type")
                                .value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.items[1].refusal.parameters.item").value("AB4"))
                .andExpect(jsonPath("$.items[1].refusal.parameters.from").value("Backlog"))
                .andExpect(jsonPath("$.items[1].refusal.parameters.to").value("Review"));

        final Map<String, String> written = new LinkedHashMap<>();
        saved.forEach(writes -> written.putAll(writes.issues()));
        assertThat(written)
                .as("the move the store can hold is saved, the other is not")
                .containsOnly(Map.entry("AB1", "Review"));
    }

    @Test
    void aBoardChangedBetweenThePreviewAndTheSaveIsPreviewedAgainOnceAndSaved() throws Exception {
        // Harm: a move saved over an issue as it no longer stands, or refused for a change a
        // second look finds harmless.
        changedSaves = 1;

        final String answer =
                moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        assertThat(SaveEnds.endedOf(mvc, "alpha", answer).path("state").asString())
                .as("the save the answer names stands")
                .isEqualTo("SAVED");
        assertThat(saveCalls).as("one save refused as changed, one that stands").isEqualTo(2);
        assertThat(saved).as("the move saved once").hasSize(1);
    }

    @Test
    void aQueuedMoveAnotherWriterChangedUnderItEndsHeldWithItsReasonAndIsKeptOnce()
            throws Exception {
        // Harm: a queued move written over another writer's change, or its refusal lost, so the
        // agent never learns that it did not stand; or kept twice, so it is resent twice.
        final Projects projects = serveThroughOutbox();
        changedSaves = 1;

        final String answer =
                moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).as("the save held").isEqualTo("HELD");
        assertThat(ended.path("reason").asString())
                .as("held for the other writer's change")
                .isEqualTo("AB1 was changed elsewhere since it was read.");
        assertThat(saved).as("nothing written over the change").isEmpty();
        assertThat(((ProjectQueue) projects.queue("alpha", projects.store("alpha"))).pending())
                .as("the held save kept once")
                .hasSize(1);
    }

    @Test
    void anIssueAnotherClientMovedToTheTargetBeforeTheSaveIsFoundThereByTheSecondJudging()
            throws Exception {
        // Harm: the second judging is made on the board read before the other client's move, so a
        // call that move fulfilled already is refused as changed instead of answered unchanged.
        underneath = "AB1";

        moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB1"))
                .andExpect(jsonPath("$.items[0].state").value("UNCHANGED"));

        assertThat(saveCalls).as("the one save refused as changed, and no second").isEqualTo(1);
        assertThat(saved).as("nothing saved over the other client's move").isEmpty();
    }

    @Test
    void aSavedMoveTellsTheRevisionItLeftAndTheItemsItWrote() throws Exception {
        // Harm: an agent that cannot follow the stream never learns the revision its move left,
        // so it reads the board again for nothing or works on one before its own move.
        final String answer =
                moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).isEqualTo("SAVED");
        assertThat(ended.path("revision").asString()).as("the save's revision").isEqualTo("r2");
        assertThat(ended.path("items").toString()).as("the item it wrote").isEqualTo("[\"AB1\"]");
    }

    @Test
    void aBoardChangedAgainMovesNothingAndEndsHeldWithItemChanged() throws Exception {
        // Harm: a call that keeps trying against a board that keeps moving, or a move that did
        // not stand answered as though it did.
        changedSaves = 2;

        final String answer =
                moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                        .andExpect(
                                jsonPath("$.items[0].refusal.type")
                                        .value("urn:porelo-planner:ItemChanged"))
                        // Harm: told of a change without what stands now, the agent reads again.
                        .andExpect(
                                jsonPath("$.items[0].refusal.parameters.items[0].id").value("AB1"))
                        .andExpect(
                                jsonPath("$.items[0].refusal.parameters.items[0].issue.state")
                                        .value("Backlog"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).as("the save held").isEqualTo("HELD");
        assertThat(ended.path("reason").asString())
                .isEqualTo("AB1 was changed elsewhere since it was read.");
        assertThat(saveCalls).as("the save tried twice and no more").isEqualTo(2);
        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void aBatchOnABoardWhoseWorkRulesCannotBeReadIsSaved() throws Exception {
        // Harm: one bad line in the work rules keeps every issue where it stands.
        work = work(List.of("stories/work.yml: not YAML"));
        current = board("r1");

        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\"},"
                                + " {\"issue\": \"AB2\", \"to\": \"Rejected\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].refusal").doesNotExist())
                .andExpect(jsonPath("$.items[1].refusal").doesNotExist());
    }

    @Test
    void aBodyThatIsNoListOfMovesIsRefusedBeforeAnythingIsJudged() throws Exception {
        // Harm: a member the planner does not take, or too many moves, read as a smaller batch.
        final String move = "{\"issue\": \"AB1\", \"to\": \"Review\"}";
        moveIssues("{\"moves\": [" + move + "], \"other\": 1}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"Review\", \"other\": 1}]}")
                .andExpect(status().isUnprocessableContent());
        moveIssues("{\"moves\": []}").andExpect(status().isUnprocessableContent());
        moveIssues("{\"moves\": [" + (move + ",").repeat(200) + move + "]}")
                .andExpect(status().isUnprocessableContent());
        moveIssues("{\"moves\": [{\"issue\": \"AB1\", \"to\": \"/home/x:pw\"}]}")
                .andExpect(status().isUnprocessableContent());
        moveIssues("{\"moves\": [{\"issue\": \"../x\", \"to\": \"Review\"}]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:InvalidName"));

        assertThat(saveCalls).as("the store is not asked").isZero();
    }

    /** The states the saves wrote for one issue, in the order the store received them. */
    private List<String> savedStatesOf(final String issue) {
        return saved.stream()
                .map(writes -> writes.issues().get(issue))
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    @Test
    void anIssueMovedThroughTwoStagesIsSavedAsOneMoveEachAndTheTargetLast() throws Exception {
        // Harm: stages collapsed into one save, so the store's history lacks the states passed, or
        // saved out of order.
        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB5"))
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"));

        assertThat(savedStatesOf("AB5"))
                .as("one save per stage, then the target")
                .containsExactly("Backlog", "Review", "Rejected");
        assertThat(saveCalls).as("three saves, no more").isEqualTo(3);
    }

    @Test
    void nineteenIssuesMovedThroughOneStageSaveTheStageOnceForAllAndTheTargetsOnce()
            throws Exception {
        // Harm: one save per issue for its stage, so a batch of many staged moves outlasts the
        // agent's call before the planner answers.
        final StringBuilder moves = new StringBuilder();
        for (int n = 10; n < 29; n++) {
            states.put("AC" + n, "Backlog");
            moves.append(moves.isEmpty() ? "" : ",")
                    .append("{\"issue\": \"AC")
                    .append(n)
                    .append("\", \"to\": \"Rejected\", \"through\": [\"Review\"]}");
        }
        current = board("r1");

        moveIssues("{\"moves\": [" + moves + "]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[18].state").value("QUEUED"));

        assertThat(saveCalls).as("the stage once for all, then the targets").isEqualTo(2);
        assertThat(saved.getFirst().issues())
                .as("every issue's stage in the first save")
                .hasSize(19)
                .containsValue("Review")
                .doesNotContainValue("Rejected");
        for (int n = 10; n < 29; n++) {
            assertThat(savedStatesOf("AC" + n))
                    .as("AC%s's stage as a move of its own, then its target", n)
                    .containsExactly("Review", "Rejected");
        }
    }

    @Test
    void stagesOfDifferentListsAreSavedStepByStepKeepingEachIssuesOrder() throws Exception {
        // Harm: an issue's stages saved out of order when other issues pass through other ones,
        // or a stage saved once per issue.
        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Review\"]},"
                                + "{\"issue\": \"AB1\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB4\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[2].state").value("QUEUED"));

        assertThat(savedStatesOf("AB5")).containsExactly("Backlog", "Review", "Rejected");
        assertThat(savedStatesOf("AB1")).containsExactly("Review", "Rejected");
        assertThat(savedStatesOf("AB4")).containsExactly("Review", "Rejected");
        assertThat(saveCalls)
                .as("the first step in two saves by state, the second in one, the targets in one")
                .isEqualTo(4);
    }

    @Test
    void anIssueChangedUnderAStepTakenTogetherFailsAloneAndTheOthersReachTheirTargets()
            throws Exception {
        // Harm: one issue changed by another client stops every issue of the batch, a step that
        // stood is not counted, or a command never sent stays held for the owner account beside
        // the one sent again, so it could be written twice later.
        final Projects projects = serveThroughOutbox();
        underneath = "AB4";

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB1\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB4\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[2].state").value("QUEUED"));

        assertThat(savedStatesOf("AB1"))
                .as("its step stood once and counts, then its target")
                .containsExactly("Review", "Rejected");
        assertThat(savedStatesOf("AB4"))
                .as("judged alone on the board the other client left")
                .containsExactly("Rejected");
        assertThat(savedStatesOf("AB5"))
                .as("the one after it sent again, then its target")
                .containsExactly("Review", "Rejected");
        assertThat(((ProjectQueue) projects.queue("alpha", projects.store("alpha"))).pending())
                .as("nothing kept for the owner account")
                .isEmpty();
    }

    @Test
    void anIssueTheStoreCannotSaveInAStepTakenTogetherIsRefusedAloneAndTheOthersReachTheirTargets()
            throws Exception {
        // Harm: one issue the store cannot hold stops every issue that takes the same step, so
        // moves the store can hold are left in their first state.
        unsavable = "AB4";

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB1\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB4\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[1].refusal.type")
                                .value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.items[1].refusal.parameters.item").value("AB4"))
                .andExpect(jsonPath("$.items[2].state").value("QUEUED"));

        assertThat(savedStatesOf("AB1"))
                .as("its stage and its target")
                .containsExactly("Review", "Rejected");
        assertThat(savedStatesOf("AB4")).as("nothing of the issue the store cannot hold").isEmpty();
        assertThat(savedStatesOf("AB5"))
                .as("its stage and its target")
                .containsExactly("Review", "Rejected");
    }

    @Test
    void anotherIssueChangedBetweenTwoStagesLeavesTheMoveSavedOnTheBoardItWasJudgedOn()
            throws Exception {
        // Harm: a move judged whole is judged again half way on another client's change to an
        // issue it does not touch, and left PartlySaved in a stage it was never meant to stay in.
        states.put("AB2.1", "Idea");
        parents.put("AB2.1", "AB2");
        rejectedAfterFirstSave = "AB2";
        current = board("r1");

        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB2.1\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"));

        assertThat(savedStatesOf("AB2.1"))
                .as("every stage and the target, as judged")
                .containsExactly("Backlog", "Review", "Rejected");
    }

    @Test
    void twoIssuesThroughStagesAreJudgedStepByStepWithEachOther() throws Exception {
        // Harm: a sub-issue reopened with its parent in one batch is refused, its first stage
        // judged as though the parent stayed rejected, though both take that stage together.
        states.put("AB2", "Rejected");
        states.put("AB2.1", "Rejected");
        parents.put("AB2.1", "AB2");
        current = board("r1");

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB2.1\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]},"
                                + "{\"issue\": \"AB2\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("QUEUED"));

        assertThat(savedStatesOf("AB2.1")).containsExactly("Backlog", "Review");
        assertThat(savedStatesOf("AB2")).containsExactly("Backlog", "Review");
    }

    @Test
    void aStorysVersionStandsWhenOneOfItsIssuesFailsAndAnotherOfItWasSaved() throws Exception {
        // Harm: the story's version a completed save answered is dropped for an issue of it that
        // wrote nothing, so the agent reads the story again for no change it does not know.
        states.put("AB2", "Rejected");
        states.put("AB3", "Rejected");
        priorities.put("AB2", "High");
        priorities.put("AB3", "High");
        stories =
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "Done",
                                "Backlog",
                                "Low",
                                null,
                                List.of("AB2", "AB3"),
                                "",
                                null));
        heldBack = "AB3";
        current = board("r1");

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB2\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]},"
                                + "{\"issue\": \"AB3\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"));

        assertThat(current.story("ST1").orElseThrow().priority())
                .as("the story raised with the issue that stood")
                .isEqualTo("High");
    }

    @Test
    void aStorysVersionIsLeftOutWhenEveryIssueOfItFailsOnTheTargetSave() throws Exception {
        // Harm: the story's version after the stage save answered although the target save of
        // both its issues failed, and may have written the story's items since.
        states.put("AB2", "Rejected");
        states.put("AB3", "Rejected");
        priorities.put("AB2", "High");
        priorities.put("AB3", "High");
        stories =
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "Done",
                                "Backlog",
                                "Low",
                                null,
                                List.of("AB2", "AB3"),
                                "",
                                null));
        failingSave = 2;
        current = board("r1");

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB2\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]},"
                                + "{\"issue\": \"AB3\", \"to\": \"Review\","
                                + " \"through\": [\"Backlog\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"));
    }

    @Test
    void aStageTheWorkflowLacksRefusesItsIssueSavingNothingOfItWhileAnotherIsSaved()
            throws Exception {
        // Harm: the stages before a refused one saved, leaving the issue stranded half way.
        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Nowhere\", \"Review\"]},"
                                + " {\"issue\": \"AB1\", \"to\": \"Review\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("AB5"))
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(jsonPath("$.items[0].refusal.title").value("StateNotAllowed"))
                .andExpect(jsonPath("$.items[0].refusal.parameters.from").value("Backlog"))
                .andExpect(jsonPath("$.items[0].refusal.parameters.to").value("Nowhere"))
                .andExpect(jsonPath("$.items[1].state").value("QUEUED"));

        assertThat(savedStatesOf("AB5")).as("nothing saved of the refused issue").isEmpty();
        assertThat(savedStatesOf("AB1")).as("the other issue saved").containsExactly("Review");
    }

    @Test
    void aStoreThatFailsOnTheSecondStageAnswersPartlySavedNamingTheFirstAndNoVersion()
            throws Exception {
        // Harm: an issue left in a stage the answer does not name, or a version claimed for it.
        failingSave = 2;

        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(jsonPath("$.items[0].refusal.title").value("PartlySaved"))
                .andExpect(jsonPath("$.items[0].refusal.detail").value(containsString("Backlog")));

        assertThat(savedStatesOf("AB5")).as("the first stage stands").containsExactly("Backlog");
    }

    @Test
    void anIssueWhoseStageStoodInAStepTheStoreFailedPartWayIsAnsweredWithThatStage()
            throws Exception {
        // Harm: an issue the board shows moved into its stage answered as not saved, so the caller
        // moves it again from where it no longer stands.
        serveThroughOutbox();
        failingSave = 2;

        moveIssues(
                        "{\"moves\": ["
                                + "{\"issue\": \"AB1\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]},"
                                + "{\"issue\": \"AB4\", \"to\": \"Rejected\","
                                + " \"through\": [\"Review\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(jsonPath("$.items[0].refusal.title").value("PartlySaved"))
                .andExpect(
                        jsonPath("$.items[0].refusal.detail")
                                .value(containsString("AB1 was saved in part (Review)")))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[1].refusal.detail")
                                .value(
                                        org.hamcrest.Matchers.not(
                                                containsString("was saved in part"))));

        assertThat(savedStatesOf("AB1")).as("its stage stands").containsExactly("Review");
        assertThat(savedStatesOf("AB4")).as("nothing of the other stands").isEmpty();
    }

    @Test
    void aBatchThroughStagesNamesItsSaveWhichGetSaveAnswersSavedWithTheRevisionItLeft()
            throws Exception {
        // Harm: an agent told QUEUED with no save to read never learns how its moves ended.
        stagedSaveIsAnsweredSaved();
    }

    @Test
    void aBatchThroughStagesOfAGitHubProjectNamesItsSaveWhichGetSaveAnswersSaved()
            throws Exception {
        // Harm: a save written through the outbox's runner on the call kept nowhere getSave reads.
        serveThroughOutbox();
        stagedSaveIsAnsweredSaved();
    }

    private void stagedSaveIsAnsweredSaved() throws Exception {
        final String answer =
                moveIssues(
                                "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                        + " \"through\": [\"Backlog\", \"Review\"]},"
                                        + " {\"issue\": \"AB4\", \"to\": \"Nowhere\","
                                        + " \"through\": [\"Review\"]}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                        .andExpect(jsonPath("$.items[1].state").value("REFUSED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).as("the staged moves saved").isEqualTo("SAVED");
        assertThat(ended.path("revision").asString())
                .as("the revision the last save left")
                .isEqualTo(current.revision().value());
        assertThat(ended.path("items").toString())
                .as("the issue written, not the one refused")
                .isEqualTo("[\"AB5\"]");
        assertThat(savedStatesOf("AB5")).containsExactly("Backlog", "Review", "Rejected");
    }

    @Test
    void aBatchThroughStagesTheStoreStopsPartWayNamesItsSaveWhichGetSaveAnswersHeld()
            throws Exception {
        // Harm: a save stopped after its first stage stood is read as written, or not at all.
        stagedSaveIsAnsweredHeld();
    }

    @Test
    void aBatchThroughStagesOfAGitHubProjectTheStoreStopsPartWayIsAnsweredHeld() throws Exception {
        // Harm: a save stopped on the call through the outbox's runner is read as written.
        serveThroughOutbox();
        stagedSaveIsAnsweredHeld();
    }

    private void stagedSaveIsAnsweredHeld() throws Exception {
        failingSave = 2;
        final String answer =
                moveIssues(
                                "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                        + " \"through\": [\"Backlog\", \"Review\"]}]}")
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        final tools.jackson.databind.JsonNode ended = SaveEnds.endedOf(mvc, "alpha", answer);
        assertThat(ended.path("state").asString()).as("the stopped save").isEqualTo("HELD");
        assertThat(ended.path("revision").isMissingNode()).as("no revision when HELD").isTrue();
        assertThat(ended.path("reason").asString())
                .as("why the store stopped it, in the held saves' words")
                .isEqualTo("The answer for porelo-store could not be read.");
        assertThat(ended.path("items").toString())
                .as("the issue whose first stage stands")
                .isEqualTo("[\"AB5\"]");
        assertThat(savedStatesOf("AB5")).as("the first stage stands").containsExactly("Backlog");
    }

    @Test
    void aBatchThroughStagesThatWritesNothingNamesNoSave() throws Exception {
        // Harm: a save named for a batch that wrote nothing, which getSave then cannot find.
        moveIssues(
                        "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\","
                                + " \"through\": [\"Backlog\", \"Nowhere\"]}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(jsonPath("$.save").doesNotExist());
        assertThat(saveCalls).as("nothing written").isZero();
    }

    @Test
    void statesPassedThatAreNoListOfAtMostTwentyStateNamesAreRefusedBeforeAnySave()
            throws Exception {
        // Harm: a malformed list of stages read as a shorter one, or partly saved.
        final String head = "{\"moves\": [{\"issue\": \"AB5\", \"to\": \"Rejected\", ";
        for (final String through :
                List.of(
                        "\"through\": \"Backlog\"",
                        "\"through\": {\"0\": \"Backlog\"}",
                        "\"through\": [\"Backlog\", 1]",
                        "\"through\": [\"/home/x:pw\"]",
                        "\"through\": ["
                                + String.join(",", java.util.Collections.nCopies(21, "\"Backlog\""))
                                + "]")) {
            moveIssues(head + through + "}]}")
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.type").value("urn:porelo-planner:MoveNotAllowed"));
        }

        assertThat(saveCalls).as("the store is not asked").isZero();
    }

    @Test
    void aStoryIsMovedByTheStoryRulesBesideIssuesAndNeverSetFinished() throws Exception {
        // Harm: an agent cannot close a story, its id answering NoSuchIssue; or an agent finishes
        // a story only the person accepts.
        stories =
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "Done",
                                "Review",
                                "High",
                                null,
                                List.of("AB2", "AB3"),
                                "",
                                null),
                        new org.fuin.porelo.planner.store.Story(
                                "ST2", "Open", "Backlog", "High", null, List.of("AB1"), "", null));
        current = board("r1");

        moveIssues(
                        """
                        {"moves":[{"issue":"ST1","to":"Rejected"},
                                  {"issue":"ST2","to":"Finished"}]}
                        """)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("ST1"))
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andExpect(jsonPath("$.items[1].id").value("ST2"))
                .andExpect(jsonPath("$.items[1].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[1].refusal.type")
                                .value("urn:porelo-planner:MoveNotAllowed"));

        assertThat(saved).as("one save").hasSize(1);
        assertThat(saved.getFirst().stories())
                .as("the story's own write")
                .containsEntry("ST1", "Rejected");
        assertThat(saved.getFirst().issues())
                .as("its open issues rejected with it")
                .containsEntry("AB2", "Rejected")
                .containsEntry("AB3", "Rejected");
    }

    @Test
    void aStoryMovedToTheStateItStandsInAnswersUnchangedAndWritesNothing() throws Exception {
        // Harm: an agent that moves a story to the state it stands in is refused, from Review to
        // Review, where an issue in that case is unchanged.
        stories =
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "Done",
                                "Review",
                                "High",
                                null,
                                List.of("AB2", "AB3"),
                                "",
                                null));
        current = board("r1");

        moveIssues("{\"moves\":[{\"issue\":\"ST1\",\"to\":\"Review\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].id").value("ST1"))
                .andExpect(jsonPath("$.items[0].state").value("UNCHANGED"));

        assertThat(saved).as("nothing saved").isEmpty();
    }

    @Test
    void anAgentsCallNeverSetsAnIssueFinished() throws Exception {
        // Harm: an agent finishes an issue only the person accepts, after the live test.
        moveIssues("{\"moves\": [{\"issue\": \"AB2\", \"to\": \"Finished\"}]}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("REFUSED"))
                .andExpect(
                        jsonPath("$.items[0].refusal.type")
                                .value("urn:porelo-planner:MoveNotAllowed"))
                .andExpect(jsonPath("$.items[0].refusal.parameters.item").value("AB2"));

        assertThat(saveCalls).as("the store is not asked").isZero();
    }
}
