package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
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

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A task Porelo certified for the project, whose offer the test reports started. */
    private static final Caller TASK = new Caller("task:project:walk357");

    private static final String EVENTS = "/projects/project/plan/events";
    private static final String START =
            """
            {"project":"project","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;

    /** Each issue's state, as the tracker holds it. */
    private final Map<String, String> states = new LinkedHashMap<>();

    private int revision;

    /** Whether the store's next save is read by a background poll before its call notes it. */
    private boolean pollInSave;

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
        projects = new Projects((project, repository, branch) -> store());
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
    }

    /** The store over the test's states, as each start of the planner opens it. */
    private PlanningStore store() {
        return new PlanningStore() {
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
                        projects,
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                // The project's own queue, as the planner's configuration hands it.
                                new BoardController(
                                        projects,
                                        changes,
                                        (project, store) ->
                                                new CallerQueue(
                                                        project, projects.queue(project, store))),
                                new HeldSavesController(projects, changes, projects::held),
                                new PlanController(new PlanService(projects, changes)),
                                new QueryController(projects, new TaskHelds(), QueryRecords.none()))
                        .setControllerAdvice(new Problems(projects))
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
                                        "")));
        return new Board(
                new Revision("board@" + ++revision),
                new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of()),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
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
                        List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")));
    }

    @Test
    void aMoveInTheWindowIsReadSinceTheRevisionBeforeItWithThePersonAsItsMaker() throws Exception {
        // Harm: a move of an issue of the plan leaves no event, so a reader of the plan's events
        // never learns that the plan's work moved, nor who moved it.
        json(call(start()), 200);
        final long before =
                json(call(get("/projects/project/plan")), 200).path("revision").asLong();

        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));

        final JsonNode page = json(call(get(EVENTS + "?since=" + (before + 1))), 200);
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
        projects = new Projects((project, repository, branch) -> store(), first);
        projects.put("project", "https://example.org/p/project.git", null);
        serve();
        json(call(start()), 200);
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
            projects = new Projects((project, repository, branch) -> store(), second);
            projects.put("project", "https://example.org/p/project.git", null);
            serve();
            List<JsonNode> moved = List.of();
            for (int look = 0; look < 100 && moved.isEmpty(); look++) {
                // The start's resume writes what was due on a thread of its own.
                moved = moved(json(call(get(EVENTS + "?since=1")), 200));
                if (moved.isEmpty()) {
                    Thread.sleep(50);
                }
            }
            changes.refresh("project");
            moved = moved(json(call(get(EVENTS + "?since=1")), 200));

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
    void aMoveByATaskAndOneOnTheTrackerByHandEachNameTheirMakerAndReason() throws Exception {
        // Harm: a task's move reads as the person's, a change on the tracker by hand reads as a
        // save of the planner, or a run's own save is told again as the next caller's move, so
        // nobody can tell who moved the plan's work.
        json(call(start("ST1")), 200);
        json(call(start("ST2")), 200);
        final String offer = startedAs(TASK, "ST1");

        saved(call(moves("{\"moves\":[{\"issue\":\"AA3\",\"to\":\"Review\"}]}"), TASK));
        states.put("AA1", "Review");
        board = board();
        changes.refresh("project");

        final List<JsonNode> all = moved(json(call(get(EVENTS + "?since=1")), 200));
        assertThat(all).as("the run's save, the task's move and the hand's").hasSize(3);
        // The task's start saved its run's issues: told once by the run, never again as a move.
        assertThat(all.getFirst().path("maker").path("kind").asString())
                .as("the run's save's maker")
                .isEqualTo("PLANNER");
        assertThat(all.getFirst().path("reason").path("code").asString())
                .as("its reason")
                .isEqualTo("SAVED");
        final List<JsonNode> moved = all.subList(1, 3);
        assertThat(moved.get(0).path("subject").asString()).as("the task's").isEqualTo("AA3");
        assertThat(moved.get(0).path("maker").toString())
                .as("its maker, the task by its role and offer")
                .isEqualTo("{\"kind\":\"TASK\",\"role\":\"author\",\"task\":\"" + offer + "\"}");
        assertThat(moved.get(0).path("reason").path("code").asString())
                .as("its reason")
                .isEqualTo("MOVED");
        assertThat(moved.get(1).path("subject").asString()).as("the hand's").isEqualTo("AA1");
        assertThat(moved.get(1).path("maker").path("kind").asString())
                .as("its maker")
                .isEqualTo("OUTSIDE");
        assertThat(moved.get(1).path("reason").path("code").asString())
                .as("its reason")
                .isEqualTo("MOVED_OUTSIDE");
    }

    @Test
    void manyEventsArePagedUnder60000CharactersWithoutSkippingOne() throws Exception {
        // Harm: a reader that follows next misses an event, or gets a page larger than an agent's
        // tool takes.
        json(call(start("ST1")), 200);
        for (int at = 0; at < 300; at++) {
            final String to = at % 2 == 0 ? "Review" : "Backlog";
            saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"" + to + "\"}]}")));
        }
        final long last = json(call(get("/projects/project/plan")), 200).path("revision").asLong();

        final List<Long> read = new ArrayList<>();
        long since = 1;
        int pages = 0;
        while (true) {
            final MockHttpServletResponse answer = call(get(EVENTS + "?since=" + since));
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
    void aSinceThatNamesNoRevisionIsRefusedAndAProjectWithoutAPlanHasNoEvents() throws Exception {
        // Harm: a typo reads as an empty page, or a project that never planned reads as one that
        // planned nothing.
        assertThat(json(call(get(EVENTS + "?since=1")), 404).path("title").asString())
                .as("no plan")
                .isEqualTo("NoPlan");
        json(call(start("ST1")), 200);
        for (final String since : List.of("0", "-1", "x", "99999999999999999999")) {
            assertThat(json(call(get(EVENTS + "?since=" + since)), 400).path("title").asString())
                    .as("since %s", since)
                    .isEqualTo("InvalidName");
        }
        assertThat(json(call(get(EVENTS)), 400).path("title").asString())
                .as("no since")
                .isEqualTo("InvalidName");
    }

    @Test
    void theViewsAnswerTheSameFiguresAsGetPlanToTheWindowAndToATask() throws Exception {
        // Harm: an agent's question over the plan answers other figures than the plan it reads,
        // or a task sees less or more of the plan than the views over running work allow.
        json(call(start("ST1")), 200);
        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));
        final JsonNode plan = json(call(get("/projects/project/plan?placements=true")), 200);
        final JsonNode events = json(call(get(EVENTS + "?since=1")), 200).path("events");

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
        json(call(start("ST1")), 200);
        pollInSave = true;

        saved(call(moves("{\"moves\":[{\"issue\":\"AA2\",\"to\":\"Review\"}]}")));
        changes.refresh("project");

        final List<JsonNode> all = moved(json(call(get(EVENTS + "?since=1")), 200));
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
        json(call(start("ST1")), 200);
        json(call(start("ST2")), 200);
        final String offer = startedAs(TASK, "ST1");
        final org.fuin.porelo.planner.core.work.Snapshot now = projects.work("project").snapshot();
        final org.fuin.porelo.planner.core.work.Run other =
                java.util.Objects.requireNonNull(now.runs().get("ST2"), "run");
        final org.fuin.porelo.planner.core.work.Offer held =
                java.util.Objects.requireNonNull(now.runs().get("ST1"), "run").offers().getFirst();
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs =
                new LinkedHashMap<>(now.runs());
        runs.put("ST2", withOffers(other, List.of(withId(held, "other-offer", null))));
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
        json(call(start("ST1")), 200);
        final String offer = startedAs(TASK, "ST1");
        final org.fuin.porelo.planner.core.work.Snapshot now = projects.work("project").snapshot();
        final org.fuin.porelo.planner.core.work.Run run =
                java.util.Objects.requireNonNull(now.runs().get("ST1"), "run");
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
            runs.put("ST1", withOffers(run, offers));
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
        json(call(start("ST1")), 200);

        assertThat(makerOf(Caller.WINDOW, null)).as("the maker").isEqualTo(Maker.PERSON);
    }

    @Test
    void aSignedTaskWhoseOfferTheRecordHoldsIsThatTaskByItsRoleAndOffer() throws Exception {
        // Harm: a task's change is told as someone else's, or as no task the plan knows.
        json(call(start("ST1")), 200);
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
        json(call(start("ST1")), 200);
        json(call(start("ST2")), 200);
        startedAs(TASK, "ST1");

        assertThatThrownBy(() -> makerOf(new Caller("task:project:stranger1"), null))
                .as("a task no offer names")
                .isInstanceOf(PlanMakers.Unattributed.class);
        assertThatThrownBy(() -> makerOf(TASK, "ST2"))
                .as("a task whose offer is not in the written story's run")
                .isInstanceOf(PlanMakers.Unattributed.class);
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
                run.pending());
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

    private MockHttpServletRequestBuilder start() {
        return start("ST1");
    }

    private MockHttpServletRequestBuilder start(final String story) {
        return post("/projects/project/stories/" + story + "/work")
                .contentType("application/json")
                .content(
                        START.replace("ST1", story)
                                .replace("\"seen\":\"SEEN\"", "\"seen\":" + Seens.of(board)));
    }

    private static MockHttpServletRequestBuilder query(final String text) {
        return post("/projects/project/query")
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
