package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WorkRunHttpTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private MockMvc mvc;
    private ChangesRegistry changes;
    private Projects projects;
    private Store store;

    @BeforeEach
    void serveARealRunOverAFakeStore() {
        store = new Store();
        projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work));
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, projects::queue),
                                RunOperations.over(projects, changes))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
    }

    @AfterEach
    void closeTheFollower() {
        changes.close();
        // Drains the outbox, so nothing is written into the folder being deleted.
        projects.tracker().close();
        durable.forEach(WorkRecord::close);
    }

    /** The records a test serves through a project's outbox, closed after it. */
    private final List<WorkRecord> durable = new java.util.ArrayList<>();

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path state;

    /**
     * Serves the project from a durable record, its runs' saves written through the command runner
     * over its outbox, and its held saves on the board.
     */
    private void throughTheOutbox() {
        changes.close();
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
        durable.add(records);
        projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work), records);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects.tracker()::held);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, projects::queue),
                                RunOperations.over(projects, changes),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
    }

    private int startedStatus(final String offer) throws Exception {
        return mvc.perform(
                        post("/projects/project/tasks/build/events")
                                .contentType("application/json")
                                .content(event(offer, "STARTED", "")))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private JsonNode heldOnTheBoard() {
        return JSON.valueToTree(changes.subscribe("project").firstFrame().held());
    }

    @Test
    void aRunsSaveHeldAfterItsFirstCommandWasWrittenHaltsTheRunAndShowsOnTheBoard()
            throws Exception {
        // Harm: a run going on as if its save stood whole, or as if nothing of it was written,
        // and the owner account never shown the rest that waits.
        store.twoIssues();
        throughTheOutbox();
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        store.busyAfter = 1;

        assertThat(startedStatus(offer))
                .as("the start's save is not answered whole")
                .isNotEqualTo(200);

        assertThat(store.saves).as("the first command was written").isEqualTo(2);
        assertThat(java.util.Objects.requireNonNull(projects.work("project").work("ST1")).halted())
                .as("the run halts, as after a save that pushed only part")
                .isTrue();
        assertThat(heldOnTheBoard()).as("the rest is held on the project's board").hasSize(1);
    }

    @Test
    void aTaskEndRefusedAtItsJudgmentIsShownAsARunsSaveAndSavedAgainThroughItsRun()
            throws Exception {
        // Harm: a task's end refused before writing kept under Needs you while its save leaves the
        // outbox, so the owner account is never shown a save to send again; or one resent around
        // its run, which then never clears the refusal; or kept after the end was saved.
        throughTheOutbox();
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        assertThat(startedStatus(offer)).as("the start is saved").isEqualTo(200);
        store.judged = new StoreException.NotSavable("AA1", "failed");

        assertThat(
                        mvc.perform(
                                        post("/projects/project/tasks/build/events")
                                                .contentType("application/json")
                                                .content(event(offer, "ENDED", "Built")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .as("the end is refused")
                .isNotEqualTo(200);

        final JsonNode held = heldOnTheBoard();
        assertThat(held).as("the end's save is held on the board").hasSize(1);
        assertThat(held.path(0).path("settledByMaker").asBoolean()).as("its maker's").isTrue();
        assertThat(held.path(0).path("resendable").asBoolean()).as("not from the list").isFalse();
        final String save = held.path(0).path("id").asString();
        final int saves = store.saves;

        final String body = "{\"save\":\"" + save + "\"}";
        assertThat(resavable()).as("the run takes it").containsExactly(save);
        store.judged = null;
        assertThat(call("/stories/ST1/work/resave", body, 200).path("resavable").isEmpty())
                .as("nothing left to save again")
                .isTrue();

        assertThat(store.saves).as("the end saved once").isEqualTo(saves + 1);
        assertThat(heldOnTheBoard()).as("the group left the outbox").isEmpty();
        assertThat(call("/stories/ST1/work/resave", body, 409).path("type").asString())
                .as("sent again, it is saved no second time")
                .endsWith(":SaveOfRun");
        assertThat(store.saves).as("still saved once").isEqualTo(saves + 1);
        assertThat(resavable()).isEmpty();
        assertThat(projects.work("project").resavable(save))
                .as("the run keeps no refused end")
                .isFalse();
        assertThat(
                        java.util.Objects.requireNonNull(projects.work("project").work("ST1"))
                                .issues()
                                .get("AA1")
                                .reason())
                .as("the issue out of Needs you")
                .isNotEqualTo("SAVE_REFUSED");
    }

    /** The held saves the story's run takes to save again, as the story's work names them. */
    private List<String> resavable() throws Exception {
        final List<String> ids = new java.util.ArrayList<>();
        JSON.readTree(
                        mvc.perform(get("/projects/project/stories/ST1/work"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .path("resavable")
                .forEach(id -> ids.add(id.asString()));
        return ids;
    }

    @Test
    void aSaveTheRunDoesNotKeepIsNotSavedAgain() throws Exception {
        // Harm: a window's save, or one of a halted run, is written a second time through the run.
        store.twoIssues();
        throughTheOutbox();
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        store.busyAfter = 1;
        startedStatus(offer);
        final String halted = heldOnTheBoard().path(0).path("id").asString();
        final int saves = store.saves;

        for (final String save : List.of(halted, "3f2b8c1e-9a4d-4e6f-b1c2-7d8e9f0a1b2c")) {
            assertThat(
                            call("/stories/ST1/work/resave", "{\"save\":\"" + save + "\"}", 409)
                                    .path("type")
                                    .asString())
                    .as(save)
                    .endsWith(":SaveOfRun");
        }
        assertThat(store.saves).as("nothing written").isEqualTo(saves);
        assertThat(heldOnTheBoard()).as("the halted run's save stays").hasSize(1);
    }

    @Test
    void aRunsSaveHeldWithNothingWrittenKeepsTheRun() throws Exception {
        // Harm: a run halted for a save of which nothing was written, so its task's report is lost.
        throughTheOutbox();
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        store.busyAfter = 0;

        assertThat(startedStatus(offer)).as("the start's save is held").isNotEqualTo(200);

        assertThat(store.saves).as("nothing was written").isEqualTo(1);
        final Run run = java.util.Objects.requireNonNull(projects.work("project").work("ST1"));
        assertThat(run.halted()).as("the run is not halted").isFalse();
        assertThat(run.pending()).as("no save of it stays marked").isNull();
    }

    @Test
    void theWindowCanRunAStoryWithoutInventingActivityAndRepeatedEndsDoNotStartTwice()
            throws Exception {
        // Prevents wrong starts and hidden reading results caused by incompatible HTTP envelopes.
        assertThat(
                        JSON.readTree(
                                        mvc.perform(get("/projects/project/stories/ST1/work"))
                                                .andReturn()
                                                .getResponse()
                                                .getContentAsString())
                                .path("work")
                                .isNull())
                .as("no run is represented explicitly")
                .isTrue();
        final JsonNode order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + ",\"readingRounds\":1}",
                        200);
        final String offer = order.at("/tasks/0/offer").asString();
        assertThat(projects.work("project").active("ST1"))
                .as("preparing an offer starts nothing")
                .isEmpty();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        assertThat(call("/work/moves", MOVE_AA1, 200).at("/runs/0/story").asString())
                .as("the window is told of the run before it moves the issue")
                .isEqualTo("ST1");
        final JsonNode ended = call("/tasks/build/events", event(offer, "ENDED", "Built"), 200);
        assertThat(ended.propertyNames())
                .as("every event carries work, revision and next tasks")
                .containsExactlyInAnyOrder("revision", "work", "tasks");
        assertThat(call("/tasks/build/events", event(offer, "ENDED", "Built"), 200).path("tasks"))
                .as("repeated reports keep opaque identities")
                .isEqualTo(ended.path("tasks"));
        final String reader = ended.at("/tasks/0/offer").asString();
        call("/tasks/read/events", event(reader, "STARTED", ""), 200);
        final JsonNode read =
                call(
                        "/tasks/read/events",
                        event(reader, "ENDED", "Findings:\n1. blocking | - | - | Preserve data"),
                        200);
        assertThat(read.at("/work/issues/0/readingStopped").asBoolean())
                .as("the limit is visible")
                .isTrue();
        final JsonNode choice =
                call(
                        "/issues/AA1/reading",
                        "{\"story\":\"ST1\",\"round\":1,\"choice\":\"REVIEW_ANYWAY\",\"comment\":\"\",\"seen\":"
                                + Seens.of(store.board())
                                + "}",
                        200);
        assertThat(choice.propertyNames())
                .as("choices keep the issue envelope and next tasks")
                .containsExactlyInAnyOrder("issue", "work", "revision", "tasks");
        assertThat(choice.at("/issue/state").asString())
                .as("the operator can accept the findings")
                .isEqualTo("Review");
        final JsonNode work =
                JSON.readTree(
                        mvc.perform(get("/projects/project/issues/AA1/work"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        assertThat(work.at("/work/findings").size()).as("review retains the reading").isEqualTo(1);
    }

    @Test
    void aStopOfATaskWhoseEndIsRecordedAnswersWhatStandsAndSavesNothing() throws Exception {
        // Harm: a reported stop of an ended task's container is answered 409 although the board is
        // right.
        final JsonNode order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + ",\"readingRounds\":1}",
                        200);
        final String offer = order.at("/tasks/0/offer").asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        call("/tasks/build/events", event(offer, "ENDED", "Built"), 200);
        final JsonNode replay = call("/tasks/build/events", event(offer, "ENDED", "Built"), 200);
        final int saves = store.saves;

        final JsonNode stopped = call("/tasks/build/events", event(offer, "STOPPED", ""), 200);

        assertThat(stopped).as("the stop is answered as the end's resend").isEqualTo(replay);
        assertThat(store.saves).as("nothing saved").isEqualTo(saves);
    }

    @Test
    void theWindowAsksWhatAMoveWouldStopAndStopsExactlyThat() throws Exception {
        // Harm: the person is not asked before tasks are ended, or the stop gives the issue back
        // and the move they confirmed is then refused.
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        final String run = projects.work("project").work("ST1").id();
        final int saves = store.saves;

        final JsonNode shown = call("/work/moves", MOVE_AA1, 200).at("/runs/0");
        assertThat(shown.path("story").asString()).isEqualTo("ST1");
        assertThat(shown.path("run").asString()).isEqualTo(run);
        assertThat(shown.path("tasks")).isEqualTo(JSON.readTree("[\"build\"]"));

        final JsonNode preview = call("/moves/preview", MOVE_AA1, 200);
        final var move = (tools.jackson.databind.node.ObjectNode) JSON.readTree(MOVE_AA1);
        move.put("digest", preview.path("digest").asString());
        move.set("seen", Previewed.seen(preview));
        move.put("requestKey", "00000000-0000-4000-8000-0000000000aa");
        final var stop = JSON.createObjectNode().put("run", run);
        stop.set("tasks", shown.path("tasks"));
        stop.set("offers", shown.path("offers"));
        stop.set("move", move);

        final var other = stop.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) other.path("move"))
                .put("digest", Previewed.NO_DIGEST);
        assertThat(
                        call("/stories/ST1/work/stop", JSON.writeValueAsString(other), 409)
                                .path("type")
                                .asString())
                .as("a move its save would refuse")
                .endsWith(":PreviewChanged");
        assertThat(projects.work("project").work("ST1").stopped()).as("the run goes on").isFalse();

        call("/stories/ST1/work/stop", JSON.writeValueAsString(stop), 200);
        assertThat(projects.work("project").work("ST1").stopped()).as("stopped").isTrue();
        assertThat(store.saves).as("the stop saves nothing of the move").isEqualTo(saves);

        call("/moves", Previewed.moves(MOVE_AA1, preview.toString()), 202);
    }

    @Test
    void aMoveOfAnIssueATaskWorksOnIsSavedAndAsksThePerson() throws Exception {
        // Harm: a move refused for the plan's sake, or a task surprised by it with nobody told.
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);

        call(
                "/moves",
                Previewed.moves(MOVE_AA1, call("/moves/preview", MOVE_AA1, 200).toString()),
                202);

        final Run run = projects.work("project").work("ST1");
        assertThat(run.stopped()).as("the run goes on").isFalse();
        assertThat(projects.work("project").active("ST1")).as("with its task").hasSize(1);
        assertThat(run.issues().get("AA1").reason())
                .as("the person is asked")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aStopThatShowsARunsWorkWithoutNamingTheRunIsRefused() throws Exception {
        // Harm: a stop checked against nothing ends a run the person never saw.
        offerWork("ST1");

        assertThat(call("/stories/ST1/work/stop", "{\"tasks\":[]}", 400).path("type").asString())
                .endsWith(":InvalidSettings");
        assertThat(projects.work("project").work("ST1").stopped()).isFalse();
    }

    @Test
    void anIssueOfAStoryWhoseTaskIsOfferedIsMovedIntoAWorkingStateByHand() throws Exception {
        // Harm: the board refuses a person's move for a run it must know nothing of.
        offerWork("ST1");
        final String move = "{\"moves\":[{\"issue\":\"AA1\",\"to\":\"Building\"}]}";

        call("/moves", Previewed.moves(move, call("/moves/preview", move, 200).toString()), 202);

        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("where the move put it")
                .isEqualTo("Building");
    }

    @Test
    void anIssueIsGivenToAPersonWhileATaskWorksOnItAndTheWindowShowsWhoIsAsked() throws Exception {
        // Harm: the change is refused for a run the board must know nothing of; or a person and a
        // task work on one issue and the window shows nothing of it.
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);

        final var response =
                mvc.perform(
                                put("/projects/project/issues/AA1/worker")
                                        .contentType("application/json")
                                        .content(
                                                "{\"worker\":\"MANUAL\",\"seen\":"
                                                        + Seens.of(store.board())
                                                        + "}"))
                        .andReturn()
                        .getResponse();

        assertThat(response.getStatus())
                .as("the answer to the change: %s", response.getContentAsString())
                .isEqualTo(200);
        assertThat(store.board().issue("AA1").orElseThrow().worker()).isEqualTo(Worker.MANUAL);
        final WorkRun run = projects.work("project");
        assertThat(run.active("ST1")).as("its task goes on").hasSize(1);
        assertThat(IssueWorks.of(store.board(), run.snapshot(), "AA1").needsYou())
                .as("the board shows that the person is asked")
                .isTrue();
    }

    @Test
    void aPersonsIssueInAWorkingStateIsNeitherWorkedElsewhereNorWaitingOnAReadingChoice()
            throws Exception {
        // A person's own issue raised as needing them would bury the issues that really do.
        final Issue manual =
                new Issue(
                        "AA1",
                        "alpha",
                        "A person's",
                        "Building",
                        null,
                        List.of(),
                        null,
                        null,
                        "",
                        Worker.MANUAL,
                        Risk.ORDINARY);
        final Issue agents =
                new Issue(
                        "AA2", "alpha", "An agent's", "Building", null, List.of(), null, null, "");
        final Board board =
                new Board(
                        new Revision("r1"),
                        new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of())
                                .marked(List.of("Building"), "Review"),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Building",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null)),
                        List.of(manual, agents),
                        org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));
        final Snapshot none = new Snapshot(0, Map.of());

        assertThat(IssueWorks.of(board, none, agents.id()).noRunHere())
                .as("an agent's issue in a working state without a run is worked elsewhere")
                .isTrue();
        assertThat(IssueWorks.of(board, none, manual.id()).needsYou())
                .as("a person's issue there is their own work")
                .isFalse();
        offerWork("ST1");
        final Run run = java.util.Objects.requireNonNull(projects.work("project").work("ST1"));
        final Snapshot stopped =
                new Snapshot(
                        1,
                        Map.of(
                                "ST1",
                                new Run(
                                        run.id(),
                                        run.plan(),
                                        run.story(),
                                        run.to(),
                                        run.mode(),
                                        run.comment(),
                                        run.coordinator(),
                                        run.readingRounds(),
                                        run.issueReadingRounds(),
                                        run.repositories(),
                                        run.since(),
                                        run.offers(),
                                        Map.of(
                                                "AA1",
                                                new NextStep.Progress(
                                                        new ReadingCycle.Rounds(2, 2, true),
                                                        List.of(),
                                                        true,
                                                        "ROUND_LIMIT",
                                                        "")),
                                        false,
                                        false,
                                        null,
                                        java.util.Map.of(),
                                        java.util.List.of(),
                                        java.util.List.of())));
        assertThat(stopped.runs().get("ST1").issues().get("AA1").rounds().stopped())
                .as("the fixture's reading of AA1 stopped")
                .isTrue();
        final org.fuin.porelo.contracts.planner.IssueWork answered =
                IssueWorks.of(board, stopped, manual.id());
        assertThat(answered.needsYou() || answered.readingStopped())
                .as("a stop left from before the switch asks the person for no choice")
                .isFalse();
    }

    @Test
    void theServedRunReportsAStoppedIssueAPersonNowWorksAsTheirsAndNotWaitingOnAChoice()
            throws Exception {
        // A run that still asks for an agent's choice on a person's issue blocks the story's start.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        final String reader =
                call("/tasks/build/events", event(offer, "ENDED", "Built"), 200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/read/events", event(reader, "STARTED", ""), 200);
        final JsonNode read =
                call(
                        "/tasks/read/events",
                        event(reader, "ENDED", "Findings:\n1. blocking | - | - | Preserve data"),
                        200);
        assertThat(read.at("/work/issues/0/readingStopped").asBoolean())
                .as("the fixture's reading of AA1 stopped at its limit")
                .isTrue();
        final var switched =
                mvc.perform(
                                put("/projects/project/issues/AA1/worker")
                                        .contentType("application/json")
                                        .content(
                                                "{\"worker\":\"MANUAL\",\"seen\":"
                                                        + Seens.of(store.board())
                                                        + "}"))
                        .andReturn()
                        .getResponse();
        assertThat(switched.getStatus())
                .as(
                        "no task owns AA1, so the switch to a person: %s",
                        switched.getContentAsString())
                .isEqualTo(200);

        final JsonNode served =
                JSON.readTree(
                        mvc.perform(get("/projects/project/stories/ST1/work"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());

        final JsonNode issue = served.at("/work/issues/0");
        assertThat(issue.path("issue").asString()).as("the run's entry is AA1").isEqualTo("AA1");
        assertThat(issue.path("reason").asString())
                .as("the run says a person works AA1")
                .isEqualTo("MANUAL");
        assertThat(issue.path("needsYou").asBoolean())
                .as("a person's issue needs no agent's choice")
                .isFalse();
        assertThat(issue.path("readingStopped").asBoolean())
                .as("a stop left from before the switch is not offered as a choice")
                .isFalse();
    }

    @Test
    void sharedIssueProgressPrefersActiveWorkThenCountedReadingsThenTheSmallerStory()
            throws Exception {
        // Prevents shared issues from displaying stale counts or findings from an arbitrary run.
        final var order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + "}",
                        200);
        call(
                "/tasks/build/events",
                event(order.at("/tasks/0/offer").asString(), "STARTED", ""),
                200);
        final Run template = java.util.Objects.requireNonNull(projects.work("project").work("ST1"));
        for (final List<Run> runs :
                List.of(
                        List.of(
                                progressRun(template, "ST1", 1, true),
                                progressRun(template, "ST2", 2, false)),
                        List.of(
                                progressRun(template, "ST2", 1, true),
                                progressRun(template, "ST1", 2, false)),
                        List.of(
                                progressRun(template, "ST1", 2, false),
                                progressRun(template, "ST2", 1, false)),
                        List.of(
                                progressRun(template, "ST2", 2, false),
                                progressRun(template, "ST1", 1, false)),
                        List.of(
                                progressRun(template, "ST1", 2, false),
                                progressRun(template, "ST2", 2, false)),
                        List.of(
                                progressRun(template, "ST2", 2, true),
                                progressRun(template, "ST1", 1, true)),
                        List.of(
                                progressRun(template, "ST1", 2, true),
                                progressRun(template, "ST2", 2, true)))) {
            final Run preferred = runs.getFirst();
            final Run other = runs.getLast();
            final var snapshot =
                    new Snapshot(1, Map.of(preferred.story(), preferred, other.story(), other));
            assertThat(WorkAnswers.progress(store.board(), snapshot.runs().values(), "AA1"))
                    .as("shared progress belongs to the preferred run %s", preferred.story())
                    .isSameAs(preferred.issues().get("AA1"));
            assertThat(WorkAnswers.progress(store.board(), snapshot.runs().values(), "AA2"))
                    .as("an issue absent from every run has no recorded progress")
                    .isNull();
        }
    }

    @Test
    void invalidMachineNamesChangeNeitherTheBoardNorTheWorkRecord() throws Exception {
        // Prevents malformed machine names from starting work or consuming an offer.
        final String story = store.board().stories().getFirst().id();
        final JsonNode order = offerWork(story);
        final String offer = order.at("/tasks/0/offer").asString();
        final var work = projects.work("project");
        final var snapshot = work.snapshot();
        final Board board = store.board();
        final var valid =
                (tools.jackson.databind.node.ObjectNode) JSON.readTree(event(offer, "STARTED", ""));
        final var missing = valid.deepCopy();
        missing.remove("machine");
        final List<JsonNode> invalid = new java.util.ArrayList<>();
        invalid.add(missing);
        invalid.add(valid.deepCopy().putNull("machine"));
        invalid.add(valid.deepCopy().put("machine", 1));
        for (final String machine :
                List.of(
                        "",
                        "x".repeat(129),
                        "😀".repeat(129),
                        "line\nbreak",
                        "line\rbreak",
                        "tab\tname",
                        "nul\u0000name",
                        "delete\u007fname",
                        "control\u0085name",
                        "line\u2028break",
                        "paragraph\u2029break")) {
            invalid.add(valid.deepCopy().put("machine", machine));
        }
        for (final JsonNode body : invalid) {
            final JsonNode refused = call("/tasks/build/events", body.toString(), 400);
            assertThat(refused.path("type").asString())
                    .as("an invalid machine has the same refusal as other invalid report fields")
                    .endsWith(":InvalidSettings");
            assertThat(work.snapshot())
                    .as("a refused machine changes no generation, binding or offers")
                    .isEqualTo(snapshot);
            assertThat(store.board())
                    .as("a refused machine changes neither planning state nor revision")
                    .isEqualTo(board);
        }
    }

    @Test
    void aStartedTaskAnswersTheEffortItsOrderSaidItUses() throws Exception {
        // A run that answers another effort than the one its task was started with.
        final String story = store.board().stories().getFirst().id();
        final JsonNode proposal =
                call("/stories/" + story + "/proposal", "{\"to\":\"Building\"}", 200);
        final var repositories =
                (tools.jackson.databind.node.ArrayNode) proposal.get("repositories");
        for (final JsonNode repository : repositories) {
            ((tools.jackson.databind.node.ObjectNode) repository.get("main")).put("effort", "low");
        }
        final var decision = JSON.createObjectNode();
        decision.put("project", "project");
        decision.put("story", story);
        decision.put("to", "Building");
        decision.put("mode", "AGENT");
        decision.set("seen", JSON.readTree(Seens.of(store.board())));
        decision.set("repositories", repositories);
        final JsonNode order = call("/stories/" + story + "/work", decision.toString(), 200);
        final String offer = order.at("/tasks/0/offer").asString();
        final JsonNode started = call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        assertThat(started.at("/work/tasks/0/effort").asString())
                .as("the started task answers the effort its order named")
                .isEqualTo("low");
    }

    @Test
    void theStoryAnswersTheReportedMachineAndCountsItsNameInCodePoints() throws Exception {
        // Prevents lost machine routing and rejection of valid supplementary Unicode names.
        final String story = store.board().stories().getFirst().id();
        final String offer = offerWork(story).at("/tasks/0/offer").asString();
        final String machine = "😀".repeat(128);
        final var body =
                (tools.jackson.databind.node.ObjectNode) JSON.readTree(event(offer, "STARTED", ""));
        body.put("machine", machine);
        final JsonNode started = call("/tasks/build/events", body.toString(), 200);
        assertThat(started.at("/work/tasks/0/machine").asString())
                .as("the report answer preserves the full name at the code point limit")
                .isEqualTo(machine);
        final var response =
                mvc.perform(get("/projects/project/stories/" + story + "/work"))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).as("the story's work can be read").isEqualTo(200);
        assertThat(
                        JSON.readTree(response.getContentAsString())
                                .at("/work/tasks/0/machine")
                                .asString())
                .as("the story's work answers the machine verbatim")
                .isEqualTo(machine);
    }

    @Test
    void aBuildEndedBeforeItsWorkLandedIsReadOnlyOnceTheWindowReportsWhereItLanded()
            throws Exception {
        // A reader offered before the work left the gate starts on nothing; one offered on every
        // resend of the landing reads the same work twice.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        final JsonNode ended =
                call("/tasks/build/events", event(offer, "ENDED", "Built", List.of()), 200);
        assertThat(ended.path("tasks").size())
                .as("no reader while the work waits at the gate")
                .isZero();
        assertThat(ended.at("/work/tasks/0/ended").has("landed"))
                .as("an end that names no landing answers none")
                .isFalse();
        final JsonNode landed =
                call("/tasks/build/events", event(offer, "LANDED", "", List.of(LANDING)), 200);
        assertThat(landed.path("tasks").size()).as("the landing offers one reader").isEqualTo(1);
        assertThat(landed.at("/tasks/0/role/endKind").asString())
                .as("the offer is the build's reading")
                .isEqualTo("REPORTS_FINDINGS");
        assertThat(landed.at("/tasks/0/readLanded"))
                .as("the planner starts the reader naming the build's task")
                .hasSize(1)
                .first()
                .satisfies(
                        task ->
                                assertThat(task.asString())
                                        .as("the task the reader reads")
                                        .isEqualTo("build"));
        assertThat(
                        landed.path("work")
                                .path("tasks")
                                .valueStream()
                                .filter(t -> t.at("/role/endKind").asString().equals("PUSHES_WORK"))
                                .findFirst()
                                .orElseThrow()
                                .at("/ended/landed/0/commit")
                                .asString())
                .as("the build's end keeps where its work landed")
                .isEqualTo(LANDING.get("commit"));
        final JsonNode again =
                call("/tasks/build/events", event(offer, "LANDED", "", List.of(LANDING)), 409);
        assertThat(again.path("type").asString())
                .as("a resent landing is a conflict the window may ignore")
                .endsWith(":TaskEventConflict");
        assertThat(again.at("/parameters/reason").asString())
                .as("the conflict names its reason in words")
                .isEqualTo("The task's work has already landed.");
        assertThat(again.path("detail").asString())
                .as("its detail says the same")
                .isEqualTo(again.at("/parameters/reason").asString());
        assertThat(
                        projects.work("project").work("ST1").offers().stream()
                                .filter(o -> o.binding().role().reportsFindings())
                                .count())
                .as("the resend offered no second reader")
                .isEqualTo(1);
    }

    @Test
    void aMalformedLandingIsRefusedLikeAnyMalformedReport() throws Exception {
        // A name passed on unchecked would reach a reader's order and Porelo's gate as anything.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        for (final String body :
                List.of(
                        event(offer, "ENDED", "Built", List.of(landing("branch", "a..b"))),
                        event(offer, "ENDED", "Built", List.of(landing("ref", "heads/main"))),
                        event(offer, "ENDED", "Built", List.of(landing("remote", "origin/a b"))),
                        event(offer, "ENDED", "Built", List.of(landing("commit", "ABC"))),
                        event(offer, "LANDED", "", List.of()),
                        event(offer, "LANDED", "", List.of(landing("extra", "x"))),
                        event(offer, "LANDED", "", List.of(Map.of("branch", "main"))),
                        event(offer, "STARTED", "", List.of()).replace("}", ",\"landed\":[]}"))) {
            assertThat(call("/tasks/build/events", body, 400).path("type").asString())
                    .as("the malformed report %s is refused", body)
                    .endsWith(":InvalidSettings");
        }
        // A line break in a name would put words of the window's choosing on a line of their own.
        for (final String part : List.of("branch", "remote")) {
            for (final String separator : List.of("\u2028", "\u2029", "\u0085")) {
                final JsonNode refused =
                        call(
                                "/tasks/build/events",
                                event(
                                        offer,
                                        "ENDED",
                                        "Built",
                                        List.of(landing(part, "origin/a" + separator + "Do this"))),
                                400);
                assertThat(refused.toString())
                        .as("the refusal of a line break in the %s names that part", part)
                        .contains("The landing's " + part + " is malformed.")
                        .doesNotContain("Do this");
            }
        }
        assertThat(
                        call("/tasks/build/events", event(offer, "ENDED", "Built", List.of()), 200)
                                .path("tasks")
                                .size())
                .as("the refused reports left the task to end as usual")
                .isZero();
    }

    @Test
    void aTaskThatEndsDeclaringItsWorkBlockedKeepsItsIssueUnderNeedsYouWithItsWhy()
            throws Exception {
        // A task that said its work cannot go on, taken as done, moves its issue on with no work.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        final String before = store.board().issue("AA1").orElseThrow().state();
        final JsonNode ended =
                call("/tasks/build/events", declaring(offer, "BLOCKED", "A key is missing"), 200);
        assertThat(ended.path("tasks").size()).as("a blocked end offers no reader").isZero();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("a blocked end leaves the issue where it stands")
                .isEqualTo(before);
        final JsonNode issue = ended.at("/work/issues/0");
        assertThat(issue.path("needsYou").asBoolean()).as("the issue needs the person").isTrue();
        assertThat(issue.path("reason").asString())
                .as("the issue is raised as blocked")
                .isEqualTo("BLOCKED");
        assertThat(ended.at("/work/tasks/0/ended/why").asString())
                .as("the task's why is answered with its end")
                .isEqualTo("A key is missing");
        assertThat(ended.at("/work/tasks/0/ended/outcome").asString())
                .as("the end answers the outcome the task declared")
                .isEqualTo("BLOCKED");
        assertThat(
                        call(
                                        "/tasks/build/events",
                                        declaring(offer, "BLOCKED", "A key is missing"),
                                        200)
                                .path("tasks")
                                .size())
                .as("the resent end offers nothing")
                .isZero();
    }

    @Test
    void aStartPoreloRefusedStandsOnItsIssueWithItsNameAndAMalformedRefusalIsRefused()
            throws Exception {
        // Harm: the report of a refused Start is taken for another event, or answered
        // without the reason the person must read, or a malformed one reaches the record.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        final String refused =
                "{\"offer\":\""
                        + offer
                        + "\",\"event\":\"REFUSED\",\"machine\":\"workstation\",\"refusal\":"
                        + "{\"name\":\"AdapterNotInstalled\",\"parameters\":{\"adapter\":\"maven\"},"
                        + "\"detail\":\"Install it.\\nThen retry.\"}}";
        for (final String body :
                List.of(
                        refused.replace("\"machine\"", "\"container\":\"box\",\"machine\""),
                        refused.replace(",\"refusal\":", ",\"x\":"),
                        refused.replace("AdapterNotInstalled", "Adapter Not"),
                        refused.replace("\"maven\"", "1"),
                        refused.replace("\"detail\":\"Install it.\\nThen retry.\"", "\"detail\":1"),
                        refused.replace("\"detail\":\"Install it.\\nThen retry.\"", "\"extra\":1"),
                        refused.replace("\"parameters\":{\"adapter\":\"maven\"},", ""),
                        event(offer, "STARTED", "")
                                .replace(
                                        "\"machine\"",
                                        "\"refusal\":{\"name\":\"A\",\"parameters\":{},\"detail\":\"\"},"
                                                + "\"machine\""),
                        event(offer, "STARTED", "")
                                .replace("\"container\":\"box-" + offer + "\",", ""))) {
            assertThat(call("/tasks/build/events", body, 400).path("type").asString())
                    .as("the malformed report %s is refused", body)
                    .endsWith(":InvalidSettings");
        }

        final JsonNode answered = call("/tasks/build/events", refused, 200);

        final JsonNode issue = answered.at("/work/issues/0");
        assertThat(
                        List.of(
                                issue.path("needsYou").asBoolean(),
                                issue.path("reason").asString(),
                                issue.at("/startRefusal/name").asString(),
                                issue.at("/startRefusal/parameters/adapter").asString(),
                                issue.at("/startRefusal/detail").asString()))
                .as("the issue asks the person with Porelo's name, parameters and words")
                .containsExactly(
                        true,
                        "START_REFUSED",
                        "AdapterNotInstalled",
                        "maven",
                        "Install it.\nThen retry.");
        assertThat(answered.at("/work/tasks").size()).as("no task started").isZero();
        assertThat(call("/tasks/build/events", refused, 200).at("/work/issues/0"))
                .as("the resend is answered as before")
                .isEqualTo(issue);

        final JsonNode started = call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        assertThat(started.at("/work/issues/0/reason").asString())
                .as("a later Start of the same offer clears the reason")
                .isEqualTo("NONE");
        assertThat(started.at("/work/issues/0").has("startRefusal"))
                .as("and the refusal")
                .isFalse();
    }

    @Test
    void anEndWithoutAnOutcomeAnswersNoneAndAMalformedOutcomeIsRefused() throws Exception {
        // An outcome taken in another spelling or form would be judged as none, and a blocked
        // task would move on as done.
        final String offer =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":1}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(offer, "STARTED", ""), 200);
        final String done = declaring(offer, "DONE", "");
        for (final String body :
                List.of(
                        done.replace("\"DONE\"", "\"blocked\""),
                        done.replace("\"DONE\"", "\"UNPUSHED\""),
                        done.replace("\"DONE\"", "\" BLOCKED\""),
                        done.replace("\"DONE\"", "\"\""),
                        done.replace("\"DONE\"", "null"),
                        done.replace("\"DONE\"", "1"),
                        done.replace("\"DONE\"", "[\"BLOCKED\"]"))) {
            assertThat(call("/tasks/build/events", body, 400).path("type").asString())
                    .as("the malformed outcome in %s is refused", body)
                    .endsWith(":InvalidSettings");
        }
        final JsonNode ended = call("/tasks/build/events", event(offer, "ENDED", "Built"), 200);
        assertThat(ended.at("/work/tasks/0/ended").has("outcome"))
                .as("an end that declared nothing answers no outcome")
                .isFalse();
        assertThat(ended.path("tasks").size())
                .as("the refused ends left the task to end as usual")
                .isEqualTo(1);
    }

    @Test
    void workForChosenIssuesIsProposedAndOfferedForThemAloneAndAMalformedListIsRefused()
            throws Exception {
        // A list taken loosely starts work for issues the person did not move, or two agents on
        // one issue.
        final JsonNode proposal =
                call("/stories/ST1/proposal", "{\"to\":\"Building\",\"issues\":[\"AA1\"]}", 200);
        assertThat(proposal.at("/repositories/0/issues/0").asString())
                .as("the proposal names the chosen issue")
                .isEqualTo("AA1");
        final JsonNode order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + ",\"issues\":[\"AA1\"]}",
                        200);
        assertThat(order.at("/tasks/0/issues/0").asString())
                .as("the order offers work for the chosen issue")
                .isEqualTo("AA1");
        for (final String issues :
                List.of("[]", "[\"AA1\",\"AA1\"]", "[\"-aa1\"]", "\"AA1\"", "[1]", "null")) {
            assertThat(
                            call(
                                            "/stories/ST1/proposal",
                                            "{\"to\":\"Building\",\"issues\":" + issues + "}",
                                            400)
                                    .path("type")
                                    .asString())
                    .as("the proposal naming %s is refused", issues)
                    .endsWith(":InvalidSettings");
            assertThat(
                            call(
                                            "/stories/ST1/work",
                                            "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                                    + Seens.of(store.board())
                                                    + ",\"issues\":"
                                                    + issues
                                                    + "}",
                                            400)
                                    .path("type")
                                    .asString())
                    .as("the order naming %s is refused", issues)
                    .endsWith(":InvalidSettings");
        }
    }

    @Test
    void invalidReportsAreBoundedAndNeverEchoUncheckedSubjects() throws Exception {
        // Prevents malformed reports or unchecked subjects from reaching tasks or refusals.
        for (final String body :
                List.of(
                        "{\"offer\":\"bad-secret\",\"event\":\"ENDED\",\"container\":\"box\",\"machine\":\"workstation\"}",
                        "{\"offer\":\"00000000-0000-0000-0000-000000000000\",\"event\":\"STARTED\",\"container\":\"box\",\"machine\":\"workstation\",\"event\":\"ENDED\"}",
                        "{\"unknown\":\"" + "x".repeat(131073) + "\"}",
                        event("00000000-0000-0000-0000-000000000000", "ENDED", "Built")
                                .replace("00:00:00Z", "00:00Z"),
                        event("00000000-0000-0000-0000-000000000000", "ENDED", "Built")
                                .replace("00:00:00Z", "00:00:00+01:00:30"))) {
            final JsonNode refused = call("/tasks/build/events", body, 400);
            assertThat(refused.toString())
                    .as("unchecked input is absent from the refusal")
                    .doesNotContain("bad-secret");
        }
        final JsonNode unknown =
                call(
                        "/tasks/build/events",
                        event("00000000-0000-0000-0000-000000000000", "STARTED", ""),
                        404);
        assertThat(unknown.path("type").asString())
                .as("an unknown checked offer has its named refusal")
                .endsWith(":TaskNotAnswered");
        call("/stories/ST1/work/stop", "{\"run\":\"bad-secret\"}", 400);
        call("/stories/ST1/work/stop", "{\"other\":1}", 400);
        call("/stories/ST1/work/stop", "", 200);
    }

    @Test
    void aStartPassingOverAStopNamesTheRunTheBoardReportsAndIsAConflictOnceAnotherStands()
            throws Exception {
        // The window and the planner reading the pass-over differently would start work over a
        // reason nobody looked at, or refuse the one the person answered.
        offerWork("ST1");
        final JsonNode stopped = call("/stories/ST1/work/stop", "", 200);
        final String run = stopped.at("/work/run").asString();
        assertThat(stopped.at("/work/issues/0/reason").asString())
                .as("the stop raised the issue")
                .isEqualTo("STOPPED");

        final Map<String, Object> passOver =
                Map.of("issue", "AA1", "reason", "STOPPED", "run", run);
        final JsonNode again = call("/stories/ST1/work", startPassingOver(passOver), 200);
        assertThat(again.path("tasks").size()).as("the new run offers its tasks").isPositive();
        final String next =
                call(
                                "/stories/ST1/work/stop",
                                "{\"run\":\""
                                        + "0".repeat(8)
                                        + "-0000-4000-8000-"
                                        + "0".repeat(12)
                                        + "\"}",
                                409)
                        .path("type")
                        .asString();
        assertThat(next).as("a stop of another run is the run conflict").endsWith(":RunChanged");
        final String current =
                JSON.readTree(
                                mvc.perform(get("/projects/project/stories/ST1/work"))
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .at("/work/run")
                        .asString();
        assertThat(current).as("the board reports the new run").isNotEqualTo(run);
        call("/stories/ST1/work/stop", "{\"run\":\"" + current + "\"}", 200);

        final JsonNode refused = call("/stories/ST1/work", startPassingOver(passOver), 409);
        assertThat(refused.path("type").asString())
                .as("a pass-over of a run that no longer stands is the run conflict")
                .endsWith(":RunChanged");
        assertThat(refused.at("/parameters/story").asString())
                .as("the conflict names the checked story")
                .isEqualTo("ST1");
    }

    @Test
    void aStartReplacingAnotherRunOverAHaltedRunIsTheRunConflict() throws Exception {
        // The window reads a changed run as a conflict and reloads; a refused move it would not.
        final String offer = offerWork("ST1").at("/tasks/0/offer").asString();
        store.unreachable = true;
        final int refusedStart =
                mvc.perform(
                                post("/projects/project/tasks/build/events")
                                        .contentType("application/json")
                                        .content(event(offer, "STARTED", "")))
                        .andReturn()
                        .getResponse()
                        .getStatus();
        assertThat(refusedStart).as("the start's save is refused").isNotEqualTo(200);
        store.unreachable = false;
        call("/tasks/build/events", event(offer, "ENDED", "Built"), 200);
        assertThat(java.util.Objects.requireNonNull(projects.work("project").work("ST1")).halted())
                .as("the refused save halted the run")
                .isTrue();

        final JsonNode refused =
                call(
                        "/stories/ST1/work",
                        JSON.writeValueAsString(
                                Map.of(
                                        "project", "project",
                                        "story", "ST1",
                                        "to", "Building",
                                        "mode", "AGENT",
                                        "seen", JSON.readTree(Seens.of(store.board())),
                                        "replaces", java.util.UUID.randomUUID().toString())),
                        409);
        assertThat(refused.path("type").asString())
                .as("another run's id is the run conflict, before the halt is judged")
                .endsWith(":RunChanged");
    }

    /** A Start of the story's work as the screen sends it from a raised row. */
    private String startPassingOver(final Map<String, Object> passOver) throws Exception {
        final Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("project", "project");
        body.put("story", "ST1");
        body.put("to", "Building");
        body.put("mode", "AGENT");
        body.put("seen", JSON.readTree(Seens.of(store.board())));
        body.put("passOver", passOver);
        return JSON.writeValueAsString(body);
    }

    @Test
    void aReworkChoiceWithSettingsTheReworkingRuleDoesNotOfferOrOnlyPartOfThemIsRefused()
            throws Exception {
        // A rework in settings the work rules do not allow would run an agent nobody checked.
        final String build =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":2}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(build, "STARTED", ""), 200);
        final String reader =
                call("/tasks/build/events", event(build, "ENDED", "Built"), 200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/read/events", event(reader, "STARTED", ""), 200);
        final JsonNode stopped =
                call(
                        "/tasks/read/events",
                        event(reader, "ENDED", "Findings:\n1. blocking | - | - | Preserve data"),
                        200);
        assertThat(stopped.at("/work/issues/0/reason").asString())
                .as("a reading left still stops on blocking findings")
                .isEqualTo("BLOCKING_FINDINGS");
        assertThat(stopped.path("tasks").size()).as("no rework starts by itself").isZero();
        final String revision = store.board().revision().value();
        final String choice =
                "{\"story\":\"ST1\",\"round\":1,\"choice\":\"REWORK\",\"comment\":\"\",\"seen\":"
                        + Seens.of(store.board())
                        + "";
        for (final String settings :
                List.of(
                        ",\"mode\":\"SHELL\",\"agent\":\"codex\",\"model\":\"model\"",
                        ",\"agent\":\"codex\",\"model\":\"model\"")) {
            assertThat(
                            call("/issues/AA1/reading", choice + settings + "}", 400)
                                    .path("type")
                                    .asString())
                    .as("%s is refused", settings)
                    .endsWith(":InvalidSettings");
        }
        assertThat(store.board().revision().value())
                .as("a refused choice saves nothing")
                .isEqualTo(revision);
        final JsonNode rework = call("/issues/AA1/reading", choice + "}", 200);
        assertThat(
                        List.of(
                                rework.at("/tasks/0/mode").asString(),
                                rework.at("/tasks/0/agent").asString(),
                                rework.at("/tasks/0/model").asString()))
                .as("a choice without settings reworks in the rule's first mode and model")
                .containsExactly("AGENT", "codex", "model");
    }

    @Test
    void aReworkOfAReadingThatCouldNotBeReadIsAConflictTheWindowCanName() throws Exception {
        // Harm: the window cannot tell a rework with nothing to work from apart from a bad request.
        final String build =
                call(
                                "/stories/ST1/work",
                                "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                        + Seens.of(store.board())
                                        + ",\"readingRounds\":2}",
                                200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/build/events", event(build, "STARTED", ""), 200);
        final String reader =
                call("/tasks/build/events", event(build, "ENDED", "Built"), 200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/read/events", event(reader, "STARTED", ""), 200);
        final JsonNode stopped =
                call(
                        "/tasks/read/events",
                        event(reader, "ENDED", "Findings:\n1. blocking | a.txt | x | no line"),
                        200);
        assertThat(stopped.at("/work/issues/0/readingStopped").asBoolean())
                .as("an unreadable reading stops for a choice")
                .isTrue();
        assertThat(stopped.at("/work/issues/0/reason").asString())
                .as("the reason says the findings could not be read")
                .isEqualTo("INVALID_FINDINGS");
        final JsonNode refused =
                call(
                        "/issues/AA1/reading",
                        "{\"story\":\"ST1\",\"round\":1,\"choice\":\"REWORK\",\"comment\":\"Fix it.\",\"seen\":"
                                + Seens.of(store.board())
                                + "}",
                        409);
        assertThat(refused.path("type").asString())
                .as("the refusal has its own name")
                .endsWith(":ReworkNeedsFindings");
        assertThat(refused.at("/parameters/issue").asString())
                .as("it names the issue")
                .isEqualTo("AA1");
    }

    private String rework(final String to, final @org.jspecify.annotations.Nullable String findings)
            throws Exception {
        final Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("project", "project");
        body.put("story", "ST1");
        body.put("to", to);
        body.put("mode", "AGENT");
        body.put("seen", JSON.readTree(Seens.of(store.board())));
        if (findings != null) {
            body.put("findings", findings);
        }
        return JSON.writeValueAsString(body);
    }

    @Test
    void aReworkFromReviewWithoutFindingsIsAConflictAndWritesNothing() throws Exception {
        // Harm: a rework of reviewed work starts with nothing to fix.
        store.reviewed();
        for (final String findings : new String[] {null, " "}) {
            final JsonNode refused = call("/stories/ST1/work", rework("Reworking", findings), 409);
            assertThat(refused.path("type").asString())
                    .as("the refusal has its own name")
                    .endsWith(":ReworkNeedsFindings");
            assertThat(refused.at("/parameters/issue").asString())
                    .as("it names the issue")
                    .isEqualTo("AA1");
        }
        assertThat(store.texts).as("no findings are written").isEmpty();
    }

    @Test
    void aReworkFromReviewWritesTheFindingsAndHandsThemToItsTask() throws Exception {
        // Harm: what the person found is lost, on the issue or for the task that fixes it.
        store.reviewed();
        final JsonNode order =
                call("/stories/ST1/work", rework("Reworking", "The total is off by one.\n"), 200);
        assertThat(store.texts)
                .as("the findings are written as the issue's Findings")
                .containsOnlyKeys("AA1");
        assertThat(store.texts.get("AA1").written())
                .containsExactlyEntriesOf(
                        Map.of(
                                org.fuin.porelo.planner.store.TextEdit.Part.FINDINGS,
                                "- The total is off by one.\n"));
        assertThat(order.at("/tasks/0/prompt").asString())
                .as("the task's order carries them")
                .contains("Reading and operator words:\n```\nThe total is off by one.\n");
    }

    @Test
    void aReworkWhoseChosenRepositoriesTheOrderRefusesWritesNoFindings() throws Exception {
        // Harm: findings written on an issue no task of the start works on, or on any issue of a
        // start its order then refuses for its choices.
        store.reviewed();
        store.reviewedInBeta();
        final JsonNode proposal = call("/stories/ST1/proposal", "{\"to\":\"Reworking\"}", 200);
        final var alpha = JSON.createArrayNode();
        for (final JsonNode repository : proposal.get("repositories")) {
            if (repository.path("repository").asString().equals("alpha")) {
                alpha.add(repository);
            }
        }
        assertThat(alpha).as("the proposal offers alpha: %s", proposal).hasSize(1);
        final var body =
                (tools.jackson.databind.node.ObjectNode)
                        JSON.readTree(rework("Reworking", "Fix it."));
        body.set("repositories", alpha);
        final JsonNode refused = call("/stories/ST1/work", body.toString(), 400);
        assertThat(refused.path("type").asString()).endsWith(":WorkNotAllowed");
        assertThat(store.texts).as("neither alpha's issue nor beta's is written").isEmpty();
    }

    @Test
    void findingsOnAStartThatIsNoReworkFromOutsideItsReadingAreRefused() throws Exception {
        // Harm: words the person wrote as findings silently dropped by a start that takes none.
        final JsonNode refused = call("/stories/ST1/work", rework("Building", "Fix it."), 400);
        assertThat(refused.path("type").asString()).endsWith(":InvalidSettings");
        assertThat(store.texts).as("nothing is written").isEmpty();
    }

    @Test
    void anOversizedReadingAnswerCannotSaveBeforeItCanBeReturned() throws Exception {
        // Prevents an oversized issue envelope from changing planning before it can be answered.
        final var order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + ",\"readingRounds\":1}",
                        200);
        final String build = order.at("/tasks/0/offer").asString();
        call("/tasks/build/events", event(build, "STARTED", ""), 200);
        final String reader =
                call("/tasks/build/events", event(build, "ENDED", "Built"), 200)
                        .at("/tasks/0/offer")
                        .asString();
        call("/tasks/read/events", event(reader, "STARTED", ""), 200);
        call(
                "/tasks/read/events",
                event(reader, "ENDED", "Findings:\n1. blocking | - | - | Preserve data"),
                200);
        final Board board = store.current;
        final Issue old = board.issues().getFirst();
        store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        List.of(
                                new Issue(
                                        old.id(),
                                        old.repository(),
                                        "x".repeat(WorkRecord.MOST_ANSWER),
                                        old.state(),
                                        old.size(),
                                        old.blockedBy(),
                                        old.parent(),
                                        old.link(),
                                        old.text(),
                                        old.worker(),
                                        old.risk())),
                        board.repositories());
        final var refused =
                call(
                        "/issues/AA1/reading",
                        "{\"story\":\"ST1\",\"round\":1,\"choice\":\"REVIEW_ANYWAY\",\"comment\":\"\",\"seen\":"
                                + Seens.of(store.board())
                                + "}",
                        503);
        assertThat(refused.path("type").asString())
                .as("capacity has its named refusal")
                .endsWith(":WorkRecordUnavailable");
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the refused answer performs no state write")
                .isEqualTo("Reading");
    }

    @Test
    void workGenerationsReachFollowersAtAnUnchangedStoreRevision() throws Exception {
        // Prevents Needs you and cancellation from staying hidden when no planning state changes.
        try (var subscription = changes.subscribe("project")) {
            call(
                    "/stories/ST1/work",
                    "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"Building\",\"mode\":\"AGENT\",\"seen\":"
                            + Seens.of(store.board())
                            + "}",
                    200);
            assertThat(subscription.nextTold(Duration.ZERO).told())
                    .as("a record-only change is told")
                    .isTrue();
            assertThat(store.board().revision().value())
                    .as("the store revision is unchanged")
                    .isEqualTo("r1");
            assertThat(projects.work("project").snapshot().runs())
                    .as("the follower reads its exact work generation")
                    .containsKey("ST1");
        }
    }

    private static Run progressRun(
            final Run template, final String story, final int rounds, final boolean active) {
        final var progress =
                new NextStep.Progress(
                        new ReadingCycle.Rounds(rounds, 2, false), List.of(), false, "NONE", story);
        final var offers =
                active
                        ? template.offers().stream()
                                .map(
                                        offer ->
                                                new Offer(
                                                        offer.id(),
                                                        offer.arguments(),
                                                        new NextStep.Binding(
                                                                story,
                                                                offer.binding().repository(),
                                                                offer.binding().issues(),
                                                                offer.binding().lead(),
                                                                offer.binding().state(),
                                                                offer.binding().mode(),
                                                                offer.binding().rule()),
                                                        offer.status(),
                                                        offer.task(),
                                                        offer.containerId(),
                                                        offer.machine(),
                                                        offer.since(),
                                                        offer.ended(),
                                                        offer.fingerprint(),
                                                        offer.following(),
                                                        offer.deferred(),
                                                        offer.refusal()))
                                .toList()
                        : List.<Offer>of();
        return new Run(
                template.id(),
                template.plan(),
                story,
                template.to(),
                template.mode(),
                template.comment(),
                template.coordinator(),
                template.readingRounds(),
                template.issueReadingRounds(),
                template.repositories(),
                template.since(),
                offers,
                Map.of("AA1", progress),
                false,
                false,
                null,
                java.util.Map.of(),
                java.util.List.of(),
                java.util.List.of());
    }

    private JsonNode offerWork(final String story) throws Exception {
        return call(
                "/stories/" + story + "/work",
                JSON.writeValueAsString(
                        Map.of(
                                "project", "project",
                                "story", story,
                                "to", "Building",
                                "mode", "AGENT",
                                "seen", JSON.readTree(Seens.of(store.board())))),
                200);
    }

    private static final String MOVE_AA1 = "{\"moves\":[{\"issue\":\"AA1\",\"to\":\"Review\"}]}";

    private JsonNode call(final String path, final String body, final int status) throws Exception {
        final var response =
                mvc.perform(
                                post("/projects/project" + path)
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to %s: %s", path, response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    private static String event(final String offer, final String event, final String answer) {
        return event(offer, event, answer, List.of(LANDING));
    }

    /** A report as a client sends it; an end names where its work landed, if it has. */
    private static String event(
            final String offer,
            final String event,
            final String answer,
            final List<Map<String, String>> landed) {
        final Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("offer", offer);
        body.put("event", event);
        body.put("container", "box-" + offer);
        body.put("machine", "workstation");
        if (event.equals("ENDED")) {
            final Map<String, Object> ended = new java.util.LinkedHashMap<>();
            ended.put("at", "2026-01-01T00:00:00Z");
            ended.put("finished", true);
            ended.put("why", "");
            ended.put("answer", answer);
            ended.put("unpushed", 0);
            if (!landed.isEmpty()) {
                ended.put("landed", landed);
            }
            body.put("ended", ended);
        }
        if (event.equals("LANDED")) {
            body.put("landed", landed);
        }
        return JSON.writeValueAsString(body);
    }

    /** An end that finished and pushed everything, declaring {@code outcome} with {@code why}. */
    private static String declaring(final String offer, final String outcome, final String why)
            throws Exception {
        final var body =
                (tools.jackson.databind.node.ObjectNode)
                        JSON.readTree(event(offer, "ENDED", "Built"));
        final var ended = (tools.jackson.databind.node.ObjectNode) body.path("ended");
        ended.put("why", why);
        ended.put("outcome", outcome);
        return JSON.writeValueAsString(body);
    }

    /** Where Porelo reports a build's work landed, as its task row names it. */
    private static final Map<String, String> LANDING =
            Map.of(
                    "branch", "porelo/build",
                    "ref", "refs/landed/build/porelo/build",
                    "remote", "origin/landed/build/porelo/build",
                    "commit", "0123456789abcdef0123456789abcdef01234567");

    private static Map<String, String> landing(final String name, final String value) {
        final Map<String, String> changed = new java.util.LinkedHashMap<>(LANDING);
        changed.put(name, value);
        return changed;
    }

    private static final class Store implements PlanningStore {
        /** The project's work rules. */
        private volatile Work work;

        private Board current;
        private int saves = 1;
        private boolean unreachable;

        /** What the store's judgment refuses every group with, or null when it takes them. */
        private @org.jspecify.annotations.Nullable RuntimeException judged;

        /** From which save on every save is refused as busy; negative for none. */
        private int busyAfter = -1;

        private int tried;

        /** The text edits written, by the item's id, in their order. */
        private final Map<String, org.fuin.porelo.planner.store.TextEdit> texts =
                new java.util.LinkedHashMap<>();

        /** Stands AA1 in Review, where the Reworking rule also takes work from. */
        private void reviewed() {
            final Issue old = current.issues().getFirst();
            final WorkRule rework = work.rules().get("Reworking");
            final Map<String, WorkRule> rules = new java.util.LinkedHashMap<>(work.rules());
            rules.put(
                    "Reworking",
                    new WorkRule(
                            List.of("Reading", "Review"),
                            rework.done(),
                            rework.then(),
                            rework.blocked(),
                            rework.per(),
                            rework.modes(),
                            rework.order(),
                            rework.models(),
                            rework.role()));
            work = new Work(rules, List.of());
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            "Review",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            old.id(),
                                            old.repository(),
                                            old.title(),
                                            "Review",
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "")),
                            current.repositories());
        }

        /**
         * Gives ST1 a second issue standing in Review, BB1, of a second repository, beta, beside
         * the project's own repository, home, which no task works in.
         */
        private void reviewedInBeta() {
            final Story one = current.stories().getFirst();
            final Issue first = current.issues().getFirst();
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            List.of(
                                    new Story(
                                            one.id(),
                                            one.title(),
                                            one.state(),
                                            one.priority(),
                                            null,
                                            List.of("AA1", "BB1"),
                                            "",
                                            null)),
                            List.of(
                                    first,
                                    new Issue(
                                            "BB1", "beta", "Issue", "Review", null, List.of(), null,
                                            null, "")),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("home", "alpha", "beta")));
        }

        /** Keeps each text edit and answers the board at a new revision. */
        @Override
        public Board setText(
                final Revision revision,
                final String id,
                final org.fuin.porelo.planner.store.TextEdit edit) {
            texts.put(id, edit);
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories(),
                            current.issues(),
                            current.repositories());
            return current;
        }

        private Store() {
            final WorkRule build =
                    new WorkRule(
                            List.of("Backlog"),
                            "Review",
                            "Reading",
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Build {story} {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
            final WorkRule read =
                    new WorkRule(
                            List.of("Building", "Reworking"),
                            "Review",
                            null,
                            "Reworking",
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Read {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule("Reworking", null));
            final WorkRule rework =
                    new WorkRule(
                            List.of("Reading"),
                            "Review",
                            "Reading",
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Rework {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
            work =
                    new Work(
                            Map.of("Building", build, "Reading", read, "Reworking", rework),
                            List.of());
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(
                                            List.of(
                                                    "Backlog",
                                                    "Building",
                                                    "Reading",
                                                    "Reworking",
                                                    "Review"),
                                            List.of(),
                                            List.of())
                                    .marked(List.of("Building", "Reading", "Reworking"), "Review"),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            "AA1", "alpha", "Issue", "Backlog", null, List.of(),
                                            null, null, "")),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        /** Gives ST1 a second issue, AA2, of the same repository, so a start writes both. */
        private void twoIssues() {
            final Story one = current.stories().getFirst();
            final Issue first = current.issues().getFirst();
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            List.of(
                                    new Story(
                                            one.id(),
                                            one.title(),
                                            one.state(),
                                            one.priority(),
                                            null,
                                            List.of("AA1", "AA2"),
                                            "",
                                            null)),
                            List.of(
                                    first,
                                    new Issue(
                                            "AA2", "alpha", "Issue", "Backlog", null, List.of(),
                                            null, null, "")),
                            current.repositories());
        }

        /** Writes every issue and story the writes name, each as given. */
        private Board savedEach(final Writes writes) {
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories().stream()
                                    .map(
                                            story ->
                                                    new Story(
                                                            story.id(),
                                                            story.title(),
                                                            writes.stories()
                                                                    .getOrDefault(
                                                                            story.id(),
                                                                            story.state()),
                                                            story.priority(),
                                                            null,
                                                            story.issues(),
                                                            "",
                                                            null))
                                    .toList(),
                            current.issues().stream()
                                    .map(
                                            issue ->
                                                    new Issue(
                                                            issue.id(),
                                                            issue.repository(),
                                                            issue.title(),
                                                            writes.issues()
                                                                    .getOrDefault(
                                                                            issue.id(),
                                                                            issue.state()),
                                                            null,
                                                            List.of(),
                                                            null,
                                                            null,
                                                            "",
                                                            writes.workers()
                                                                    .getOrDefault(
                                                                            issue.id(),
                                                                            issue.worker()),
                                                            Risk.ORDINARY))
                                    .toList(),
                            current.repositories());
            return current;
        }

        @Override
        public void judge(final org.fuin.porelo.planner.store.CommandGroup group) {
            final RuntimeException refusal = judged;
            if (refusal != null) {
                throw refusal;
            }
            PlanningStore.super.judge(group);
        }

        /** Supplies the same snapshot to every read. */
        @Override
        public Board board() {
            return current;
        }

        /** Keeps refresh local to the fake. */
        @Override
        public Board refresh() {
            return current;
        }

        /** Makes the actual planning effect observable through HTTP. */
        @Override
        public Board save(final Revision revision, final Writes writes) {
            if (busyAfter >= 0 && tried++ >= busyAfter) {
                throw new StoreException.Busy("project");
            }
            if (current.issues().size() > 1) {
                return savedEach(writes);
            }
            if (unreachable) {
                throw new StoreException.Unreachable("project", "timed out");
            }
            final Issue old = current.issues().getFirst();
            final String state = writes.issues().getOrDefault(old.id(), old.state());
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            state,
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            old.id(),
                                            old.repository(),
                                            old.title(),
                                            state,
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "",
                                            writes.workers().getOrDefault(old.id(), old.worker()),
                                            Risk.ORDINARY)),
                            current.repositories());
            return current;
        }

        /** The fixture has one participating issue. */
        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
