package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The plan's events are read since a revision, each with its maker and reason. */
class PlanEventsHttpTest {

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
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Build {story}: {issues}; {tasks}",
                                    Map.of("codex", "model-a"),
                                    Roles.forRule(null, null))),
                    List.of());

    /** The same rules, the working state asking for the story's analysis. */
    private static final Work ANALYZED =
            new Work(
                    Map.of(
                            "Building",
                            new WorkRule(
                                    List.of("Backlog"),
                                    "Review",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Analyze {story}: {issues}; {tasks}",
                                    Map.of("codex", "model-a"),
                                    Map.of(),
                                    WorkRule.Result.ANALYSIS,
                                    Roles.forRule(null, WorkRule.Result.ANALYSIS))),
                    List.of());

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A task Porelo certified for the project, whose offer the test reports started. */
    private static final Caller TASK = new Caller("task:project:walk357");

    private static final String PLANS = "/projects/project/plans";
    private static final String START =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;

    /** Each issue's state, as the tracker holds it. */
    private final Map<String, String> states = new LinkedHashMap<>();

    /** Each issue's field Plan that holds a text, as the tracker holds it. */
    private final Map<String, String> marks = new LinkedHashMap<>();

    private int revision;

    /** Whether the store's next save is read by a background poll before its call notes it. */
    private boolean pollInSave;

    /** The title of the board's first story. */
    private String title = "Story";

    /** Thrown once by the store's next save right after it wrote, as a planner that dies. */
    private volatile @org.jspecify.annotations.Nullable Error diesAfterSave;

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;

    private Board board;

    private Projects projects;

    private ChangesRegistry changes;

    private MockMvc mvc;

    @BeforeEach
    void serveAStoreThatSavesItsMovesThroughTheRealControllers() {
        states.put("AA1", "Backlog");
        states.put("AA2", "Backlog");
        states.put("AA3", "Backlog");
        board = board();
        projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES));
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
    }

    /** The store over the test's states, as each start of the planner opens it. */
    private PlanningStore store() {
        return new PlanningStore() {
            /** The board keeps the field Plan, which a released plan marks its issues in. */
            @Override
            public boolean keepsPlanMarks() {
                return true;
            }

            @Override
            public Board board() {
                return board;
            }

            @Override
            public Board refresh() {
                return board;
            }

            @Override
            public Board save(final Revision seen, final Writes writes) {
                states.putAll(writes.issues());
                writes.plans()
                        .forEach(
                                (id, text) -> {
                                    if (text.isEmpty()) {
                                        marks.remove(id);
                                    } else {
                                        marks.put(id, text);
                                    }
                                });
                board = PlanEventsHttpTest.this.board();
                final Error dies = diesAfterSave;
                if (dies != null) {
                    diesAfterSave = null;
                    throw dies;
                }
                if (pollInSave) {
                    pollInSave = false;
                    changes.refresh("project");
                }
                return board;
            }
        };
    }

    /** Serves the registry's projects through the real controllers. */
    private void serve() {
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                // The project's own queue, as the planner's configuration hands it.
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        (project, store) ->
                                                new CallerQueue(
                                                        project, projects.queue(project, store))),
                                RunOperations.over(projects, changes),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held),
                                new PlanController(new PlanService(projects, changes)),
                                new TrackerQueryController(new BoardReads(projects.tracker())),
                                new PlanQueryController(
                                        new PlanQueries(projects::work, new TaskHelds())))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new PlanNoteHolds(projects))
                        .build();
    }

    @AfterEach
    void close() {
        changes.close();
    }

    private Board board() {
        final List<Issue> issues = new ArrayList<>();
        states.forEach(
                (id, state) ->
                        issues.add(
                                new Issue(
                                                id,
                                                "alpha",
                                                "Issue " + id,
                                                state,
                                                null,
                                                List.of(),
                                                null,
                                                null,
                                                "")
                                        .withPlan(marks.get(id))));
        return new Board(
                new Revision("board@" + ++revision),
                new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                title,
                                "Backlog",
                                "High",
                                null,
                                List.of("AA1", "AA2"),
                                "Description",
                                null),
                        new Story(
                                "ST2",
                                "Other story",
                                "Backlog",
                                "High",
                                null,
                                List.of("AA3"),
                                "Description",
                                null)),
                issues,
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")));
    }

    @Test
    void aMoveInTheWindowIsReadSinceTheRevisionBeforeItWithThePersonAsItsMaker() throws Exception {
        // Harm: a move of an issue of the plan leaves no event, so a reader of the plan's events
        // never learns that the plan's work moved, nor who moved it.
        released("ST1");
        final long before = json(call(get(plan())), 200).path("revision").asLong();

        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));

        final JsonNode page = json(call(get(plan() + "/events?since=" + (before + 1))), 200);
        final List<JsonNode> moved = new ArrayList<>();
        page.path("events")
                .forEach(
                        event -> {
                            if ("ISSUE_MOVED".equals(event.path("kind").asString())) {
                                moved.add(event);
                            }
                        });
        assertThat(moved).as("the move's events in %s", page).hasSize(1);
        final JsonNode event = moved.getFirst();
        assertThat(event.path("subject").asString()).as("the issue moved").isEqualTo("AA2");
        assertThat(event.path("revision").asLong()).as("its revision").isGreaterThan(before);
        assertThat(event.path("maker").path("kind").asString()).as("its maker").isEqualTo("PERSON");
        assertThat(event.path("reason").path("code").asString()).as("its reason").isNotBlank();
        assertThat(event.path("change").path("to").asString())
                .as("the state it moved to")
                .isEqualTo("Review");
        assertThat(page.has("next")).as("no page follows the last").isFalse();
    }

    @Test
    void aWindowsMoveCutOffAtTheStoreIsInThePlansEventsOnceAfterTheRestart() throws Exception {
        // Harm: a stop between a window's save at the tracker and its plan event loses the move
        // from the plan's events, or tells it twice once the next start finds it standing. It
        // guards the outcome over HTTP, whichever path of the start tells the move; that the
        // outbox's mark tells it is proven in CommandRunnerTest.
        changes.close();
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final WorkRecord first = new WorkRecord(environment, false);
        projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES), first);
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
        released("ST1");
        diesAfterSave = new StackOverflowError();

        // The window's move is queued and answered at once; the project's worker writes it, and
        // the Error goes on from the worker's thread with the write left begun, as a planner that
        // dies does.
        json(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")), 202);
        for (int look = 0; look < 200 && diesAfterSave != null; look++) {
            Thread.sleep(25);
        }
        assertThat(diesAfterSave).as("the worker wrote the move and died").isNull();
        assertThat(states).as("the move stands at the tracker").containsEntry("AA2", "Review");
        changes.close();
        projects.forgetAll();
        first.close();

        final WorkRecord second = new WorkRecord(environment, false);
        try {
            projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES), second);
            projects.put("project", "https://example.org/p/project.git", null);
            serve();
            List<JsonNode> moved = List.of();
            for (int look = 0; look < 100 && moved.isEmpty(); look++) {
                // The start's resume writes what was due on a thread of its own.
                moved = moved(json(call(get(plan() + "/events?since=1")), 200));
                if (moved.isEmpty()) {
                    Thread.sleep(50);
                }
            }
            changes.refresh("project");
            moved = moved(json(call(get(plan() + "/events?since=1")), 200));

            assertThat(moved).as("the window's move, once").hasSize(1);
            assertThat(moved.getFirst().path("subject").asString()).isEqualTo("AA2");
            assertThat(moved.getFirst().path("maker").path("kind").asString())
                    .as("its maker")
                    .isEqualTo("PERSON");
            assertThat(moved.getFirst().path("change").path("to").asString()).isEqualTo("Review");
        } finally {
            changes.close();
            projects.forgetAll();
            second.close();
        }
    }

    @Test
    void aTasksMoveThatEndedBeforeThePlansWereOpenedIsInThePlansEventsOnce() throws Exception {
        // Harm: a task moves an issue of a running plan while the planner starts, before its plans
        // are opened, and the plan never tells the move, as nothing asked it at that moment.
        changes.close();
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final WorkRecord first = new WorkRecord(environment, false);
        projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES), first);
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
        released("ST1");
        final String offer = startedAs(TASK, "ST1");
        changes.close();
        projects.forgetAll();
        first.close();

        final WorkRecord second = new WorkRecord(environment, false);
        try {
            projects =
                    TestProjects.of(
                            Openers.ruled(() -> store(), () -> RULES),
                            second,
                            savingBeforeResume(
                                    new org.fuin.porelo.planner.store.CommandGroup(
                                                    "early",
                                                    List.of(
                                                            new org.fuin.porelo.planner.store
                                                                    .Command.Write(
                                                                    "early/0",
                                                                    "AA2",
                                                                    new Writes(
                                                                            Map.of("AA2", "Review"),
                                                                            Map.of()),
                                                                    org.fuin.porelo.planner.store
                                                                            .Basis.of(board),
                                                                    org.fuin.porelo.planner.store
                                                                            .Recheck.none())))
                                            .by(TASK.name())));
            projects.put("project", "https://example.org/p/project.git", null);
            serve();
            assertThat(states).as("the move stands").containsEntry("AA2", "Review");
            List<JsonNode> moved = List.of();
            for (int look = 0; look < 100 && moved.isEmpty(); look++) {
                changes.refresh("project");
                moved = of(moved(json(call(get(plan() + "/events?since=1")), 200)), "AA2");
                if (moved.isEmpty()) {
                    Thread.sleep(50);
                }
            }
            changes.refresh("project");
            moved = of(moved(json(call(get(plan() + "/events?since=1")), 200)), "AA2");

            assertThat(moved).as("the task's move, once").hasSize(1);
            assertThat(moved.getFirst().path("maker").toString())
                    .as("who moved it")
                    .isEqualTo(
                            "{\"kind\":\"TASK\",\"role\":\"author\",\"task\":\"" + offer + "\"}");
            assertThat(moved.getFirst().path("change").path("from").asString())
                    .as("where it stood")
                    .isEqualTo("Building");
            assertThat(moved.getFirst().path("change").path("save").asString())
                    .as("the save that moved it")
                    .startsWith("early");
        } finally {
            changes.close();
            projects.forgetAll();
            second.close();
        }
    }

    @Test
    void aTasksEndTellsEachIssueThePlannerMovedWithItsStatesAndTheRuleOnceInTheReport()
            throws Exception {
        // Harm: the issues a finished task leaves move without a word, so the person reads the
        // plan's report and never learns what the planner moved, from where and by which rule.
        released("ST1");

        endedAs(TASK, startedAs(TASK, "ST1"));
        changes.refresh("project");

        assertThat(reportedMoves())
                .as("each issue once, by the planner, under the rule of the task")
                .containsExactly(
                        "AA1 Building-Review by PLANNER under Building",
                        "AA2 Building-Review by PLANNER under Building");
    }

    @Test
    void aTasksEndCutOffAfterItsFirstWriteTellsThatMoveOnceAfterTheRestartAndNoOther()
            throws Exception {
        // Harm: a stop between the planner's save at the tracker and its plan events loses the
        // move from the report, tells it twice once the next start finds it standing, or tells
        // one that never reached the tracker.
        changes.close();
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final WorkRecord first = new WorkRecord(environment, false);
        projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES), first);
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
        released("ST1");
        final String offer = startedAs(TASK, "ST1");
        diesAfterSave = new StackOverflowError();

        org.assertj.core.api.Assertions.catchThrowable(() -> endedAs(TASK, offer));
        assertThat(diesAfterSave).as("the planner wrote a move and died").isNull();
        assertThat(states).as("it stands at the tracker").containsEntry("AA1", "Review");
        changes.close();
        projects.forgetAll();
        first.close();

        final WorkRecord second = new WorkRecord(environment, false);
        try {
            projects = TestProjects.of(Openers.ruled(() -> store(), () -> RULES), second);
            projects.put("project", "https://example.org/p/project.git", null);
            serve();
            List<String> told = List.of();
            for (int look = 0; look < 100 && told.isEmpty(); look++) {
                // The start's resume settles what was due on a thread of its own.
                changes.refresh("project");
                told = reportedMoves();
                if (told.isEmpty()) {
                    Thread.sleep(50);
                }
            }
            changes.refresh("project");

            assertThat(reportedMoves())
                    .as("what stands, once")
                    .containsExactly("AA1 Building-Review by PLANNER under Building");
            assertThat(states).as("the rest was not written").containsEntry("AA2", "Building");
        } finally {
            changes.close();
            projects.forgetAll();
            second.close();
        }
    }

    @Test
    void anAcceptedAnalysisTellsEachIssueThePlannerMovedOnWithTheRuleThatAskedForIt()
            throws Exception {
        // Harm: the person accepts an analysis and the plan's report tells its issues as moved
        // outside the planner, or not at all.
        projects = TestProjects.of(Openers.ruled(() -> store(), () -> ANALYZED));
        projects.put("project", "https://example.org/p/project.git", null);
        changes.close();
        serve();
        final WritePaths.StandInAnalyses analyses = new WritePaths.StandInAnalyses();
        projects.work("project").analyses(analyses);
        released("ST1");

        analyses.state = org.fuin.porelo.planner.core.StoryAnalyses.State.ACCEPTED;
        projects.work("project").analysisAccepted("ST1");
        changes.refresh("project");

        assertThat(reportedMoves())
                .as("each issue once, by the planner, under the rule that asked")
                .containsExactly(
                        "AA1 Building-Review by PLANNER under Building",
                        "AA2 Building-Review by PLANNER under Building");
    }

    /** Reports the offer's task ended done, its work landed, as Porelo's follow does. */
    private void endedAs(final Caller caller, final String offer) {
        projects.work("project")
                .report(
                        caller.name().substring(caller.name().lastIndexOf(':') + 1),
                        new Report(
                                offer,
                                Event.ENDED,
                                "box",
                                "workstation",
                                new org.fuin.porelo.planner.core.work.Ended(
                                        java.time.Instant.EPOCH.toString(),
                                        true,
                                        "",
                                        "Done.",
                                        0,
                                        List.of(
                                                new org.fuin.porelo.planner.core.NextStep.Landing(
                                                        "work/built",
                                                        "refs/landed/task/work/built",
                                                        "origin/landed/task/work/built",
                                                        "0123456789abcdef0123456789abcdef01234567")),
                                        null)));
    }

    /** The moves the plan's report shows, each as its issue, states, maker and rule. */
    private List<String> reportedMoves() throws Exception {
        final JsonNode report = json(call(get(plan() + "/report?since=1")), 200);
        final List<String> told = new ArrayList<>();
        for (final JsonNode entry : report.path("entries")) {
            final JsonNode event = entry.path("event");
            if ("ISSUE_MOVED".equals(event.path("kind").asString())) {
                told.add(
                        event.path("subject").asString()
                                + " "
                                + event.path("change").path("from").asString()
                                + "-"
                                + event.path("change").path("to").asString()
                                + " by "
                                + event.path("maker").path("kind").asString()
                                + " under "
                                + event.path("rule").asString("none"));
            }
        }
        return told;
    }

    /** The events of one item. */
    private static List<JsonNode> of(final List<JsonNode> events, final String item) {
        return events.stream()
                .filter(event -> item.equals(event.path("subject").asString()))
                .toList();
    }

    /** The planner's queues, the group given written before the project's queue is resumed. */
    private static ProjectQueues savingBeforeResume(
            final org.fuin.porelo.planner.store.CommandGroup group) {
        final RunnerQueues real = new RunnerQueues();
        return (place, store, saved) -> {
            final ProjectQueue queue = real.queue(place, store, saved);
            return (ProjectQueue)
                    java.lang.reflect.Proxy.newProxyInstance(
                            ProjectQueue.class.getClassLoader(),
                            new Class<?>[] {ProjectQueue.class},
                            (proxy, method, arguments) -> {
                                if (method.getName().equals("resumeAside")) {
                                    queue.submit(group);
                                }
                                try {
                                    return method.invoke(queue, arguments);
                                } catch (final java.lang.reflect.InvocationTargetException failed) {
                                    throw failed.getCause();
                                }
                            });
        };
    }

    @Test
    void aMoveByATaskAndOneOnTheTrackerByHandEachNameTheirMakerAndReason() throws Exception {
        // Harm: a task's move reads as the person's, a change on the tracker by hand reads as a
        // save of the planner, or a run's own save is told again as the next caller's move, so
        // nobody can tell who moved the plan's work. Each story is released into a plan of its
        // own, so each move is told in the plan whose scope holds its item, and in no other.
        released("ST1");
        released("ST2");
        final String offer = startedAs(TASK, "ST1");

        saved(call(moves("{\"moves\":[{\"issue\":\"AA3\",\"to\":\"Review\"}]}"), TASK));
        states.put("AA1", "Review");
        board = board();
        changes.refresh("project");

        final List<JsonNode> second =
                moved(json(call(get(PLANS + "/" + planOf("ST2").id() + "/events?since=1")), 200));
        assertThat(second).as("the second story's plan: the task's move alone").hasSize(1);
        assertThat(second.getFirst().path("subject").asString()).as("the task's").isEqualTo("AA3");
        assertThat(second.getFirst().path("maker").toString())
                .as("its maker, the task by its role and offer")
                .isEqualTo("{\"kind\":\"TASK\",\"role\":\"author\",\"task\":\"" + offer + "\"}");
        assertThat(second.getFirst().path("reason").path("code").asString())
                .as("its reason")
                .isEqualTo("MOVED");

        final List<org.fuin.porelo.planner.core.plan.PlanEvent> first =
                planOf("ST1").kept().stream()
                        .filter(
                                event ->
                                        event.kind()
                                                == org.fuin.porelo.planner.core.plan.EventKind
                                                        .ISSUE_MOVED)
                        .toList();
        assertThat(first).as("the first story's plan: the run's save and the hand's").hasSize(2);
        // The task's start saved its run's issues: told once by the run, never again as a move.
        assertThat(first.getFirst().maker().kind())
                .as("the run's save's maker")
                .isEqualTo(Maker.Kind.PLANNER);
        assertThat(first.getFirst().reason().code()).as("its reason").isEqualTo("SAVED");
        assertThat(first.get(1).subject()).as("the hand's").isEqualTo("AA1");
        assertThat(first.get(1).maker().kind()).as("its maker").isEqualTo(Maker.Kind.OUTSIDE);
        assertThat(first.get(1).reason().code()).as("its reason").isEqualTo("MOVED_OUTSIDE");
    }

    /**
     * The path of the project's newest plan as its list names it, or of a plan it does not hold
     * while it has none.
     */
    private String plan() throws Exception {
        final JsonNode listed = json(call(get(PLANS)), 200).path("plans");
        return listed.isEmpty()
                ? PLANS + "/no-such-plan"
                : PLANS + "/" + listed.get(listed.size() - 1).path("id").asString();
    }

    /** The plan whose scope holds a story. */
    private org.fuin.porelo.planner.core.Plans planOf(final String story) {
        for (final org.fuin.porelo.planner.core.Plans plans : projects.work("project").allPlans()) {
            final var plan = plans.plan();
            if (plan != null && plan.scope().runs().contains(story)) {
                return plans;
            }
        }
        throw new AssertionError("no plan holds " + story);
    }

    @Test
    void manyEventsArePagedUnder60000CharactersWithoutSkippingOne() throws Exception {
        // Harm: a reader that follows next misses an event, or gets a page larger than an agent's
        // tool takes.
        released("ST1");
        for (int at = 0; at < 300; at++) {
            final String to = at % 2 == 0 ? "Review" : "Backlog";
            saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"" + to + "\"}]}")));
        }
        final long last = json(call(get(plan())), 200).path("revision").asLong();

        final List<Long> read = new ArrayList<>();
        long since = 1;
        int pages = 0;
        while (true) {
            final MockHttpServletResponse answer = call(get(plan() + "/events?since=" + since));
            assertThat(answer.getContentAsString().length())
                    .as("a page's JSON characters")
                    .isLessThan(60_000);
            final JsonNode page = json(answer, 200);
            pages++;
            page.path("events").forEach(event -> read.add(event.path("revision").asLong()));
            if (!page.has("next")) {
                break;
            }
            since = page.path("next").asLong();
            assertThat(since).as("next follows the page's last").isEqualTo(read.getLast() + 1);
        }
        assertThat(pages).as("the pages").isGreaterThan(1);
        assertThat(read)
                .as("every revision once, in order")
                .isEqualTo(java.util.stream.LongStream.rangeClosed(1, last).boxed().toList());
    }

    @Test
    void aReportStartsAfterThePersonsMarkThatOnlyMovesOnAndATasksAtThePlansStart()
            throws Exception {
        // Harm: the person reads the whole plan again every morning, or never sees what a mark
        // moved by a read, a task or an older window passed over.
        assertThat(json(call(get(plan() + "/report")), 404).path("title").asString())
                .as("no plan")
                .isEqualTo("NoPlan");
        released("ST1");
        final JsonNode whole = json(call(get(plan() + "/report")), 200);
        assertThat(whole.path("since").asLong()).as("the plan's start").isEqualTo(1);
        assertThat(whole.path("sinceAt").asString()).as("when it started").isNotBlank();
        assertThat(whole.has("readTo")).as("a mark nobody set").isFalse();
        assertThat(whole.path("entries").valueStream().toList())
                .as("the order with the work rule it was made under, as the plan's log kept it")
                .anySatisfy(
                        entry -> {
                            assertThat(entry.path("group").asString()).isEqualTo("DECISION");
                            assertThat(entry.at("/event/rule").asString()).isEqualTo("Building");
                        });
        assertThat(whole.path("stories").valueStream().map(s -> s.path("story").asString()))
                .as("the stories on the last page")
                .containsExactly("ST1");
        assertThat(json(call(get(plan() + "/report")), 200).path("since").asLong())
                .as("after a read, which marks nothing")
                .isEqualTo(1);

        final long read = whole.path("revision").asLong();
        assertThat(marked(read, 200).path("readTo").asLong()).as("the mark").isEqualTo(read);
        assertThat(marked(1, 200).path("readTo").asLong())
                .as("the mark after an older one")
                .isEqualTo(read);
        assertThat(marked(read + 1000, 400).path("title").asString())
                .as("a revision the plan does not have")
                .isEqualTo("InvalidInput");
        for (final String body :
                List.of("{}", "{\"revision\":\"1\"}", "{\"revision\":1,\"other\":1}", "[]")) {
            assertThat(json(call(mark(body)), 400).path("title").asString())
                    .as("%s", body)
                    .isEqualTo("InvalidSettings");
        }

        final JsonNode rest = json(call(get(plan() + "/report")), 200);
        assertThat(rest.path("since").asLong()).as("after the mark").isEqualTo(read + 1);
        assertThat(rest.path("readTo").asLong()).isEqualTo(read);
        assertThat(rest.path("entries").isEmpty()).as("nothing new in %s", rest).isTrue();
        startedAs(TASK, "ST1");
        assertThat(json(call(get(plan() + "/report"), TASK), 200).path("since").asLong())
                .as("a task's report")
                .isEqualTo(1);
        assertThat(json(call(get(plan() + "/report?since=x")), 400).path("title").asString())
                .isEqualTo("InvalidName");
    }

    @Test
    void aReportIsPagedUnder60000CharactersWhereItsStoriesDoNotFitBesideTheLastEntriesToo()
            throws Exception {
        // Harm: a page grows past what an agent's tool takes once the stories join the last
        // entries, or the entries that make room for them are lost.
        title = "A long title ".repeat(80);
        board = board();
        released("ST1");
        for (int at = 0; at < 200; at++) {
            states.put("AA2", at % 2 == 0 ? "Review" : "Backlog");
            board = board();
            changes.refresh("project");
        }
        final long last = json(call(get(plan())), 200).path("revision").asLong();
        boolean madeRoom = false;
        for (long from = 1; from < last; from += 2) {
            long since = from;
            final List<Long> read = new ArrayList<>();
            while (true) {
                final MockHttpServletResponse answer = call(get(plan() + "/report?since=" + since));
                final int length = answer.getContentAsString().length();
                assertThat(length).as("the page from %s", since).isLessThan(60_000);
                final JsonNode page = json(answer, 200);
                page.path("entries")
                        .forEach(entry -> read.add(entry.at("/event/revision").asLong()));
                assertThat(page.has("stories"))
                        .as("the last page alone")
                        .isEqualTo(!page.has("next"));
                if (!page.has("next")) {
                    break;
                }
                madeRoom |= length < 59_000;
                assertThat(page.path("next").asLong()).as("the page moves on").isGreaterThan(since);
                since = page.path("next").asLong();
            }
            assertThat(read)
                    .as("every move from %s on, once and in order", from)
                    .isEqualTo(moves(from));
        }
        assertThat(madeRoom).as("a page whose entries made room for the stories").isTrue();
    }

    /** The revisions of the moves the plan's events tell from a revision on. */
    private List<Long> moves(final long from) throws Exception {
        final List<Long> moves = new ArrayList<>();
        long since = from;
        while (true) {
            final JsonNode page = json(call(get(plan() + "/events?since=" + since)), 200);
            for (final JsonNode event : page.path("events")) {
                if (List.of("ISSUE_MOVED", "RUN_ORDERED", "PLAN_STARTED", "REVIEW_REACHED")
                        .contains(event.path("kind").asString())) {
                    moves.add(event.path("revision").asLong());
                }
            }
            if (!page.has("next")) {
                return moves;
            }
            since = page.path("next").asLong();
        }
    }

    private JsonNode marked(final long revision, final int status) throws Exception {
        return json(call(mark("{\"revision\":" + revision + "}")), status);
    }

    private MockHttpServletRequestBuilder mark(final String body) throws Exception {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        plan() + "/report/read")
                .contentType("application/json")
                .content(body);
    }

    @Test
    void aSinceThatNamesNoRevisionIsRefusedAndAProjectWithoutAPlanHasNoEvents() throws Exception {
        // Harm: a typo reads as an empty page, or a project that never planned reads as one that
        // planned nothing.
        assertThat(json(call(get(plan() + "/events?since=1")), 404).path("title").asString())
                .as("no plan")
                .isEqualTo("NoPlan");
        released("ST1");
        for (final String since : List.of("0", "-1", "x", "99999999999999999999")) {
            assertThat(
                            json(call(get(plan() + "/events?since=" + since)), 400)
                                    .path("title")
                                    .asString())
                    .as("since %s", since)
                    .isEqualTo("InvalidName");
        }
        assertThat(json(call(get(plan() + "/events")), 400).path("title").asString())
                .as("no since")
                .isEqualTo("InvalidName");
    }

    @Test
    void theViewsAnswerTheSameFiguresAsGetPlanToTheWindowAndToATask() throws Exception {
        // Harm: an agent's question over the plan answers other figures than the plan it reads,
        // or a task sees less or more of the plan than the views over running work allow.
        released("ST1");
        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));
        final JsonNode plan = json(call(get(plan() + "?placements=true")), 200);
        final JsonNode events = json(call(get(plan() + "/events?since=1")), 200).path("events");

        for (final Caller caller : List.of(Caller.WINDOW, TASK)) {
            final JsonNode head =
                    json(call(query("SELECT id, state, revision, tokens FROM plan"), caller), 200);
            assertThat(head.path("rows").toString())
                    .as("the plan's head to %s", caller)
                    .isEqualTo(
                            "[[\""
                                    + plan.path("id").asString()
                                    + "\",\"RUNNING\","
                                    + plan.path("revision").asLong()
                                    + ","
                                    + plan.path("bounds").path("tokens").asLong()
                                    + "]]");
            final JsonNode placed =
                    json(
                            call(
                                    query(
                                            "SELECT groupId, lane, position, reasonCode FROM"
                                                    + " placements ORDER BY position"),
                                    caller),
                            200);
            final List<String> expected = new ArrayList<>();
            plan.path("placements")
                    .forEach(
                            each ->
                                    expected.add(
                                            "[\""
                                                    + each.path("group").asString()
                                                    + "\",\""
                                                    + each.path("lane").asString()
                                                    + "\","
                                                    + each.path("order").asLong()
                                                    + ",\""
                                                    + each.path("reason").path("code").asString()
                                                    + "\"]"));
            assertThat(placed.path("rows").toString())
                    .as("the placements to %s", caller)
                    .isEqualTo("[" + String.join(",", expected) + "]");
            assertThat(expected).as("placements to compare").isNotEmpty();
            final JsonNode logged =
                    json(
                            call(
                                    query(
                                            "SELECT revision, kind, makerKind, reasonCode, subject"
                                                    + " FROM planEvents ORDER BY revision"),
                                    caller),
                            200);
            assertThat(logged.path("rows").size())
                    .as("the events to %s", caller)
                    .isEqualTo(events.size());
            assertThat(logged.path("rows").get(events.size() - 1).toString())
                    .as("the last event to %s", caller)
                    .isEqualTo(
                            "["
                                    + events.get(events.size() - 1).path("revision").asLong()
                                    + ",\"ISSUE_MOVED\",\"PERSON\",\"MOVED\",\"AA2\"]");
        }
    }

    @Test
    void aReadThatTakesTheBoardACallJustSavedLeavesTheMoveToTheCallsMaker() throws Exception {
        // Harm: a background read of the tracker that ends between a call's save and its note
        // tells the person's move as made outside the planner.
        released("ST1");
        pollInSave = true;

        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));
        changes.refresh("project");

        final List<JsonNode> all = moved(json(call(get(plan() + "/events?since=1")), 200));
        assertThat(pollInSave).as("the read ran within the save").isFalse();
        assertThat(
                        all.stream()
                                .filter(
                                        event ->
                                                "Review"
                                                        .equals(
                                                                event.path("change")
                                                                        .path("to")
                                                                        .asString()))
                                .map(event -> event.path("maker").path("kind").asString())
                                .toList())
                .as("the move's makers in %s", all)
                .containsExactly("PERSON");
        assertThat(all.stream().map(event -> event.path("maker").path("kind").asString()).toList())
                .as("the makers of every move")
                .doesNotContain("OUTSIDE");
    }

    @Test
    void aTaskWithOffersInTwoRunsIsTheTaskOfTheWrittenStorysOffer() throws Exception {
        // Harm: a task whose offers sit in two runs is given to no maker for a write of one story.
        released("ST1");
        released("ST2");
        final String offer = startedAs(TASK, "ST1");
        final org.fuin.porelo.planner.core.work.Snapshot now = projects.work("project").snapshot();
        final org.fuin.porelo.planner.core.work.Run other =
                java.util.Objects.requireNonNull(now.runs().get("ST2@plan-st2"), "run");
        final org.fuin.porelo.planner.core.work.Offer held =
                java.util.Objects.requireNonNull(now.runs().get("ST1@plan-st1"), "run")
                        .offers()
                        .getFirst();
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs =
                new LinkedHashMap<>(now.runs());
        runs.put("ST2@plan-st2", withOffers(other, List.of(withId(held, "other-offer", null))));
        final org.fuin.porelo.planner.core.work.Snapshot two =
                new org.fuin.porelo.planner.core.work.Snapshot(now.generation(), runs);

        assertThat(makerOf(TASK, "ST1", two))
                .as("the maker of a write to ST1")
                .isEqualTo(Maker.task("author", offer));
        assertThat(makerOf(TASK, "ST2", two))
                .as("the maker of a write to ST2")
                .isEqualTo(Maker.task("author", "other-offer"));
    }

    @Test
    void aTaskThatTwoOffersOfOneRunNameIsTheTaskOfTheOfferNotEnded() throws Exception {
        // Harm: a task whose ended offer and running offer sit in one run is given to no maker.
        released("ST1");
        final String offer = startedAs(TASK, "ST1");
        final org.fuin.porelo.planner.core.work.Snapshot now = projects.work("project").snapshot();
        final org.fuin.porelo.planner.core.work.Run run =
                java.util.Objects.requireNonNull(now.runs().get("ST1@plan-st1"), "run");
        final org.fuin.porelo.planner.core.work.Offer held = run.offers().getFirst();
        final org.fuin.porelo.planner.core.work.Offer done =
                withId(
                        held,
                        "ended-offer",
                        new org.fuin.porelo.planner.core.work.Ended(
                                "2026-01-01T00:00:00Z",
                                true,
                                "",
                                "done",
                                0,
                                List.of(),
                                null,
                                null));
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs = new LinkedHashMap<>();
        for (final List<org.fuin.porelo.planner.core.work.Offer> offers :
                List.of(List.of(done, held), List.of(held, done))) {
            runs.put("ST1@plan-st1", withOffers(run, offers));
            final org.fuin.porelo.planner.core.work.Snapshot two =
                    new org.fuin.porelo.planner.core.work.Snapshot(now.generation(), runs);

            assertThat(makerOf(TASK, "ST1", two))
                    .as("the maker with the offers in the order %s", offers)
                    .isEqualTo(Maker.task("author", offer));
        }
    }

    @Test
    void aPersonsCallIsMadeByThePerson() throws Exception {
        // Harm: the person's change is told as a task's or the planner's.
        released("ST1");

        assertThat(makerOf(Caller.WINDOW, null)).as("the maker").isEqualTo(Maker.PERSON);
    }

    @Test
    void aSignedTaskWhoseOfferTheRecordHoldsIsThatTaskByItsRoleAndOffer() throws Exception {
        // Harm: a task's change is told as someone else's, or as no task the plan knows.
        released("ST1");
        final String offer = startedAs(TASK, "ST1");

        assertThat(makerOf(TASK, null)).as("the maker").isEqualTo(Maker.task("author", offer));
        assertThat(makerOf(TASK, "ST1"))
                .as("the maker of a write to its story")
                .isEqualTo(Maker.task("author", offer));
    }

    @Test
    void aSignedTaskWhoseOfferTheRecordDoesNotHoldIsGivenToNoMaker() throws Exception {
        // Harm: a task's change is told as one no save of the planner made, or given to an offer
        // the task does not hold.
        released("ST1");
        released("ST2");
        startedAs(TASK, "ST1");

        assertThatThrownBy(() -> makerOf(new Caller("task:project:stranger1"), null))
                .as("a task no offer names")
                .isInstanceOf(PlanMakers.Unattributed.class);
        assertThatThrownBy(() -> makerOf(TASK, "ST2"))
                .as("a task whose offer is not in the written story's run")
                .isInstanceOf(PlanMakers.Unattributed.class);
    }

    @Test
    void aSavesMakerIsReadFromItsLabelAsThePersonTheTaskByItsOfferOrTheLabelItself()
            throws Exception {
        // Harm: a save read long after its call is given to the wrong task, or to nobody.
        released("ST1");
        released("ST2");
        final String offer = startedAs(TASK, "ST1");
        final org.fuin.porelo.planner.core.work.Snapshot record =
                projects.work("project").snapshot();
        final CallerMakers makers = new CallerMakers();

        assertThat(makers.saved(record, "ST1", "")).as("no label").isEqualTo(Maker.PERSON);
        assertThat(makers.saved(record, "ST1", TASK.name()))
                .as("a task of the story's run")
                .isEqualTo(Maker.task("author", offer));
        assertThat(makers.saved(record, "ST2", TASK.name()))
                .as("a task of another story's run")
                .isEqualTo(Maker.task("author", offer));
        assertThat(makers.saved(record, "ST1", "task:project:stranger1"))
                .as("a task no offer names")
                .isEqualTo(Maker.label("task:project:stranger1"));
    }

    /** The maker a call of a caller names, read through a real request on this thread. */
    private Maker makerOf(final Caller caller, final String story) {
        return makerOf(caller, story, projects.work("project").snapshot());
    }

    /** The maker a call of a caller names over the given record. */
    private static Maker makerOf(
            final Caller caller,
            final String story,
            final org.fuin.porelo.planner.core.work.Snapshot work) {
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(Caller.ATTRIBUTE, caller);
        final RequestAttributes before = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return new CallerMakers().maker(work, story);
        } finally {
            RequestContextHolder.setRequestAttributes(before);
        }
    }

    /** The offer under another id, ended or not. */
    private static org.fuin.porelo.planner.core.work.Offer withId(
            final org.fuin.porelo.planner.core.work.Offer offer,
            final String id,
            final org.fuin.porelo.planner.core.work.Ended ended) {
        return new org.fuin.porelo.planner.core.work.Offer(
                id,
                offer.arguments(),
                offer.binding(),
                offer.status(),
                offer.task(),
                offer.containerId(),
                offer.machine(),
                offer.since(),
                ended,
                offer.fingerprint(),
                offer.following(),
                offer.deferred(),
                offer.refusal(),
                offer.reviewAnyway(),
                offer.reworkComment(),
                offer.rework(),
                offer.startRefusal());
    }

    /** The run with the given offers. */
    private static org.fuin.porelo.planner.core.work.Run withOffers(
            final org.fuin.porelo.planner.core.work.Run run,
            final List<org.fuin.porelo.planner.core.work.Offer> offers) {
        return new org.fuin.porelo.planner.core.work.Run(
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
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                java.util.Map.of(),
                java.util.List.of(),
                java.util.List.of());
    }

    /** Reports the story's first offer started by a caller's task, as Porelo's follow does. */
    private String startedAs(final Caller caller, final String story) {
        final WorkRun work = projects.work("project");
        final String offer =
                java.util.Objects.requireNonNull(work.work(story), "run").offers().getFirst().id();
        final String task = caller.name().substring(caller.name().lastIndexOf(':') + 1);
        work.report(task, new Report(offer, Event.STARTED, "box", "workstation", null));
        return offer;
    }

    private static List<JsonNode> moved(final JsonNode page) {
        final List<JsonNode> moved = new ArrayList<>();
        page.path("events")
                .forEach(
                        event -> {
                            if ("ISSUE_MOVED".equals(event.path("kind").asString())) {
                                moved.add(event);
                            }
                        });
        return moved;
    }

    private MockHttpServletResponse call(final MockHttpServletRequestBuilder request)
            throws Exception {
        return call(request, Caller.WINDOW);
    }

    private MockHttpServletResponse call(
            final MockHttpServletRequestBuilder request, final Caller caller) throws Exception {
        final RequestAttributes before = RequestContextHolder.getRequestAttributes();
        try {
            return mvc.perform(
                            request.with(
                                            PersonCalls.socket(
                                                    caller.task()
                                                            ? PlannerSocket.TASKS
                                                            : PlannerSocket.PLANNER))
                                    .requestAttr(Caller.ATTRIBUTE, caller))
                    .andReturn()
                    .getResponse();
        } finally {
            // A call that throws leaves its request, and so its caller, on this thread.
            RequestContextHolder.setRequestAttributes(before);
        }
    }

    /**
     * Starts a story's work through its Start, then orders it into a plan of its own, as the
     * release of the plan's draft does.
     */
    private void released(final String story) throws Exception {
        json(call(start(story)), 200);
        final String plan = "plan-" + story.toLowerCase(java.util.Locale.ROOT);
        // The release writes the plan's mark on its issues before the plan runs.
        for (final String issue : board.story(story).orElseThrow().issues()) {
            marks.put(issue, projects.host() + "/" + plan);
        }
        board = board();
        final org.fuin.porelo.planner.core.WorkRun work = projects.work("project");
        final org.fuin.porelo.planner.core.work.Run run =
                java.util.Objects.requireNonNull(work.work(story), "the story's run");
        // A release orders a run of its own; the run of no plan the Start made ends first.
        work.stop(story, run.id());
        work.order(
                story,
                run.to(),
                new org.fuin.porelo.planner.core.WorkOrder.Decision(
                        run.mode(),
                        org.fuin.porelo.planner.store.Basis.of(board),
                        null,
                        "",
                        run.readingRounds(),
                        null),
                org.fuin.porelo.planner.core.work.Start.into(plan));
    }

    private MockHttpServletRequestBuilder start(final String story) {
        return post("/projects/project/stories/" + story + "/work")
                .contentType("application/json")
                .content(
                        START.replace("ST1", story)
                                .replace("\"seen\":\"SEEN\"", "\"seen\":" + Seens.of(board)));
    }

    private static MockHttpServletRequestBuilder query(final String text) {
        return post("/projects/project/query/plans")
                .contentType("application/json")
                .content("{\"text\":\"" + text + "\"}");
    }

    private static MockHttpServletRequestBuilder moves(final String body) {
        return post("/projects/project/states").contentType("application/json").content(body);
    }

    /** Checks a move's 202 answer and waits, through getSave, for its save to be written. */
    private JsonNode saved(final MockHttpServletResponse response) throws Exception {
        final JsonNode queued = json(response, 202);
        assertThat(
                        SaveEnds.ended(mvc, "project", queued.path("save").asString())
                                .path("state")
                                .asString())
                .as("the save written")
                .isEqualTo("SAVED");
        return queued;
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus())
                .as("HTTP status with body %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }
}
