package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** A story without issues accepted by the assistant's start, on a board a tracker keeps. */
class PreAnalysisHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String OWN = "example-project";

    private static final String CODE = "example-app";

    private static final String TALKING = "In Pre-Analysis";

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of(
                                    "New",
                                    TALKING,
                                    "Accepted",
                                    "Backlog",
                                    "Building",
                                    "Review",
                                    "Finished"),
                            List.of(),
                            List.of("Finished"),
                            List.of("Building", "Review"))
                    .marked(List.of(TALKING, "Building"), "Review")
                    .withPreAnalysis(TALKING);

    /** What Porelo is asked to start, with where the story stood when it was asked. */
    private final class Porelo implements OfferHandover {
        private final List<String> asked = new ArrayList<>();
        private java.util.function.Consumer<String> whileAsked = offer -> {};
        private StartResult answer = new StartResult.Started("talk-1", "box");
        private boolean refusedHere;

        @Override
        public Map<String, StartResult> order(final String project, final List<Offered> offers) {
            throw new AssertionError("no run starts here");
        }

        @Override
        public StartResult assistant(final String project, final Offered offer) {
            asked.add(onBoard().state());
            whileAsked.accept(offer.offer());
            return answer;
        }

        @Override
        public StartResult assistantStart(final String project, final String offer) {
            return answer;
        }

        @Override
        public boolean assistantRefused(final String project, final String offer) {
            return refusedHere;
        }

        @Override
        public void changed(final String project) {}
    }

    /** How long a start without a task is looked for. */
    private static final Duration GONE = Duration.ofMinutes(3);

    @TempDir Path state;

    private final Porelo porelo = new Porelo();

    /** What Porelo's list says of every start's task. */
    private volatile TaskLookup.Found task =
            new TaskLookup.Found.Task("talk-1", TaskLookup.State.RUNNING);

    private final VirtualClock clock = new VirtualClock();
    private final List<String> told = new ArrayList<>();
    private WorkService work;
    private PreAnalysisSettling settling;

    private StandInTracker tracker;
    private StandInTracker.Held story;
    private Projects projects;
    private ChangesRegistry changes;
    private MockMvc mvc;

    private void serve(final List<String> options) {
        tracker = new StandInTracker(new VirtualClock(), options, () -> false);
        List.of(OWN, CODE).forEach(repository -> tracker.labelsBut(repository, 0));
        story = tracker.add(OWN, IssueMapping.STORY_TYPE, "New");
        tracker.describe(story, "Tag stories", "**What must be true.** They are tagged.\n", null);
        final TrackedProject project =
                new TrackedProject(
                        URI.create(StandInTracker.FORGE),
                        StandInTracker.OWNER,
                        "adapter",
                        org.fuin.porelo.planner.store.ProjectRepository.named(List.of(OWN, CODE)),
                        WORKFLOW,
                        "c0ffee0",
                        states ->
                                WORKFLOW.states().stream()
                                        .filter(states::contains)
                                        .findFirst()
                                        .orElse(null),
                        "github",
                        StandInTracker.BOARD);
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> "github_pat_stand_in_0123456789",
                        Duration.ofSeconds(30),
                        System::nanoTime);
        projects =
                TestProjects.of(
                        Openers.ruled(
                                () ->
                                        StoreConfiguration.adapters(
                                                        tokens,
                                                        adapter -> (access, board) -> tracker,
                                                        Duration.ofSeconds(5))
                                                .open("alpha", project, () -> project),
                                PreAnalysisHttpTest::rules),
                        new WorkRecord(
                                Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime),
                        new RunnerQueues());
        projects.tools(TestProjects.RELEASED);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        work = new WorkService(projects, changes);
        work.handingOver(porelo);
        final BoardService service =
                BoardService.of(
                        projects.tracker(), changes, queues, Problems.ITEMS, CallBudget.DEFAULT);
        settling = settling(service);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        service,
                                        new BoardItemReads(
                                                projects.tracker(), work::preAnalysisStarts)),
                                RunOperations.over(projects, changes, queues, work),
                                new EditsController(service),
                                new BoardChangeController(
                                        new BoardChangeService(
                                                projects.tracker(),
                                                changes,
                                                service,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        projects.put("alpha", StandInBoard.CLONE, null);
        projects.work("alpha");
        projects.store("alpha").refresh();
    }

    /** The settling as a planner just started makes it. */
    private PreAnalysisSettling settling(final BoardService service) {
        return new PreAnalysisSettling(
                projects,
                work,
                new PreAnalysisMoves(service),
                (project, offer) -> task,
                project -> told.add(listedNow()),
                clock,
                PreAnalysisSettling.SAID,
                GONE);
    }

    /** What the windows are told of the story: its state and how its start stands. */
    private String listedNow() {
        try {
            return listed().get("state").asString()
                    + " "
                    + listed().at("/preAnalysis/state").asString("");
        } catch (final Exception failed) {
            throw new AssertionError(failed);
        }
    }

    /** Counts the moves sent to the tracker from now on. */
    private List<String> moves() {
        final List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
        tracker.gate(
                each -> {
                    if (each.kind().equals("execute")) {
                        sent.add(each.kind());
                    }
                });
        return sent;
    }

    private static StartResult.Refused lost() {
        return new StartResult.Refused(
                new StartRefusal("NotStartedByPlanner", Map.of(), "Start the assistant again."));
    }

    @AfterEach
    void close() {
        settling.close();
        changes.close();
        projects.forgetAll();
    }

    /** One rule, from Backlog on, which names the assistant's agent. */
    private static Work rules() {
        final WorkRule rule = StandInBoard.rule(List.of("Backlog"), "Review", null, null, null);
        return new Work(
                Map.of("Building", rule), List.of(), Map.of(rule.role().name(), rule.role()));
    }

    private Story onBoard() {
        return projects.store("alpha").board().story(story.id()).orElseThrow();
    }

    private Map<String, BoardStart> recorded() {
        return projects.work("alpha").snapshot().boardAssistants();
    }

    private MockHttpServletResponse call(final String path, final ObjectNode body)
            throws Exception {
        return mvc.perform(
                        post("/projects/alpha" + path)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body.toString()))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(final MockHttpServletResponse answer, final int status)
            throws Exception {
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(status);
        return JSON.readTree(answer.getContentAsString());
    }

    private ObjectNode request() {
        final ObjectNode body = JSON.createObjectNode().put("words", "Talk with me.");
        body.put("story", story.id());
        body.putObject("seen").put(story.id(), onBoard().version().value());
        return body;
    }

    /** The story as the window lists it. */
    private JsonNode listed() throws Exception {
        final JsonNode list =
                JSON.readTree(
                        mvc.perform(get("/projects/alpha/stories"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        return list.get("stories").get(0);
    }

    private void nothingHappened() {
        assertThat(porelo.asked).as("the assistants asked for").isEmpty();
        assertThat(recorded()).as("the starts recorded").isEmpty();
        assertThat(onBoard().state()).as("the story's state").isEqualTo("New");
        assertThat(story.at("New")).as("its state at the tracker").isTrue();
    }

    @Test
    void anEmptyStoryIsMovedFirstAndExactlyOneAssistantIsAskedForIt() throws Exception {
        // Harm: an accepted idea without issues stands still in Accepted, or an assistant works for
        // a story that never left New.
        serve(WORKFLOW.states());

        final JsonNode started = json(call("/assistant", request()), 200);

        assertThat(porelo.asked).as("one start, the story there already").containsExactly(TALKING);
        assertThat(onBoard().state()).as("on the board").isEqualTo(TALKING);
        assertThat(story.at(TALKING)).as("at the tracker").isTrue();
        final String offer = started.at("/task/offer").asString();
        assertThat(recorded()).as("the start recorded").containsOnlyKeys(offer);
        assertThat(recorded().get(offer).story()).as("with its story").isEqualTo(story.id());
        assertThat(started.at("/task/prompt").asString())
                .as("its brief")
                .contains("the pre-analysis of the story " + story.id(), "Talk with me.");
        assertThat(listed().at("/preAnalysis/key").asString())
                .as("the story leads to its own task")
                .isEqualTo(offer);
        assertThat(listed().at("/preAnalysis/container").asString()).isEqualTo("talk-1");
    }

    @Test
    void withoutTheStatusOptionNoAssistantStartsAndTheReasonIsAnswered() throws Exception {
        // Harm: an assistant talks of a story the tracker cannot show as talked of.
        serve(WORKFLOW.states().stream().filter(each -> !each.equals(TALKING)).toList());

        final JsonNode refused = json(call("/assistant", request()), 422);

        assertThat(refused.get("title").asString()).as("the name").isEqualTo("MoveNotAllowed");
        assertThat(refused.at("/parameters/reason").asString())
                .as("the reason")
                .contains("The project's field Status has no option " + TALKING);
        nothingHappened();
    }

    @Test
    void aStoryChangedMeanwhileIsRefusedAndNothingStarts() throws Exception {
        // Harm: the assistant talks of a story other than the person saw.
        serve(WORKFLOW.states());
        final ObjectNode old = request();
        tracker.personEdits(story.id(), "title", story.id());
        projects.store("alpha").refresh();

        final JsonNode refused = json(call("/assistant", old), 409);

        assertThat(refused.get("title").asString()).as("the name").isEqualTo("ItemChanged");
        nothingHappened();
    }

    @Test
    void aStoryOrTheVersionsSeenAloneAreInvalidAndAnUnknownStoryIsNone() throws Exception {
        // Harm: a start that lost its story starts an assistant of none and moves nothing.
        serve(WORKFLOW.states());
        for (final String left : List.of("story", "seen")) {
            final ObjectNode half = request();
            half.remove(left);
            assertThat(json(call("/assistant", half), 400).get("title").asString())
                    .as("without %s", left)
                    .isEqualTo("InvalidSettings");
        }
        final ObjectNode unknown = request().put("story", OWN + "#99");
        assertThat(json(call("/assistant", unknown), 404).get("title").asString())
                .as("an unknown story")
                .isEqualTo("NoSuchStory");
        nothingHappened();
    }

    @Test
    void aStartPoreloRefusesAtOnceMovesTheStoryBackAndAWaitingOneLeavesItThere() throws Exception {
        // Harm: a story stands in its pre-analysis though no assistant will ever talk of it.
        serve(WORKFLOW.states());
        porelo.answer =
                new StartResult.Refused(
                        new StartRefusal("AdapterNotInstalled", Map.of(), "Not installed."));

        final JsonNode refused = json(call("/assistant", request()), 200);

        assertThat(refused.at("/start/state").asString()).as("the start").isEqualTo("refused");
        assertThat(onBoard().state()).as("back").isEqualTo("New");
        assertThat(story.at("New")).as("at the tracker too").isTrue();
        assertThat(listed().has("preAnalysis")).as("no start stands for it").isFalse();

        porelo.answer = new StartResult.Waiting(StartResult.WaitsOn.MEMORY_SHORT);
        json(call("/assistant", request()), 200);
        assertThat(onBoard().state()).as("a start that waits").isEqualTo(TALKING);
        assertThat(listed().at("/preAnalysis/state").asString()).isEqualTo("waiting");
    }

    @Test
    void theIssuesMadeThereStandInTheStateAfterItAndTheStoryFollows() throws Exception {
        // Harm: an issue made in New takes the accepted story back to New.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        final ObjectNode change = JSON.createObjectNode();
        for (final String key : List.of("one", "two")) {
            final ObjectNode made = change.withArray("creates").addObject();
            made.put("key", key).put("repository", CODE).put("title", "Made " + key);
            made.put("story", story.id());
            made.putObject("parts").put("whatMustBeTrue", "It works.");
        }

        json(call("/changes", change), 200);

        assertThat(onBoard().issues()).as("both issues").hasSize(2);
        for (final String issue : onBoard().issues()) {
            assertThat(tracker.held(issue).at("Accepted")).as("%s at the tracker", issue).isTrue();
        }
        assertThat(onBoard().state()).as("the story").isEqualTo("Accepted");
        assertThat(listed().has("preAnalysis")).as("its pre-analysis is over").isFalse();
    }

    private static final StartResult.Refused NOT_INSTALLED =
            new StartResult.Refused(
                    new StartRefusal("AdapterNotInstalled", Map.of(), "Not installed."));

    @Test
    void theRecordNamesTheStoryBeforeTheTrackerIsAskedToMoveIt() throws Exception {
        // Harm: a planner stopped between the two takes its own pre-analysis for another planner's
        // and leaves the story there.
        serve(WORKFLOW.states());
        final ObjectNode body = request();
        final List<String> stories = new ArrayList<>();
        tracker.gate(
                each -> {
                    if (each.kind().equals("execute")) {
                        recorded().values().forEach(start -> stories.add(start.story()));
                    }
                });

        json(call("/assistant", body), 200);

        assertThat(stories)
                .as("the story recorded as the move is sent")
                .containsExactly(story.id());
    }

    @Test
    void aMoveTheTrackerRefusesLeavesNoRecordAndNoAssistant() throws Exception {
        // Harm: the record claims a pre-analysis that never began.
        serve(WORKFLOW.states());
        final ObjectNode body = request();
        tracker.refuseCommands(each -> each.startsWith("MoveTo"));

        assertThat(call("/assistant", body).getStatus()).as("refused").isGreaterThanOrEqualTo(400);

        nothingHappened();
    }

    @Test
    void aMoveNobodyKnowsTheEndOfStartsNothingAndKeepsTheStorysRecord() throws Exception {
        // Harm: an assistant talks of a story that may stand in New, or the story moves later and
        // no planner knows whose pre-analysis it is.
        serve(WORKFLOW.states());
        final ObjectNode body = request();
        tracker.unknownOutcome(each -> each.startsWith("MoveTo"));

        final JsonNode told = JSON.readTree(call("/assistant", body).getContentAsString());

        assertThat(told.get("title").asString())
                .as("told as what it is, never as refused")
                .isNotIn("MoveNotAllowed", "ItemChanged");
        assertThat(porelo.asked).as("no assistant").isEmpty();
        assertThat(recorded().values())
                .as("the story's record")
                .extracting(BoardStart::story)
                .containsExactly(story.id());

        final MockHttpServletResponse again = call("/assistant", request());
        assertThat(again.getStatus()).as("a second press").isGreaterThanOrEqualTo(400);
        assertThat(porelo.asked).as("still no assistant").isEmpty();
        assertThat(recorded()).as("and no second record").hasSize(1);
    }

    @Test
    void oneOfTwoPressesAtOnceStartsTheOnlyAssistant() throws Exception {
        // Harm: two windows press for one story, and two assistants make its issues twice.
        serve(WORKFLOW.states());
        final ObjectNode body = request();
        try (var presses = Executors.newFixedThreadPool(2)) {
            final var begun = new java.util.concurrent.CountDownLatch(1);
            final var second =
                    presses.submit(
                            () -> {
                                begun.await();
                                return call("/assistant", body);
                            });
            tracker.gate(
                    each -> {
                        if (each.kind().equals("execute") && begun.getCount() > 0) {
                            begun.countDown();
                            // The second press comes while the first's move is out.
                            java.util.concurrent.locks.LockSupport.parkNanos(500_000_000L);
                        }
                    });
            final MockHttpServletResponse first = call("/assistant", body);
            begun.countDown();

            json(first, 200);
            final MockHttpServletResponse other =
                    second.get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(JSON.readTree(other.getContentAsString()).path("title").asString(""))
                    .as("the second press")
                    .isIn("ItemChanged", "MoveNotAllowed");
        }
        assertThat(porelo.asked).as("the assistants").hasSize(1);
        assertThat(recorded()).as("the records").hasSize(1);
    }

    @Test
    void aStoryThatCannotBeMovedBackIsToldToStandThereAndKeepsItsRecord() throws Exception {
        // Harm: the person reads that nothing started and never learns that the story stays there.
        serve(WORKFLOW.states());
        final ObjectNode body = request();
        porelo.answer = NOT_INSTALLED;
        porelo.whileAsked = offer -> tracker.refuseCommands(each -> each.startsWith("MoveTo"));

        final JsonNode answer = json(call("/assistant", body), 200);

        assertThat(answer.at("/start/refusal/detail").asString())
                .as("Porelo's words, then where the story stands")
                .startsWith("Not installed.")
                .contains("The story still stands in " + TALKING);
        assertThat(onBoard().state()).as("on the board").isEqualTo(TALKING);
        assertThat(recorded().values())
                .as("the record still names it")
                .extracting(BoardStart::story)
                .containsExactly(story.id());
    }

    @Test
    void aRefusedStartMovesNoStoryThatAPersonMovedOnOrThatBelongsToANewerStart() throws Exception {
        // Harm: the person's own move, or a newer assistant's pre-analysis, is undone.
        serve(WORKFLOW.states());
        porelo.answer = NOT_INSTALLED;
        porelo.whileAsked =
                offer -> {
                    tracker.moves(story.id(), "Accepted");
                    projects.store("alpha").refresh();
                };
        json(call("/assistant", request()), 200);
        assertThat(onBoard().state()).as("where the person put it").isEqualTo("Accepted");

        tracker.moves(story.id(), "New");
        projects.store("alpha").refresh();
        final String newer = java.util.UUID.randomUUID().toString();
        porelo.whileAsked = offer -> projects.work("alpha").boardAssistant(newer, story.id());
        json(call("/assistant", request()), 200);
        assertThat(onBoard().state()).as("the newer start's").isEqualTo(TALKING);
    }

    @Test
    void aSecondIssueTheSameTaskMakesInACallOfItsOwnStandsBesideTheFirst() throws Exception {
        // Harm: the first issue took the story to Accepted, and the second, made in New, takes it
        // back.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        final Caller task = new Caller("task:alpha:talk", Caller.Assistant.NO, story.id());
        for (final String title : List.of("First", "Second")) {
            final ObjectNode issue = JSON.createObjectNode();
            issue.put("repository", CODE).put("title", title).put("mustBeTrue", "It works.");
            issue.put("story", story.id());
            issue.set("seen", request().get("seen"));
            final MockHttpServletResponse made =
                    mvc.perform(
                                    post("/projects/alpha/issues")
                                            .requestAttr(Caller.ATTRIBUTE, task)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(issue.toString()))
                            .andReturn()
                            .getResponse();
            assertThat(made.getStatus()).as(made.getContentAsString()).isLessThan(300);
        }

        assertThat(onBoard().issues()).as("both issues").hasSize(2);
        for (final String issue : onBoard().issues()) {
            assertThat(tracker.held(issue).at("Accepted")).as("%s at the tracker", issue).isTrue();
        }
        assertThat(onBoard().state()).as("the story").isEqualTo("Accepted");
    }

    @Test
    void theAssistantMakesNoIssueWhereNoTaskWorksByAnyOfItsCalls() throws Exception {
        // Harm: the person agrees to an issue no task can ever start on, and learns it only once
        // the story stands in Accepted.
        serve(WORKFLOW.states());
        final Caller making =
                new Caller("task:alpha:talk", Caller.Assistant.YES_WITHOUT_RIGHTS, null);
        final Caller changing = new Caller("task:alpha:talk", Caller.Assistant.YES);

        final JsonNode issue = json(as(making, "/issues", newIssue(OWN)), 422);
        assertThat(issue.get("title").asString()).as("createIssue").isEqualTo("IssueNotAllowed");
        assertThat(issue.toString()).as("where it may lie").contains(CODE + ".");
        final JsonNode batch = json(as(changing, "/changes", newIssues(OWN)), 200);
        assertThat(batch.toString())
                .as("applyBoardChange")
                .contains("IssueNotAllowed", "No task works in the project's own repository");
        final JsonNode idea = json(as(making, "/stories", newStory(OWN)), 422);
        assertThat(idea.toString())
                .as("createStory")
                .contains(
                        "IdeaRefused", "issues[0].repository: No task works in the project's own");
        assertThat(projects.store("alpha").refresh().issues()).as("nothing made").isEmpty();
        assertThat(projects.store("alpha").board().stories()).as("no story either").hasSize(1);

        json(as(making, "/issues", newIssue(CODE)), 201);
        json(as(changing, "/changes", newIssues(CODE)), 200);
        json(as(making, "/stories", newStory(CODE)), 201);
        assertThat(projects.store("alpha").refresh().issues())
                .as("made where a task works")
                .hasSize(3);
    }

    @Test
    void whileNobodyCanSayWhoMakesAnIssueWhereNoTaskWorksItIsNotMade() throws Exception {
        // Harm: the assistant's issue passes the check while Porelo's list cannot be read.
        serve(WORKFLOW.states());
        final Caller unread = new Caller("task:alpha:talk", Caller.Assistant.UNREAD);

        assertThat(json(as(unread, "/issues", newIssue(OWN)), 503).get("title").asString())
                .as("nobody can say")
                .isEqualTo("TasksUnreadable");
        json(as(unread, "/issues", newIssue(CODE)), 201);
        assertThat(projects.store("alpha").refresh().issues()).as("the other alone").hasSize(1);
    }

    private MockHttpServletResponse as(
            final Caller caller, final String path, final ObjectNode body) throws Exception {
        return mvc.perform(
                        post("/projects/alpha" + path)
                                .requestAttr(Caller.ATTRIBUTE, caller)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body.toString()))
                .andReturn()
                .getResponse();
    }

    private static ObjectNode newIssue(final String repository) {
        final ObjectNode issue = JSON.createObjectNode();
        issue.put("repository", repository).put("title", "Alone").put("mustBeTrue", "It works.");
        issue.putObject("seen");
        return issue;
    }

    private static ObjectNode newIssues(final String repository) {
        final ObjectNode change = JSON.createObjectNode();
        final ObjectNode made = change.withArray("creates").addObject();
        made.put("key", "one").put("repository", repository).put("title", "Made");
        made.putObject("parts").put("whatMustBeTrue", "It works.");
        return change;
    }

    private static ObjectNode newStory(final String repository) {
        final ObjectNode body = JSON.createObjectNode();
        final ObjectNode idea = body.putObject("idea");
        idea.putObject("story")
                .put("title", "Tags")
                .put("gain", "They find it.")
                .put("test", "Look.")
                .put("priority", "High");
        idea.withArray("issues")
                .addObject()
                .put("repository", repository)
                .put("title", "Of a story")
                .put("mustBeTrue", "It works.")
                .put("worker", "Agent");
        body.putObject("seen");
        return body;
    }

    @Test
    void theStoryOfAnEndedAssistantGoesBackOnceAndOfOneThatWorksOrIsUnknownNever()
            throws Exception {
        // Harm: a story broken off stands in its pre-analysis for ever, or one talked of leaves it.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        final List<String> sent = moves();
        settling.pass("alpha");
        task = new TaskLookup.Found.NotReadable();
        assertThat(settling.pass("alpha")).as("looked at again").isNotNull();
        assertThat(onBoard().state()).as("while Porelo says no end").isEqualTo(TALKING);

        task = new TaskLookup.Found.Task("talk-1", TaskLookup.State.ENDED);
        settling.pass("alpha");

        assertThat(onBoard().state()).as("once it ended").isEqualTo("New");
        assertThat(story.at("New")).as("at the tracker").isTrue();
        assertThat(settling.pass("alpha")).as("nothing is left to do").isNull();
        assertThat(sent).as("the saves of both passes").hasSize(1);
    }

    @Test
    void aStoryLeftBetweenItsMoveAndItsStartGoesBackOncePoreloCannotBeMakingItsTask()
            throws Exception {
        // Harm: a planner stopped in between leaves the story there for ever; or a task Porelo was
        // still making for it works on a story taken away.
        serve(WORKFLOW.states());
        porelo.whileAsked =
                offer -> {
                    throw new IllegalStateException("the planner stops");
                };
        try {
            call("/assistant", request());
        } catch (final Exception stopped) {
            assertThat(stopped).hasStackTraceContaining("the planner stops");
        }
        assertThat(onBoard().state()).as("left there").isEqualTo(TALKING);
        porelo.answer = lost();
        task = new TaskLookup.Found.NotFound();

        assertThat(settling.pass("alpha")).as("the wait").isEqualTo(GONE);
        assertThat(onBoard().state()).as("while the task may be made").isEqualTo(TALKING);
        clock.pass(GONE);
        settling.pass("alpha");

        assertThat(onBoard().state()).as("then").isEqualTo("New");
        assertThat(porelo.asked).as("no second start").hasSize(1);
    }

    @Test
    void aStoryWhoseTaskPoreloIsStillMakingStaysHoweverLongThatTakes() throws Exception {
        // Harm: an image build outlasts the wait, the story goes back to New, and then its
        // assistant begins all the same.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        porelo.answer = lost();
        task = new TaskLookup.Found.NotFound();
        settling.pass("alpha");
        task = new TaskLookup.Found.Task("", TaskLookup.State.STARTING);

        for (int at = 0; at < 3; at++) {
            clock.pass(GONE);
            assertThat(settling.pass("alpha")).as("looked at again").isEqualTo(GONE);
            assertThat(onBoard().state()).as("while it is made").isEqualTo(TALKING);
        }

        task = new TaskLookup.Found.NotFound();
        settling.pass("alpha");
        assertThat(onBoard().state()).as("the wait begins only now").isEqualTo(TALKING);
        clock.pass(GONE);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("with neither start nor task").isEqualTo("New");
    }

    @Test
    void aStartRefusedLateIsToldOnTheStoryBeforeTheStoryGoesBack() throws Exception {
        // Harm: the card jumps back to New and nobody learns why no assistant came.
        serve(WORKFLOW.states());
        porelo.answer = new StartResult.Waiting(StartResult.WaitsOn.MEMORY_SHORT);
        task = new TaskLookup.Found.NotFound();
        json(call("/assistant", request()), 200);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("while it waits").isEqualTo(TALKING);
        porelo.answer = NOT_INSTALLED;
        porelo.refusedHere = true;

        settling.pass("alpha");
        settling.pass("alpha");

        task = new TaskLookup.Found.NotReadable();
        settling.pass("alpha");
        task = new TaskLookup.Found.NotFound();
        settling.pass("alpha");

        assertThat(told).as("told once, still there").containsExactly(TALKING + " refused");
        assertThat(listed().at("/preAnalysis/refusal/detail").asString())
                .as("with the reason")
                .isEqualTo("Not installed.");
        clock.pass(PreAnalysisSettling.SAID);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("after it was told").isEqualTo("New");
    }

    @Test
    void aStoryThePersonMovedOrANewerStartTookIsNotTouchedByAnOlderEnd() throws Exception {
        // Harm: the end of an old assistant undoes the person's move or a newer pre-analysis.
        serve(WORKFLOW.states());
        final String older = json(call("/assistant", request()), 200).at("/task/offer").asString();
        tracker.moves(story.id(), "Accepted");
        projects.store("alpha").refresh();
        final List<String> sent = moves();
        task = new TaskLookup.Found.Task("talk-1", TaskLookup.State.ENDED);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("the person's move").isEqualTo("Accepted");

        tracker.moves(story.id(), TALKING);
        projects.store("alpha").refresh();
        projects.work("alpha").boardAssistant(java.util.UUID.randomUUID().toString(), story.id());
        settling.close();
        settling =
                new PreAnalysisSettling(
                        projects,
                        work,
                        new PreAnalysisMoves(
                                BoardService.of(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker()),
                                        Problems.ITEMS,
                                        CallBudget.DEFAULT)),
                        (project, offer) ->
                                new TaskLookup.Found.Task(
                                        "talk",
                                        offer.equals(older)
                                                ? TaskLookup.State.ENDED
                                                : TaskLookup.State.RUNNING),
                        project -> {},
                        clock,
                        PreAnalysisSettling.SAID,
                        GONE);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("the newer start's").isEqualTo(TALKING);
        assertThat(sent).as("the saves").isEmpty();
    }

    @Test
    void aStoryNoStartOfThisPlannerIsKnownForIsWarnedOfAndStays() throws Exception {
        // Harm: a story talked of on another computer is taken away, or nobody sees that it may
        // stand there for ever.
        serve(WORKFLOW.states());
        assertThat(listed().get("warnings")).as("in New").isEmpty();
        tracker.moves(story.id(), TALKING);
        projects.store("alpha").refresh();
        task = new TaskLookup.Found.NotFound();

        settling.pass("alpha");

        assertThat(onBoard().state()).as("it stays").isEqualTo(TALKING);
        assertThat(listed().at("/warnings/0/kind").asString())
                .as("its warning")
                .isEqualTo("PreAnalysisElsewhere");
        assertThat(listed().has("preAnalysis")).as("no start is told").isFalse();
    }

    @Test
    void anIssueAttachedByHandGivesTheStoryItsState() throws Exception {
        // Harm: the end of the assistant takes a story with work in it back to New.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        final StandInTracker.Held issue = tracker.add(CODE, "Task", "Backlog");
        tracker.personEdits(issue.id(), "parent", story.id());
        projects.store("alpha").refresh();
        final List<String> sent = moves();
        task = new TaskLookup.Found.Task("talk-1", TaskLookup.State.ENDED);

        settling.pass("alpha");

        assertThat(onBoard().state()).as("the issue's state").isEqualTo("Backlog");
        assertThat(sent).as("nothing is written for it").isEmpty();
    }

    @Test
    void aMoveBackThatFailedIsTriedAgainOnlyAfterItsPause() throws Exception {
        // Harm: each pass writes the same refused move, and the tracker's budget is spent.
        serve(WORKFLOW.states());
        json(call("/assistant", request()), 200);
        task = new TaskLookup.Found.Task("talk-1", TaskLookup.State.ENDED);
        tracker.refuseCommands(each -> each.startsWith("MoveTo"));
        final List<String> sent = moves();

        for (int at = 0; at < 3; at++) {
            assertThat(settling.pass("alpha")).as("it comes back").isNotNull();
        }

        assertThat(sent).as("the saves of three passes").hasSize(1);
        tracker.refuseCommands(each -> false);
        clock.pass(GONE);
        settling.pass("alpha");
        assertThat(onBoard().state()).as("after the pause").isEqualTo("New");
    }

    /** The real starter, whose starts find no certified key until told otherwise. */
    private OfferStarter starter(
            final List<String> sent,
            final java.util.concurrent.atomic.AtomicBoolean key,
            final StartsHolds holds) {
        final OfferStarter starter =
                new OfferStarter(
                        projects,
                        work,
                        offer -> {
                            sent.add(offer.callerKey());
                            return key.get()
                                    ? new PoreloStarts.Outcome.Started("talk-1")
                                    : new PoreloStarts.Outcome.Refused(
                                            new PoreloStarts.Refusal.NoCertifiedKey(
                                                    "alpha", "planner/r"));
                        },
                        (project, offer) -> new TaskLookup.Found.NotFound(),
                        work.stockEnds(),
                        holds,
                        GONE,
                        Duration.ofSeconds(30),
                        Duration.ofHours(1));
        work.handingOver(starter);
        return starter;
    }

    private static void eventually(final java.util.function.BooleanSupplier holds)
            throws Exception {
        final long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!holds.getAsBoolean()) {
            assertThat(System.nanoTime()).as("within 10 seconds").isLessThan(end);
            Thread.sleep(10);
        }
    }

    @Test
    void aChangeOfTheTasksAloneBringsTheStoryOfAnEndedAssistantBack() throws Exception {
        // Harm: nothing looks at the story when its task ends, and it stands there until somebody
        // restarts the planner.
        serve(WORKFLOW.states());
        final var key = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (OfferStarter starter =
                starter(
                        java.util.Collections.synchronizedList(new ArrayList<>()),
                        key,
                        StartsHolds.Held.None::new)) {
            starter.settling(settling::changed);
            json(call("/assistant", request()), 200);
            assertThat(onBoard().state()).as("while it works").isEqualTo(TALKING);
            task = new TaskLookup.Found.Task("talk-1", TaskLookup.State.ENDED);

            starter.changed("alpha");

            eventually(() -> onBoard().state().equals("New"));
        }
    }

    @Test
    void aWaitingStartWhoseStoryLeftNeverBegins() throws Exception {
        // Harm: the key comes later, and an assistant talks of a story in New or beside a newer
        // assistant of the same story.
        serve(WORKFLOW.states());
        final List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
        final var key = new java.util.concurrent.atomic.AtomicBoolean();
        try (OfferStarter starter = starter(sent, key, StartsHolds.Held.None::new)) {
            final String first =
                    json(call("/assistant", request()), 200).at("/task/offer").asString();
            assertThat(listed().at("/preAnalysis/state").asString()).isEqualTo("waiting");
            tracker.moves(story.id(), "New");
            projects.store("alpha").refresh();
            final String second =
                    json(call("/assistant", request()), 200).at("/task/offer").asString();
            sent.clear();
            key.set(true);

            starter.changed("alpha");

            eventually(
                    () -> starter.assistantStart("alpha", second) instanceof StartResult.Started);
            assertThat(sent).as("the starts sent").containsOnly(second);
            assertThat(starter.assistantStart("alpha", first))
                    .as("the older one")
                    .isInstanceOfSatisfying(
                            StartResult.Refused.class,
                            refused ->
                                    assertThat(refused.refusal().detail())
                                            .contains("its story left the pre-analysis"));
        }
    }

    @Test
    void aStoryThatLeavesRightBeforeTheStartKeepsTheStartBack() throws Exception {
        // Harm: the pass read the board, the person moves the story, and the assistant begins.
        serve(WORKFLOW.states());
        final List<String> sent = java.util.Collections.synchronizedList(new ArrayList<>());
        final var key = new java.util.concurrent.atomic.AtomicBoolean(true);
        final var reads = new java.util.concurrent.atomic.AtomicInteger();
        final StartsHolds holds =
                () -> {
                    // The pass reads them first at its begin, then again right before the start.
                    if (reads.incrementAndGet() == 2) {
                        tracker.moves(story.id(), "New");
                        projects.store("alpha").refresh();
                    }
                    return new StartsHolds.Held.None();
                };
        try (OfferStarter starter = starter(sent, key, holds)) {
            final JsonNode answer = json(call("/assistant", request()), 200);

            assertThat(answer.at("/start/state").asString()).as("the start").isEqualTo("refused");
            assertThat(reads.get()).as("the story left during the pass").isGreaterThanOrEqualTo(2);
            assertThat(sent).as("the starts sent").isEmpty();
        }
    }
}
