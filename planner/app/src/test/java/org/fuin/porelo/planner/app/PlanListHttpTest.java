package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The list of every plan of every project, read over the person's socket. */
class PlanListHttpTest {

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

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String START =
            """
            {"project":"PROJECT","story":"ST1","to":"Building","mode":"AGENT","seen":"SEEN"}
            """;

    private WorkRecord records = new WorkRecord(Map.of(), true);

    /** Porelo's task records the stand-in answers, by project. */
    private final Map<String, List<TaskRecord>> tasks = new HashMap<>();

    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.ready());

    /** Each issue's state, as the store's saves leave it. */
    private final Map<String, String> states =
            new java.util.LinkedHashMap<>(Map.of("AA1", "Backlog", "AA2", "Backlog"));

    /** Each issue's field Plan that holds a text, as the store's saves leave it. */
    private final Map<String, String> marks = new java.util.LinkedHashMap<>();

    /** The installation's reads, as the test counts them. */
    private final java.util.concurrent.atomic.AtomicInteger installationReads =
            new java.util.concurrent.atomic.AtomicInteger();

    /** The board's reads, as the test counts them. */
    private final java.util.concurrent.atomic.AtomicInteger boardReads =
            new java.util.concurrent.atomic.AtomicInteger();

    /** The task records asked of Porelo, as the test counts them. */
    private final java.util.concurrent.atomic.AtomicInteger recordsAsked =
            new java.util.concurrent.atomic.AtomicInteger();

    private int revision;
    private Board board;
    private Projects projects;
    private ChangesRegistry changes;
    private MockMvc mvc;

    /** The plans' changes the work record tells, which the plans' stream follows. */
    private final PlanChanges planChanges = new PlanChanges();

    @BeforeEach
    void serveTwoProjectsThroughTheRealControllers() {
        board = board();
        final PlanningStore store =
                new PlanningStore() {
                    /** The board keeps the field Plan, which a release marks. */
                    @Override
                    public boolean keepsPlanMarks() {
                        return true;
                    }

                    @Override
                    public Board board() {
                        boardReads.incrementAndGet();
                        return board;
                    }

                    @Override
                    public java.util.Optional<Revision> held() {
                        return java.util.Optional.of(board.revision());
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
                        board = PlanListHttpTest.this.board();
                        return board;
                    }
                };
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> RULES),
                        records,
                        new RunnerQueues(),
                        () -> {
                            installationReads.incrementAndGet();
                            return installation.get();
                        });
        projects.put("one", repository("one"), null);
        projects.put("two", repository("two"), null);
        records.onPlanWritten(project -> planChanges.told());
        final PlanListService list =
                new PlanListService(
                        projects,
                        (project, since) -> {
                            recordsAsked.incrementAndGet();
                            return tasks.getOrDefault(project, List.of());
                        });
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                RunOperations.over(projects, changes),
                                new PlanListController(list),
                                new PlanEventsController(
                                        list,
                                        planChanges,
                                        Duration.ofHours(1),
                                        Duration.ofMillis(200)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @Test
    void everyPlanOfTwoProjectsIsListedRunningDraftedAndEndedWithItsFigures() throws Exception {
        // Harm: the person's list of every plan leaves out a plan of one state or of one project,
        // or shows a figure the plan's own record does not give.
        // The running plan is a released draft; its story's run names it, as an order into it does.
        final String running = "running-one";
        final Instant released = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
        final PlanEvent made =
                PlanDrafts.drafted(
                        running,
                        new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                        PlanRules.DEFAULT,
                        Maker.PERSON,
                        null,
                        released);
        commit("one", made);
        commit(
                "one",
                ((PlanDrafts.Started)
                                PlanDrafts.release(
                                        Objects.requireNonNull(
                                                PlanFold.apply(null, made.withRevision(1))),
                                        PlanRules.DEFAULT,
                                        PlanDrafts.Given.of(PlanRules.DEFAULT, released),
                                        board,
                                        projects.host(),
                                        Maker.PERSON,
                                        null,
                                        released,
                                        java.util.Map.of()))
                        .event());
        // The release wrote the plan's mark on its issue before the plan ran.
        marks.put("AA1", projects.host() + "/" + running);
        board = board();
        // The story's run is started as no plan's, then named the released plan's.
        installation.set(Installation.Fact.homeserverMissing());
        json(start("one", "ST1"), 200);
        installation.set(Installation.Fact.ready());
        final WorkRun one = projects.work("one");
        final Run begun = Objects.requireNonNull(one.snapshot().runs().get("ST1"), "the run");
        assertThat(begun.plan()).as("a run of no plan").isNull();
        final String offer = begun.offers().getFirst().id();
        one.report("build-1", new Report(offer, Event.STARTED, "box", "workstation", null));
        one.report(
                "build-1",
                new Report(
                        offer,
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended(
                                Instant.now().toString(),
                                false,
                                "It broke.",
                                "",
                                0,
                                List.of(),
                                null)));
        tasks.put(
                "one",
                List.of(
                        task("build-1", offer, 1_000L),
                        task("build-2", offer, 2_500L),
                        task("other-1", "an-offer-of-no-plan", 900_000L)));
        named("one", "ST1", running);
        final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        commit(
                "one",
                PlanDrafts.drafted(
                        "draft-one",
                        new Scope(
                                List.of(
                                        new Scope.Entry("AA2", "ST2"),
                                        new Scope.Entry("AA1", "ST1"))),
                        PlanRules.DEFAULT,
                        Maker.PERSON,
                        null,
                        now.plusSeconds(1)));
        final Instant started = now.minus(Duration.ofHours(20));
        final Instant ended = now.minus(Duration.ofHours(10));
        final PlanEvent drafted =
                PlanDrafts.drafted(
                        "ended-two",
                        new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                        new PlanRules(12, 300_000_000L),
                        Maker.PERSON,
                        null,
                        started);
        commit(
                "two",
                new PlanEvent(
                        0,
                        started,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.RELEASED,
                        null,
                        "ended-two",
                        drafted.change()));
        commit(
                "two",
                new PlanEvent(
                        0,
                        ended,
                        EventKind.PLAN_ENDED,
                        Maker.PERSON,
                        PlanReasons.ENDED_REVIEWED,
                        null,
                        "ended-two",
                        Map.of()));

        final JsonNode plans = json(read(), 200).path("plans");

        assertThat(plans.valueStream().map(p -> p.path("id").asString()).toList())
                .as("by project, then in the order they started or were drafted")
                .containsExactly(running, "draft-one", "ended-two");

        final JsonNode run1 = plans.get(0);
        assertThat(
                        List.of(
                                run1.path("project").asString(),
                                run1.path("state").asString(),
                                run1.path("stories").get(0).path("story").asString(),
                                run1.path("stories").get(0).path("title").asString()))
                .as("the running plan, its project and its story with its title")
                .containsExactly("one", "RUNNING", "ST1", "Story");
        assertThat(run1.path("issues").asInt()).as("its issues").isEqualTo(1);
        assertThat(run1.path("built").asInt(-1)).as("none built yet").isZero();
        states.put("AA1", "Review");
        board = board();
        assertThat(json(read(), 200).path("plans").get(0).path("built").asInt(-1))
                .as("its issue in review, built")
                .isEqualTo(1);
        states.put("AA1", "Backlog");
        board = board();
        assertThat(run1.path("tokensUsed").asLong())
                .as("its two tasks' tokens, and no other task's")
                .isEqualTo(3_500L);
        assertThat(run1.path("needsYou").asInt()).as("the failed task's issue").isEqualTo(1);
        final PlanService single = new PlanService(projects, changes);
        single.records((project, since) -> tasks.getOrDefault(project, List.of()));
        assertThat(single.plan("one", running, false).tokensUsed())
                .as("the same figure on the plan itself")
                .isEqualTo(3_500L);
        // Harm: the plan's chart shows a task without a gate as whole, or marks its neighbor.
        final PlanFileCodec lines = new PlanFileCodec();
        for (final String group : List.of("ST1:AA1", "ST1:AA9")) {
            final PlanEvent placed =
                    new PlanEvent(
                            0,
                            now,
                            EventKind.PLACED,
                            Maker.PLANNER,
                            PlanReasons.STORY_ORDER,
                            null,
                            group,
                            Map.of(
                                    "lane",
                                    "alpha",
                                    "kind",
                                    "GROUP",
                                    "order",
                                    "1",
                                    "startsNow",
                                    "false",
                                    "start",
                                    now.toString(),
                                    "end",
                                    now.plusSeconds(600).toString()));
            records.open("one", repository("one"), null)
                    .commitPlan(running, revision -> lines.line(placed.withRevision(revision)));
        }
        final TaskHelds helds = new TaskHelds();
        helds.read(
                "one",
                List.of(
                        task("build-1", offer, 1_000L)
                                .withProtection(
                                        new org.fuin.porelo.planner.core.TaskProtection(
                                                true, "gvisor", List.of("gate")))),
                one.started());
        single.protections(helds, new RunlessTasks());
        assertThat(
                        single.plan("one", running, true).placements().stream()
                                .filter(placed -> placed.kind().equals("GROUP"))
                                .filter(placed -> placed.tasks() != null)
                                .flatMap(placed -> placed.tasks().stream())
                                .toList())
                .as("the one task the plan's run started, ended, at its group alone")
                .containsExactly(
                        new org.fuin.porelo.contracts.planner.PlanPlacementTask(
                                "build-1", true, "gvisor", List.of("gate")));
        final List<TaskRecord> under = tasks.get("one");
        tasks.put("one", List.of(task("build-1", offer, 600_000_000L)));
        assertThat(json(read(), 200).path("plans").get(0).path("needsYou").asInt())
                .as("at its usage bound the plan itself asks too")
                .isEqualTo(2);
        tasks.put("one", under);
        assertThat(run1.path("timeUsed").asDouble(-1))
                .as("just started of twelve hours")
                .isBetween(0.0, 0.01);
        assertThat(run1.path("bounds").path("tokens").asLong())
                .as("its usage bound")
                .isEqualTo(600_000_000L);
        assertThat(run1.has("started")).as("when it started").isTrue();
        assertThat(run1.has("ended") || run1.has("endedReason") || run1.has("checks"))
                .as("no end and no checks of a running plan")
                .isFalse();

        final JsonNode draft = plans.get(1);
        assertThat(draft.path("state").asString()).as("the draft").isEqualTo("DRAFT");
        assertThat(draft.path("issues").asInt()).as("its issues").isEqualTo(2);
        assertThat(draft.has("started") || draft.has("timeUsed") || draft.has("tokensUsed"))
                .as("no start, time or tokens of a draft")
                .isFalse();
        assertThat(draft.path("needsYou").asInt(-1))
                .as("the item asking the person is in its scope too")
                .isEqualTo(1);
        final JsonNode held =
                draft.path("checks")
                        .valueStream()
                        .filter(check -> check.path("code").asString().equals("HELD_BY_PLAN"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no check of the running plan"));
        assertThat(held.path("text").asString())
                .as("the running plan holds one of its issues, named with the plan")
                .contains("AA1", running);
        assertThat(
                        draft.path("checks")
                                .valueStream()
                                .map(check -> check.path("text").asString())
                                .toList())
                .as("AA2, in the backlog with an estimate, stands free")
                .noneMatch(text -> text.startsWith("AA2"));

        final JsonNode old = plans.get(2);
        assertThat(
                        List.of(
                                old.path("project").asString(),
                                old.path("state").asString(),
                                old.path("started").asString(),
                                old.path("ended").asString(),
                                old.path("endedReason").path("code").asString()))
                .as("the ended plan of the other project, when and why it ended")
                .containsExactly(
                        "two", "ENDED", started.toString(), ended.toString(), "ENDED_REVIEWED");
        assertThat(old.path("timeUsed").asDouble()).as("ten of twelve hours").isBetween(0.83, 0.84);
        assertThat(old.has("tokensUsed"))
                .as("unknown where the work record holds no run of the plan, never 0")
                .isFalse();
        assertThat(old.path("bounds").path("tokens").asLong())
                .as("its usage bound")
                .isEqualTo(300_000_000L);
    }

    @Test
    void twoRunningPlansOfOneProjectStandSideBySide() throws Exception {
        // Harm: the list shows only the newest running plan of a project, as the old plan route
        // did, and the person loses sight of the other.
        final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        for (final String id : List.of("plan-a", "plan-b")) {
            final Instant at = id.equals("plan-a") ? now.minusSeconds(60) : now;
            final PlanEvent drafted =
                    PlanDrafts.drafted(
                            id,
                            new Scope(
                                    List.of(
                                            new Scope.Entry(
                                                    id.equals("plan-a") ? "AA1" : "AA2",
                                                    id.equals("plan-a") ? "ST1" : "ST2"))),
                            PlanRules.DEFAULT,
                            Maker.PERSON,
                            null,
                            at);
            commit(
                    "one",
                    new PlanEvent(
                            0,
                            at,
                            EventKind.PLAN_STARTED,
                            Maker.PERSON,
                            PlanReasons.RELEASED,
                            null,
                            id,
                            drafted.change()));
        }

        final JsonNode plans = json(read(), 200).path("plans");

        assertThat(
                        plans.valueStream()
                                .map(
                                        p ->
                                                p.path("id").asString()
                                                        + " "
                                                        + p.path("state").asString())
                                .toList())
                .as("both running plans, the older first")
                .containsExactly("plan-a RUNNING", "plan-b RUNNING");
    }

    @Test
    void aDeletedDraftIsLeftOutAlsoAfterAnotherStartWhileAPlanThatRanAndEndedStays(
            @org.junit.jupiter.api.io.TempDir final java.nio.file.Path state) throws Exception {
        // Harm: a draft the person deleted stays listed as an ended plan whose Open leads to none.
        final Map<String, String> kept = Map.of("XDG_STATE_HOME", state.toString());
        projects.forgetAll();
        records = new WorkRecord(kept, false);
        serveTwoProjectsThroughTheRealControllers();
        final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        final Scope scope = new Scope(List.of(new Scope.Entry("AA1", "ST1")));
        commit(
                "one",
                PlanDrafts.drafted(
                        "deleted",
                        new Scope(List.of()),
                        PlanRules.DEFAULT,
                        Maker.PERSON,
                        null,
                        now));
        final PlanEvent drafted =
                PlanDrafts.drafted("ended", scope, PlanRules.DEFAULT, Maker.PERSON, null, now);
        commit(
                "one",
                new PlanEvent(
                        0,
                        now,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.RELEASED,
                        null,
                        "ended",
                        drafted.change()));
        commit(
                "one",
                new PlanEvent(
                        0,
                        now,
                        EventKind.PLAN_ENDED,
                        Maker.PERSON,
                        PlanReasons.ENDED_BY_PERSON,
                        null,
                        "ended",
                        Map.of()));
        assertThat(ids()).as("the draft listed until it is deleted").contains("deleted", "ended");

        projects.work("one").allPlans().stream()
                .filter(each -> each.id().equals("deleted"))
                .findFirst()
                .orElseThrow()
                .deleteDraft(1, "one");

        assertThat(ids()).as("the plan that ran alone").containsExactly("ended");

        projects.forgetAll();
        records.close();
        records = new WorkRecord(kept, false);
        serveTwoProjectsThroughTheRealControllers();

        assertThat(ids()).as("over the same record, started again").containsExactly("ended");
        projects.forgetAll();
        records.close();
    }

    @Test
    void aMissingHomeserverIsRefusedBeforeAnyPlanIsReadAndNamesNoProject() throws Exception {
        // Harm: a computer without the homeserver is shown plans that no write keeps going,
        // or told of a project the read never named; or its plans and task records are read
        // before the refusal.
        commit(
                "one",
                PlanDrafts.drafted(
                        "draft-one",
                        new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                        PlanRules.DEFAULT,
                        Maker.PERSON,
                        null,
                        Instant.now()));
        assertThat(json(read(), 200).path("plans"))
                .as("the draft listed with the homeserver")
                .hasSize(1);
        installation.set(Installation.Fact.homeserverMissing());
        installationReads.set(0);
        boardReads.set(0);
        recordsAsked.set(0);

        final JsonNode refused = json(read(), 403);

        // A plan's read asks the installation again, so one read alone is the refusal's own.
        assertThat(installationReads.get()).as("no plan read").isEqualTo(1);
        assertThat(boardReads.get()).as("no board read").isZero();
        assertThat(recordsAsked.get()).as("no task record asked").isZero();

        assertThat(refused.path("title").asString())
                .as("the refusal")
                .isEqualTo("PlansNeedHomeserver");
        assertThat(refused.path("parameters").has("project")).as("no project named").isFalse();
    }

    @Test
    void aPlanEndedAsBuiltInAProjectNoWindowFollowsIsToldOnThePlansStream() throws Exception {
        // Harm: the Plans page shows a plan as running after it ended as built, until the person
        // opens the page again, for a project no window follows above all.
        final Instant started = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
        startPlan("two", "built-two", started);
        final MockHttpServletResponse events =
                mvc.perform(get("/plans/events").with(PersonCalls.mvc())).andReturn().getResponse();
        PlansStream.within(
                () -> PlansStream.numbers(events).size() == 1, "the first event", events);
        assertThat(changes.followedNames()).as("no window follows a project").isEmpty();

        // As the planner ends a plan whose issues all stand in review: a change of the plan alone.
        commit(
                "two",
                new PlanEvent(
                        0,
                        Instant.now(),
                        EventKind.PLAN_ENDED,
                        Maker.PLANNER,
                        PlanReasons.ENDED_REVIEWED,
                        null,
                        "built-two",
                        Map.of()));

        PlansStream.within(
                () -> PlansStream.numbers(events).size() == 2, "an event after the end", events);
        final List<Long> numbers = PlansStream.numbers(events);
        assertThat(numbers.get(1)).as("the number grows").isGreaterThan(numbers.get(0));
        assertThat(json(read(), 200).path("plans").get(0).path("state").asString())
                .as("the list read again names it ended")
                .isEqualTo("ENDED");
    }

    @Test
    void manyChangesCloseTogetherAreToldAsFewEvents() throws Exception {
        // Harm: a burst of a plan's events makes the page read the list once for each, each read
        // summing Porelo's task records.
        final Instant started = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
        final MockHttpServletResponse events =
                mvc.perform(get("/plans/events").with(PersonCalls.mvc())).andReturn().getResponse();
        PlansStream.within(
                () -> PlansStream.numbers(events).size() == 1, "the first event", events);

        for (int each = 0; each < 10; each++) {
            commit(
                    "one",
                    PlanDrafts.drafted(
                            "draft-" + each,
                            new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                            PlanRules.DEFAULT,
                            Maker.PERSON,
                            null,
                            started));
        }

        PlansStream.within(
                () -> PlansStream.numbers(events).size() >= 2, "an event after the drafts", events);
        Thread.sleep(600);
        // The first event and at most half as many events as changes, however slow the machine.
        assertThat(PlansStream.numbers(events))
                .as("ten changes told by few events")
                .hasSizeBetween(2, 6);
    }

    @Test
    void aPlanGoneOnPastRefusedTasksShowsTheTokensItsStartsAreJudgedBy() throws Exception {
        // Harm: the plan starts tasks again, and the window calls its tokens unknown or past its
        // bound.
        final Instant at = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(600);
        startPlan("one", "refused-one", at);
        final TaskRecord refused =
                new TaskRecord(
                                "box",
                                "deputy-1",
                                "one",
                                null,
                                List.of(),
                                at.plusSeconds(60),
                                null,
                                null,
                                List.of(),
                                PlanTaskKeys.DEPUTY.next("refused-one"))
                        .withTokens(new TaskTokens(0, 3, 3));
        tasks.put("one", List.of(refused));
        final PlanService single = new PlanService(projects, changes);
        single.records((project, since) -> tasks.getOrDefault(project, List.of()));
        assertThat(json(read(), 200).path("plans").get(0).has("tokensUsed"))
                .as("unknown before the bound is set")
                .isFalse();

        commit(
                "one",
                new PlanEvent(
                        0,
                        at.plusSeconds(120),
                        EventKind.INPUT_CHANGED,
                        Maker.PERSON,
                        PlanReasons.INPUTS_SET,
                        null,
                        "refused-one",
                        Map.of("tokens", "2000")));

        final JsonNode plan = json(read(), 200).path("plans").get(0);
        assertThat(plan.path("needsYou").asInt(-1)).as("nothing asks the person").isZero();
        assertThat(plan.path("tokensUsed").asLong(-1)).as("in the list").isZero();
        assertThat(single.plan("one", "refused-one", false).tokensUsed())
                .as("on the plan itself")
                .isZero();
    }

    @Test
    void thePlansStreamIsRefusedAsTheListIsBeforeItStarts() throws Exception {
        // Harm: a computer without the homeserver gets a stream the window reads as working, or a
        // refusal inside a stream that is no problem+json.
        installation.set(Installation.Fact.homeserverMissing());
        final MockHttpServletResponse missing =
                mvc.perform(get("/plans/events").with(PersonCalls.mvc())).andReturn().getResponse();
        assertThat(json(missing, 403).path("title").asString())
                .as("refused as the list is")
                .isEqualTo("PlansNeedHomeserver");
        assertThat(missing.getContentType())
                .as("a problem, not a stream")
                .isEqualTo("application/problem+json");

        installation.set(Installation.Fact.unreadable("a test"));
        final MockHttpServletResponse unreadable =
                mvc.perform(get("/plans/events").with(PersonCalls.mvc())).andReturn().getResponse();
        assertThat(json(unreadable, 503).path("title").asString())
                .as("refused while the installation cannot be read")
                .isEqualTo("InstallationUnreadable");
    }

    /** Drafts and releases a plan of the project at a time, as two plan writes do. */
    private void startPlan(final String project, final String id, final Instant at) {
        final PlanEvent drafted =
                PlanDrafts.drafted(
                        id,
                        new Scope(List.of(new Scope.Entry("AA2", "ST2"))),
                        PlanRules.DEFAULT,
                        Maker.PERSON,
                        null,
                        at);
        commit(project, drafted);
        commit(
                project,
                new PlanEvent(
                        0,
                        at,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.RELEASED,
                        null,
                        id,
                        drafted.change()));
    }

    /** Commits one event to a project's plan journal, as a plan write does. */
    private void commit(final String project, final PlanEvent event) {
        final PlanFileCodec codec = new PlanFileCodec();
        records.open(project, repository(project), null)
                .commitPlan(event.subject(), revision -> codec.line(event.withRevision(revision)));
    }

    /** Names a story's run the plan's in the work record, as an order into that plan leaves it. */
    private void named(final String project, final String story, final String plan) {
        records.open(project, repository(project), null)
                .locked(
                        session -> {
                            final Snapshot read = session.read();
                            final Run r = Objects.requireNonNull(read.runs().get(story), "run");
                            final Map<String, Run> runs = new HashMap<>(read.runs());
                            runs.remove(story);
                            runs.put(
                                    story + "@" + plan,
                                    new Run(
                                            r.id(),
                                            plan,
                                            r.story(),
                                            r.to(),
                                            r.mode(),
                                            r.comment(),
                                            r.coordinator(),
                                            r.readingRounds(),
                                            r.issueReadingRounds(),
                                            r.repositories(),
                                            r.since(),
                                            r.offers(),
                                            r.issues(),
                                            r.stopped(),
                                            r.halted(),
                                            r.pending(),
                                            r.places(),
                                            r.placeOffers(),
                                            r.heldBack()));
                            session.write(read.withRuns(read.generation() + 1, runs));
                            return null;
                        });
    }

    private static String repository(final String project) {
        return "https://example.org/p/" + project + ".git";
    }

    private static TaskRecord task(final String task, final String offer, final long tokens) {
        return new TaskRecord(
                        task,
                        task,
                        "one",
                        null,
                        List.of("AA1"),
                        Instant.now(),
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        offer)
                .withTokens(new TaskTokens(tokens, 1, 0));
    }

    private MockHttpServletResponse read() throws Exception {
        return mvc.perform(get("/plans").with(PersonCalls.mvc())).andReturn().getResponse();
    }

    /** The ids of the plans listed, in their order. */
    private List<String> ids() throws Exception {
        return json(read(), 200)
                .path("plans")
                .valueStream()
                .map(plan -> plan.path("id").asString())
                .toList();
    }

    private MockHttpServletResponse start(final String project, final String story)
            throws Exception {
        return mvc.perform(
                        post("/projects/" + project + "/stories/" + story + "/work")
                                .contentType("application/json")
                                .content(
                                        START.replace("PROJECT", project)
                                                .replace("ST1", story)
                                                .replace(
                                                        "\"seen\":\"SEEN\"",
                                                        "\"seen\":" + Seens.of(board)))
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus())
                .as("HTTP status with body %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /** Two stories of one issue each, in their states, worked in one repository. */
    private Board board() {
        return new Board(
                new Revision("board@" + ++revision),
                new Workflow(
                                List.of("Backlog", "Building", "Review", "Merging"),
                                List.of(),
                                List.of(),
                                List.of("Building", "Review"))
                        .marked(List.of("Building"), "Review"),
                List.of(story("ST1", "Story", "AA1"), story("ST2", "Other", "AA2")),
                List.of(issue("AA1", "Parent", 60.0), issue("AA2", "Other", 30.0)),
                ProjectRepository.named(List.of("project", "alpha")));
    }

    private static Story story(final String id, final String title, final String issue) {
        return new Story(id, title, "Backlog", "High", null, List.of(issue), "Description", null);
    }

    private Issue issue(final String id, final String title, final double estimate) {
        return new Issue(
                        id,
                        "alpha",
                        title,
                        states.get(id),
                        null,
                        List.of(),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        estimate,
                        null)
                .withPlan(marks.get(id));
    }
}
