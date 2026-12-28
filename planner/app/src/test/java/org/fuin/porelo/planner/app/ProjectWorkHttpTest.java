package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The running work of a project, read in one answer over two stories at work. */
class ProjectWorkHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Store store;
    private Projects projects;
    private WorkRecord records;
    private ChangesRegistry changes;
    private WorkService service;
    private final Map<String, Integer> stocked = new java.util.HashMap<>();
    private final List<String> read = java.util.Collections.synchronizedList(new ArrayList<>());
    private MockMvc mvc;
    private MockMvc listing;
    private PlannedProjects planned;
    private ProjectRule rule;

    @BeforeEach
    void serveTwoStoriesOverAFakeStore() {
        store = new Store();
        records = new WorkRecord(Map.of(), true);
        projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work), records);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        org.fuin.porelo.planner.core.RunStops.unavailable(),
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                read.add(purpose);
                                final Integer keys = stocked.get(purpose);
                                return keys == null
                                        ? new StockLeft.NotReadable()
                                        : new StockLeft.Count(keys);
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                return new EndStock.Done();
                            }
                        });
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT),
                                        new BoardItemReads(projects.tracker())),
                                new StoryWorkController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT),
                                        service),
                                new EventsController(service, Duration.ofSeconds(30)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
        planned =
                new PlannedProjects(
                        projects, changes, Duration.ofMillis(20), Duration.ofSeconds(1));
        rule = new ProjectRule(planned);
        listing =
                MockMvcBuilders.standaloneSetup(
                                new ProjectsController(
                                        rule, planned, service, projects.tracker()::held, null))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @AfterEach
    void close() {
        planned.stop();
        changes.close();
        projects.forgetAll();
    }

    // Harm: the window shows one story's run only, so a person misses a task at work in another.
    @Test
    void twoStoriesAtWorkAreBothReadWithTheirTasksInOneAnswer() throws Exception {
        final String first = order("ST1");
        final String second = order("ST2");
        service.taskEvent("project", "build-1", started(first));
        service.taskEvent("project", "build-2", started(second));

        final JsonNode answer = read();

        final List<String> stories = new ArrayList<>();
        answer.path("runs").forEach(run -> stories.add(run.path("story").asString()));
        assertThat(stories).as("both runs").containsExactlyInAnyOrder("ST1", "ST2");
        final JsonNode run = run(answer, "ST2");
        assertThat(run.path("tasks")).as("the run's one task").hasSize(1);
        final JsonNode task = run.path("tasks").get(0);
        assertThat(task.path("key").asString())
                .as("the key the offer was started by")
                .isEqualTo(second);
        assertThat(task.path("task").asString())
                .as("Porelo's name of the task")
                .isEqualTo("build-2");
        assertThat(task.path("issues").get(0).asString()).as("its issue").isEqualTo("BB1");
        assertThat(task.path("state").asString()).as("its working state").isEqualTo("Building");
        assertThat(answer.path("needsYou")).as("nothing asks the person").isEmpty();
    }

    // Harm: the window offers a start the stock cannot serve, or hides one still to start.
    @Test
    void eachRunsKeysWantedFallWithEachStart() throws Exception {
        final String first = order("ST1");
        final String second = order("ST2");
        final JsonNode before = read();
        assertThat(wanted(before, "ST1")).as("the first group not started").isEqualTo(1);
        assertThat(wanted(before, "ST2")).as("the second group not started").isEqualTo(1);
        assertThat(read()).as("a second read with nothing changed").isEqualTo(before);

        service.taskEvent("project", "build-1", started(first));
        assertThat(wanted(read(), "ST1")).as("the first group started").isZero();
        assertThat(wanted(read(), "ST2")).as("the second still waits").isEqualTo(1);

        service.taskEvent("project", "build-2", started(second));
        assertThat(wanted(read(), "ST2")).as("every group started").isZero();
    }

    // Harm: the window shows a plan as short of keys, or as fine, from a number nobody read.
    @Test
    void eachRunNamesItsIdAndTheKeysLeftOfItsStockAbsentWhereNoneWasRead() throws Exception {
        order("ST1");
        final String run = projects.work("project").snapshot().runs().get("ST1").id();

        final JsonNode unread = run(read(), "ST1");
        assertThat(unread.path("run").asString())
                .as("the id the stock's purpose names")
                .isEqualTo(run);
        assertThat(unread.has("keysLeft")).as("a stock Porelo did not answer").isFalse();

        stocked.put("planner/" + run, 0);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1))
                .as("an empty stock is none, not absent")
                .isZero();
        stocked.put("planner/" + run, 3);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1)).as("the keys left").isEqualTo(3);
        stocked.put("planner/other", 9);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1))
                .as("another purpose's keys are never this plan's")
                .isEqualTo(3);
    }

    // Harm: the block certifies keys for tasks the planner never starts from the plan's stock, and
    // shows the plan as waiting for them for as long as the run lives.
    @Test
    void aRunWorkedWithThePersonWantsNoKeyFromThePlansStock() throws Exception {
        order("ST1", "AGENT");

        assertThat(wantedOrNone(read(), "ST1"))
                .as("a task the person works with is started from a press, not from the plan")
                .isZero();
    }

    // Harm: as above, for a task whose role may start others, which the person starts.
    @Test
    void aRunWhoseRoleMayStartOthersWantsNoKeyFromThePlansStock() throws Exception {
        store.build(
                new org.fuin.porelo.planner.core.Role(
                        "lead",
                        org.fuin.porelo.planner.core.Role.End.PUSHES_WORK,
                        org.fuin.porelo.planner.core.Role.Workspace.OWN,
                        false,
                        true,
                        List.of(
                                org.fuin.porelo.planner.core.Role.Right.PUSH,
                                org.fuin.porelo.planner.core.Role.Right.START)));
        order("ST1");

        assertThat(wantedOrNone(read(), "ST1"))
                .as("the planner starts nothing for a role that starts or stops others")
                .isZero();
    }

    // Harm: as above, for an offer Porelo refused, which the planner never asks for again.
    @Test
    void anOfferPoreloRefusedWantsNoKeyAnyMore() throws Exception {
        final String offer = order("ST1");
        assertThat(wanted(read(), "ST1")).as("before the refusal").isEqualTo(1);

        service.taskEvent(
                "project",
                "build-1",
                Report.refused(
                        offer,
                        "workstation",
                        new org.fuin.porelo.planner.core.work.StartRefusal(
                                "AgentRefused", Map.of(), "no such agent")));

        assertThat(wantedOrNone(read(), "ST1"))
                .as("the refused offer waits for the person, and draws no key")
                .isZero();
    }

    // Harm: opening the project list waits on Porelo once for each run of each project.
    @Test
    void theProjectListAsksPoreloForNoKeyStock() throws Exception {
        open();
        order("ST1");
        order("ST2");

        rows();

        assertThat(read).as("a count of what asks the person needs no stock").isEmpty();
    }

    // Harm: a task that failed vanishes from the board while the person is still asked about it.
    @Test
    void anEndedTaskIsNamedWhileAnItemNamesItAndTheReasonIsTheBoards() throws Exception {
        final String first = order("ST1");
        service.taskEvent("project", "build-1", started(first));
        service.taskEvent(
                "project",
                "build-1",
                new Report(
                        first,
                        Event.ENDED,
                        "box-" + first,
                        "workstation",
                        new Ended(
                                Instant.EPOCH.toString(),
                                false,
                                "It broke.",
                                "",
                                0,
                                List.of(),
                                null)));

        final JsonNode answer = read();

        assertThat(answer.path("needsYou")).as("one item").hasSize(1);
        final JsonNode item = answer.path("needsYou").get(0);
        assertThat(List.of(item.path("issue").asString(), item.path("story").asString()))
                .as("the item names its issue and story")
                .containsExactly("AA1", "ST1");
        assertThat(item.path("reason").asString()).as("the board's reason").isEqualTo("FAILED");
        final JsonNode task = run(answer, "ST1").path("tasks").get(0);
        assertThat(task.path("key").asString())
                .as("the ended task is still named")
                .isEqualTo(first);
    }

    // Harm: the person's switcher shows a count that reads 0 whatever asks them.
    @Test
    void theProjectListCountsTheItemsAskingThePersonAsTheyArise() throws Exception {
        open();
        assertThat(rows().get(0).path("needsYou").asInt(-1))
                .as("nothing asks the person yet")
                .isZero();

        final String first = order("ST1");
        service.taskEvent("project", "build-1", started(first));
        service.taskEvent("project", "build-1", ended(first));
        assertThat(rows().get(0).path("needsYou").asInt(-1))
                .as("the failed task's issue asks the person")
                .isEqualTo(1);
    }

    // Harm: a row with a made-up host or count, which the window would show as true.
    @Test
    void theProjectListLeavesOutWhatDoesNotApplyToARowAndTakesAnETag() throws Exception {
        rule.apply(
                List.of(
                        new PoreloProject(
                                "far", new Host.Named("box"), false, "https://example.org/far.git"),
                        new PoreloProject(
                                "later", new Host.Unknown(), false, "https://example.org/l.git")));

        final var response =
                listing.perform(get("/projects").with(PersonCalls.mvc())).andReturn().getResponse();
        final JsonNode rows = JSON.readTree(response.getContentAsString());

        assertThat(rows.get(0).path("host").asString()).as("the host elsewhere").isEqualTo("box");
        assertThat(rows.get(0).has("needsYou")).as("no count elsewhere").isFalse();
        assertThat(rows.get(1).path("state").asString()).as("not said yet").isEqualTo("unknown");
        assertThat(rows.get(1).has("host")).as("no host made up").isFalse();
        assertThat(rows.get(1).has("needsYou")).as("no count when unknown").isFalse();
        final String tag = response.getHeader("ETag");
        assertThat(tag).as("the entity tag").isNotBlank();

        final var again =
                listing.perform(
                                get("/projects")
                                        .header("If-None-Match", tag)
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(again.getStatus()).as("the list unchanged").isEqualTo(304);
        assertThat(again.getContentAsString()).as("no body on a 304").isEmpty();

        rule.apply(
                List.of(
                        new PoreloProject(
                                "far",
                                new Host.Named("other"),
                                false,
                                "https://example.org/far.git"),
                        new PoreloProject(
                                "later", new Host.Unknown(), false, "https://example.org/l.git")));
        final var changed =
                listing.perform(
                                get("/projects")
                                        .header("If-None-Match", tag)
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(changed.getStatus()).as("the list changed, so it is sent").isEqualTo(200);
        assertThat(changed.getHeader("ETag")).as("a new tag").isNotEqualTo(tag);
    }

    // Harm: the list of projects waits on, or fails with, a board it does not need, though the
    // count comes from the work record alone.
    @Test
    void anOpenProjectWhoseBoardCannotBeReadIsStillCountedFromItsWorkRecord() throws Exception {
        rule.apply(
                List.of(
                        new PoreloProject(
                                "project",
                                new Host.None(),
                                true,
                                "https://example.org/store.git")));
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (planned.state("project").orElse(null) != PlannedProjects.State.OPEN) {
            assertThat(System.nanoTime()).as("the open within 10 s").isLessThan(deadline);
            Thread.sleep(5);
        }

        store.unreadable = true;
        final JsonNode row = rows().get(0);

        assertThat(row.path("state").asString()).as("still open").isEqualTo("open");
        assertThat(row.path("needsYou").isNumber()).as("counted from the work record").isTrue();
        assertThat(row.path("needsYou").asInt()).as("nothing raised in the record").isZero();
    }

    // Harm: a story's Start waits for a plan's lane or limit, so the second Start starts nothing
    // though no plan was ever released for it. A Start on a story makes no plan and joins none.
    @Test
    void aSecondStoryOfOneRepositoryOrderedWhileTheFirstRunsStartsAtOnceFreeOfEveryPlan()
            throws Exception {
        final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        try (OfferStarter starter =
                starter(
                        offer -> {
                            asked.add(offer.callerKey());
                            return new PoreloStarts.Outcome.Started("box-" + asked.size());
                        },
                        StartsHolds.Held.None::new)) {
            final JsonNode first = post("ST1");
            assertThat(first.path("tasks")).as("the first story's task starts").hasSize(1);
            final String running =
                    projects.work("project").snapshot().runs().get("ST1").offers().getFirst().id();
            service.taskEvent("project", "build-1", started(running));

            final JsonNode second = post("ST2");

            assertThat(second.path("tasks")).as("the second story's task, to start now").hasSize(1);
            assertThat(second.path("held")).as("nothing held back").isEmpty();
            final String waiting =
                    projects.work("project").snapshot().runs().get("ST2").offers().getFirst().id();
            eventually("the second story's start", () -> asked.contains(waiting));
            assertThat(asked)
                    .as("each story's offer started once, the first one's still running")
                    .containsExactly(running, waiting);
            assertThat(run(read(), "ST2").path("held"))
                    .as("the board shows nothing held")
                    .isEmpty();
            assertThat(projects.work("project").snapshot().runs().values())
                    .as("each Start's run belongs to no plan")
                    .allSatisfy(run -> assertThat(run.plan()).as("its plan").isNull());
            assertThat(projects.work("project").allPlans()).as("no plan made").isEmpty();
        }
    }

    // Harm: the window shows a story's work without the plan's groups, so the person cannot see
    // which lane a group runs in or who works in it. Each story is released into a plan of its
    // own, so the second story's group waits for no lane of the first story's plan; why a group
    // waits within its own plan is checked by the core's PlanStartsTest and PlanScheduleTest.
    @Test
    void aStorysWorkNamesEachGroupItsPlanPlacesWithItsLaneAndSubAgents() throws Exception {
        final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        try (OfferStarter starter =
                starter(
                        offer -> {
                            asked.add(offer.callerKey());
                            return new PoreloStarts.Outcome.Started("box-" + asked.size());
                        },
                        StartsHolds.Held.None::new)) {
            release(starter, "ST1");
            final String running =
                    projects.work("project")
                            .snapshot()
                            .runs()
                            .get("ST1@plan-st1")
                            .offers()
                            .getFirst()
                            .id();
            // The starter's pass starts it and saves that apart from the release; the report
            // comes once that save has settled, as Porelo's report follows its start.
            eventually(
                    "the first story's start saved",
                    () ->
                            asked.contains(running)
                                    && projects.work("project")
                                                    .snapshot()
                                                    .runs()
                                                    .get("ST1@plan-st1")
                                                    .pending()
                                            == null);
            service.taskEvent("project", "build-1", started(running));
            release(starter, "ST2");

            final List<String> chosen =
                    projects
                            .work("project")
                            .snapshot()
                            .runs()
                            .get("ST2@plan-st2")
                            .repositories()
                            .stream()
                            .filter(repository -> repository.repository().equals("alpha"))
                            .flatMap(repository -> repository.subAgents().stream())
                            .map(org.fuin.porelo.planner.core.WorkProposal.Assignment::name)
                            .toList();
            final JsonNode told = got("/projects/project/work").path("stories").get(1);
            assertThat(told.path("story").asString()).as("the second run's story").isEqualTo("ST2");
            for (final JsonNode work :
                    List.of(
                            got("/projects/project/stories/ST2/work").path("work"),
                            told.path("work"))) {
                final JsonNode groups = work.path("groups");
                assertThat(groups).as("one group of the story in %s", work).hasSize(1);
                final JsonNode group = groups.get(0);
                assertThat(group.path("group").asString())
                        .as("the plan's group")
                        .isEqualTo("ST2:BB1");
                assertThat(group.path("lane").asString()).as("its lane").isEqualTo("alpha");
                assertThat(JSON.convertValue(group.path("subAgents"), List.class))
                        .as("the sub-agents the order chose for it, in its order")
                        .isEqualTo(chosen);
                assertThat(group.path("reason").asString())
                        .as("no wait for the lane of another plan")
                        .isNotEqualTo("LANE_BUSY");
            }
            assertThat(got("/projects/project/stories/ST2").path("story").has("work"))
                    .as("the story itself carries its run")
                    .isFalse();
            final JsonNode first = got("/projects/project/stories/ST1/work").path("work");
            assertThat(first.path("groups").get(0).path("group").asString())
                    .as("the first story's group")
                    .isEqualTo("ST1:AA1");
            assertThat(first.path("groups").get(0).has("reason"))
                    .as("at work, so it waits for nothing")
                    .isFalse();
        }
    }

    private JsonNode got(final String path) throws Exception {
        final var response =
                mvc.perform(get(path).with(PersonCalls.mvc())).andReturn().getResponse();
        assertThat(response.getStatus())
                .as("the read of %s: %s", path, response.getContentAsString())
                .isEqualTo(200);
        return JSON.readTree(response.getContentAsString());
    }

    // Harm: a reason a stopped planner left in the plan's log is never ended, so the plan reads
    // as held for good.
    @Test
    void aPlannerStartedAnewEndsTheHoldItsPlanStillNamesOnceTheHoldIsGone() throws Exception {
        final var passes = new java.util.concurrent.CompletableFuture<Thread>();
        final StartsHolds standing = held();
        try (OfferStarter first =
                starter(
                        offer -> new PoreloStarts.Outcome.NoAnswer(),
                        () -> {
                            passes.complete(Thread.currentThread());
                            return standing.read();
                        })) {
            release(first, "ST1");
            eventually("the plan held", () -> held(plan()));
        }
        // A pass under way at the close still ends, and would write its old reason again.
        assertThat(
                        passes.get(10, java.util.concurrent.TimeUnit.SECONDS)
                                .join(Duration.ofSeconds(10)))
                .as("the stopped planner's passes ended within 10 s")
                .isTrue();
        try (OfferStarter again =
                starter(offer -> new PoreloStarts.Outcome.NoAnswer(), StartsHolds.Held.None::new)) {
            again.changed("project");
            eventually("the plan no longer held", () -> !held(plan()));
        }
        assertThat(
                        plans().kept().stream()
                                .map(org.fuin.porelo.planner.core.plan.PlanEvent::kind)
                                .filter(
                                        kind ->
                                                kind
                                                        == org.fuin.porelo.planner.core.plan
                                                                .EventKind.PLAN_RESUMED)
                                .count())
                .as("one resumed event")
                .isEqualTo(1);
    }

    // Harm: a plan that starts after another ended under a hold never names that hold.
    @Test
    void aNewPlanAfterOneThatEndedNamesTheHoldThatStillStands() throws Exception {
        try (OfferStarter starter = starter(offer -> new PoreloStarts.Outcome.NoAnswer(), held())) {
            release(starter, "ST1");
            eventually("the first plan held", () -> held(plan()));
            final org.fuin.porelo.planner.core.plan.Plan first =
                    Objects.requireNonNull(plan(), "the first plan");
            plans().end(first.revision(), "project");

            release(starter, "ST2");

            eventually(
                    "a new plan, held",
                    () -> {
                        final org.fuin.porelo.planner.core.plan.@Nullable Plan now = plan();
                        return now != null && !now.id().equals(first.id()) && held(now);
                    });
        }
    }

    /** The plan the plan paths answer, the newest running one; read anew at each call. */
    private Plans plans() {
        return Objects.requireNonNull(projects.work("project").plans(), "plans");
    }

    /** The plan the plan paths answer, or null while the project has none yet. */
    private org.fuin.porelo.planner.core.plan.@Nullable Plan plan() {
        final @Nullable Plans plans = projects.work("project").plans();
        return plans == null ? null : plans.plan();
    }

    /** Whether a plan is read and held. */
    private static boolean held(final org.fuin.porelo.planner.core.plan.@Nullable Plan plan) {
        return plan != null && !plan.held().isEmpty();
    }

    private static StartsHolds held() {
        return () ->
                new StartsHolds.Held.Standing(
                        List.of(new StartsHolds.Hold("emergency", "e1", null, "person:cli")));
    }

    private static void eventually(final String what, final java.util.function.BooleanSupplier held)
            throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!held.getAsBoolean()) {
            assertThat(System.nanoTime()).as("%s within 10 s", what).isLessThan(deadline);
            Thread.sleep(5);
        }
    }

    private static Report finished(final String offer) {
        return new Report(
                offer,
                Event.ENDED,
                "box-" + offer,
                "workstation",
                new Ended(Instant.EPOCH.toString(), true, "Built.", "", 0, List.of(), null));
    }

    // Harm: a hold of the account's starts keeps the plan still and the board says nothing.
    @Test
    void aHoldOfTheAccountsStartsIsNamedOnTheBoardAsWhyThePlanStartsNothing() throws Exception {
        try (OfferStarter starter =
                starter(
                        offer -> new PoreloStarts.Outcome.NoAnswer(),
                        () ->
                                new StartsHolds.Held.Standing(
                                        List.of(
                                                new StartsHolds.Hold("restart", "r1", null, null),
                                                new StartsHolds.Hold(
                                                        "emergency",
                                                        "e1",
                                                        Instant.parse("2026-01-01T09:00:00Z"),
                                                        "person:cli"))))) {
            release(starter, "ST1");
            eventually("the plan held", this::oneReasonShown);

            final JsonNode answer = read();

            assertThat(answer.path("planHeld")).as("one reason").hasSize(1);
            final JsonNode reason = answer.path("planHeld").get(0);
            assertThat(reason.path("code").asString())
                    .as("the account's starts are held")
                    .isEqualTo("STARTS_HELD");
            assertThat(reason.path("holds")).as("Porelo's restart and the stop").hasSize(2);
            assertThat(reason.path("holds"))
                    .as("each by its kind, and lifted by the person")
                    .extracting(
                            hold -> hold.path("kind").asString(),
                            hold -> hold.path("liftable").asBoolean())
                    .containsExactly(tuple("restart", true), tuple("emergency", true));
            assertThat(answer.path("placedAt").asString())
                    .as("the placements' read is timed")
                    .isNotEmpty();
        }
    }

    // Harm: a plan starts tasks before the planner read what Porelo already runs for it, so a
    // lane taken by a task it does not know yet gets a second one.
    @Test
    void aPlanWhoseTaskRecordsAreNotReadYetStartsNothingAndSaysSoThenStartsOnceRead()
            throws Exception {
        final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicBoolean read =
                new java.util.concurrent.atomic.AtomicBoolean();
        try (OfferStarter starter =
                starter(
                        offer -> {
                            asked.add(offer.callerKey());
                            return new PoreloStarts.Outcome.Started("box-1");
                        },
                        StartsHolds.Held.None::new,
                        read::get)) {
            release(starter, "ST1");
            eventually("the plan held", this::oneReasonShown);

            assertThat(asked).as("nothing starts before the records are read").isEmpty();
            final JsonNode reasons = read().path("planHeld");
            assertThat(reasons).as("one reason").hasSize(1);
            assertThat(reasons.get(0).path("code").asString())
                    .as("the records are not read yet")
                    .isEqualTo("RECORDS_UNREAD");

            read.set(true);
            final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (asked.isEmpty()) {
                assertThat(System.nanoTime()).as("the start within 10 s").isLessThan(deadline);
                Thread.sleep(5);
            }
            assertThat(asked).as("once read, the plan goes on by itself").hasSize(1);
            assertThat(read().has("planHeld")).as("and names no reason").isFalse();
        }
    }

    // Harm: a plan spends past what the person allowed it, unseen; or it stops the project's other
    // plan; or it stays still after the person raised its bound.
    @Test
    void aPlanPastItsUsageBoundAsksThePersonWithBoundAndSumWhileAnotherPlanStarts()
            throws Exception {
        final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        // One task of the first plan used more than the plan's bound of 600,000,000 tokens.
        final java.util.concurrent.atomic.AtomicReference<List<TaskRecord>> used =
                new java.util.concurrent.atomic.AtomicReference<>(List.of());
        try (OfferStarter starter =
                starter(
                        offer -> {
                            asked.add(offer.callerKey());
                            return new PoreloStarts.Outcome.Started("box-1");
                        },
                        StartsHolds.Held.None::new,
                        () -> !used.get().isEmpty(),
                        (project, since) -> answered(used.get()))) {
            release(starter, "ST1");
            final String first = offerOf("ST1");
            used.set(List.of(record(first).withTokens(new TaskTokens(700_000_000L, 1, 0))));
            release(starter, "ST2");
            final String second = offerOf("ST2");
            eventually("the other plan's start", () -> asked.contains(second));

            final JsonNode answer = read();
            assertThat(asked).as("nothing of the plan past its bound").doesNotContain(first);
            assertThat(answer.path("plansOverBound")).as("one item").hasSize(1);
            final JsonNode item = answer.path("plansOverBound").get(0);
            assertThat(item.path("plan").asString()).isEqualTo("plan-st1");
            assertThat(item.path("reached")).hasSize(1);
            assertThat(item.path("reached").get(0).path("bound").asLong()).isEqualTo(600_000_000L);
            assertThat(item.path("reached").get(0).path("used").asLong()).isEqualTo(700_000_000L);
            assertThat(answer.has("planHeld")).as("no reason of every plan").isFalse();
            assertThat(service.itemsAskingPerson("project"))
                    .as("counted among what asks the person")
                    .isEqualTo(answer.path("needsYou").size() + 1);

            final Plans plans = Objects.requireNonNull(projects.work("project").plans("plan-st1"));
            eventually("the reason in the plan", () -> held(plans.plan()));
            plans.setInputs(
                    Objects.requireNonNull(plans.plan()).revision(),
                    new org.fuin.porelo.planner.core.plan.InputsChange(
                            null, null, null, null, 800_000_000L, null, null),
                    "project");
            starter.changed("project");

            eventually("the start under the raised bound", () -> asked.contains(first));
            eventually("the reason gone from the plan", () -> !held(plans.plan()));
            assertThat(read().has("plansOverBound")).as("and nobody is asked").isFalse();
        }
    }

    // Harm: a plan stopped at its bound whose issue also waits for a key is two items, and the
    // person is asked twice for one plan.
    @Test
    void aPlanPastItsBoundWhoseIssueWaitsForAKeyAsksOnce() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<List<TaskRecord>> used =
                new java.util.concurrent.atomic.AtomicReference<>(List.of());
        try (OfferStarter starter =
                starter(
                        offer -> new PoreloStarts.Outcome.Started("box-1"),
                        StartsHolds.Held.None::new,
                        () -> !used.get().isEmpty(),
                        (project, since) -> answered(used.get()))) {
            release(starter, "ST1");
            final String first = offerOf("ST1");
            used.set(List.of(record(first).withTokens(new TaskTokens(700_000_000L, 1, 0))));
            starter.changed("project");
            eventually("the item", () -> overBound().size() == 1);
            final org.fuin.porelo.planner.core.WorkRun work = projects.work("project");
            work.keyMissing(
                    org.fuin.porelo.planner.core.work.RunKeys.of(work.work("ST1")),
                    first,
                    org.fuin.porelo.planner.core.WorkRun.NO_CERTIFIED_KEY);

            final JsonNode answer = read();
            assertThat(service.itemsAskingPerson("project"))
                    .as("the plan asks once")
                    .isEqualTo(answer.path("needsYou").size() + 1);
            assertThat(
                            new PlanListService(projects, (project, since) -> used.get())
                                    .list().plans().stream()
                                            .filter(each -> each.id().equals("plan-st1"))
                                            .findFirst()
                                            .orElseThrow()
                                            .needsYou())
                    .as("the plan list counts it once")
                    .isEqualTo(1);
        }
    }

    // Harm: a plan spends on while Porelo does not say how much its tasks used.
    @Test
    void aPlanWhoseUsagePoreloDoesNotAnswerStartsNothingAndItsItemNamesNoSum() throws Exception {
        final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        try (OfferStarter starter =
                starter(
                        offer -> {
                            asked.add(offer.callerKey());
                            return new PoreloStarts.Outcome.Started("box-1");
                        },
                        StartsHolds.Held.None::new,
                        () -> true,
                        (project, since) -> {
                            throw new TaskRecords.Unanswered("no answer");
                        })) {
            release(starter, "ST1");
            eventually("the item", () -> overBound().size() == 1);

            assertThat(asked).isEmpty();
            assertThat(overBound().get(0).path("reached").get(0).has("used"))
                    .as("no sum is named, never 0")
                    .isFalse();
        }
    }

    private JsonNode overBound() {
        try {
            return read().path("plansOverBound");
        } catch (final Exception unread) {
            throw new IllegalStateException(unread);
        }
    }

    /** The first offer of a story's run. */
    private String offerOf(final String story) {
        return Objects.requireNonNull(projects.work("project").work(story), "the run")
                .offers()
                .getFirst()
                .id();
    }

    private static TaskRecord record(final String offer) {
        return new TaskRecord(
                "box-" + offer,
                "box-" + offer,
                "project",
                null,
                List.of(),
                Instant.now(),
                null,
                null,
                List.of(),
                null,
                null,
                null,
                offer);
    }

    /** The records once the test gave some; before, no answer, as Porelo's read has none then. */
    private static List<TaskRecord> answered(final List<TaskRecord> records) {
        if (records.isEmpty()) {
            throw new TaskRecords.Unanswered("no answer yet");
        }
        return records;
    }

    /** A starter over the project's runs with the Start and holds given, handed the orders. */
    private OfferStarter starter(final PoreloStarts starts, final StartsHolds holds) {
        return starter(starts, holds, () -> true);
    }

    /** As above, with the planner's read of Porelo's task records as the test gives it. */
    private OfferStarter starter(
            final PoreloStarts starts,
            final StartsHolds holds,
            final java.util.function.BooleanSupplier recordsRead) {
        return starter(starts, holds, recordsRead, (project, since) -> List.of());
    }

    /** As above, with Porelo's task records as the test gives them. */
    private OfferStarter starter(
            final PoreloStarts starts,
            final StartsHolds holds,
            final java.util.function.BooleanSupplier recordsRead,
            final PlanListService.Records records) {
        final OfferStarter starter =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        (project, key) -> new TaskLookup.Found.NotFound(),
                        service.stockEnds(),
                        holds,
                        Duration.ofMinutes(3),
                        Duration.ofSeconds(10),
                        Duration.ofMillis(50),
                        recordsRead,
                        records);
        service.handingOver(starter);
        return starter;
    }

    /**
     * Orders a story's work, its offers unattended, into a plan of its own, as the release of that
     * plan's draft does, and tells the starter.
     */
    private void release(final OfferStarter starter, final String story)
            throws InterruptedException {
        final String plan = "plan-" + story.toLowerCase(java.util.Locale.ROOT);
        // The release writes the plan's mark on its issues before the plan runs.
        store.mark(story, projects.host() + "/" + plan);
        projects.work("project")
                .order(
                        story,
                        "Building",
                        new org.fuin.porelo.planner.core.WorkOrder.Decision(
                                "UNATTENDED", Basis.of(store.board()), null, "", 1, null),
                        org.fuin.porelo.planner.core.work.Start.into(plan));
        starter.changed("project");
        // As the window's order does, the test goes on once the run's save has settled.
        eventually(
                "the release's save of " + story,
                () -> {
                    final var run =
                            projects.work("project").snapshot().runs().get(story + "@" + plan);
                    return run != null && run.pending() == null;
                });
    }

    /** Whether the board names one reason why the plan starts nothing. */
    private boolean oneReasonShown() {
        try {
            return read().path("planHeld").size() == 1;
        } catch (final Exception unread) {
            throw new IllegalStateException(unread);
        }
    }

    /** Orders a story's work through the controller, its offers unattended. */
    private JsonNode post(final String story) throws Exception {
        final var response =
                mvc.perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .post("/projects/project/stories/" + story + "/work")
                                        .contentType("application/json")
                                        .content(
                                                "{\"project\":\"project\",\"story\":\""
                                                        + story
                                                        + "\",\"to\":\"Building\","
                                                        + "\"mode\":\"UNATTENDED\",\"seen\":"
                                                        + Seens.of(store.board())
                                                        + "}")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the order: %s", response.getContentAsString())
                .isEqualTo(200);
        return JSON.readTree(response.getContentAsString());
    }

    private void open() throws Exception {
        rule.apply(
                List.of(
                        new PoreloProject(
                                "project",
                                new Host.None(),
                                true,
                                "https://example.org/store.git")));
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (planned.state("project").orElse(null) != PlannedProjects.State.OPEN) {
            assertThat(System.nanoTime()).as("the open within 10 s").isLessThan(deadline);
            Thread.sleep(5);
        }
    }

    private JsonNode rows() throws Exception {
        final var response =
                listing.perform(get("/projects").with(PersonCalls.mvc())).andReturn().getResponse();
        assertThat(response.getStatus()).as("the list").isEqualTo(200);
        return JSON.readTree(response.getContentAsString());
    }

    // Harm: a run that moves on sends the board again, so every reader of the board pays for a run
    // it does not show, and the board cannot be served without the runs.
    @Test
    void aChangeOfARunAloneSendsWorkAndNoBoardFrame() throws Exception {
        final String offer = order("ST1");
        service.taskEvent("project", "build-1", started(offer));
        try (Stream events = new Stream()) {
            events.until("the first work", seen -> !of(seen, "work").isEmpty());
            final JsonNode first = of(events.seen(), "work").getFirst();
            final int boards = boards(events.seen());
            final String revision = store.board().revision().value();

            service.taskEvent("project", "build-1", ended(offer));
            events.until("the run's end", seen -> of(seen, "work").size() > 1);

            assertThat(store.board().revision().value())
                    .as("the end wrote nothing to the board")
                    .isEqualTo(revision);
            assertThat(boards(events.seen())).as("the board's events").isEqualTo(boards);
            final JsonNode second = of(events.seen(), "work").getLast();
            assertThat(second.path("frame").asInt()).as("follows the first").isEqualTo(1);
            assertThat(second.path("revision").asString()).as("the same board").isEqualTo(revision);
            assertThat(second.path("generation").asLong())
                    .as("a later generation of the record")
                    .isGreaterThan(first.path("generation").asLong());
            assertThat(second.path("issues")).as("the one issue changed").hasSize(1);
            assertThat(second.at("/issues/0/issue").asString()).isEqualTo("AA1");
            assertThat(second.at("/issues/0/needsYou").asBoolean()).as("asks the person").isTrue();
            assertThat(second.at("/issues/0/attention").asString()).isEqualTo("FAILED");
            assertThat(second.at("/stories/0/work/atWork").asBoolean(true))
                    .as("the story's run is at work no more")
                    .isFalse();
        }
    }

    // Harm: an edit in the tracker is not told, or a reader cannot tell that the work it holds
    // still stands on the new board and shows it as old for good.
    @Test
    void aChangeOfTheBoardAloneSendsChangeThenWorkNamingOnlyTheNewRevision() throws Exception {
        service.taskEvent("project", "build-1", started(order("ST1")));
        try (Stream events = new Stream()) {
            events.until("the first work", seen -> !of(seen, "work").isEmpty());
            assertThat(events.seen().stream().map(Map.Entry::getKey).toList())
                    .as("the first work follows the first board")
                    .startsWith("board", "work");

            store.edit("BB1", "Review", Worker.AGENT);
            changes.saved("project");
            events.until("the new revision's work", seen -> of(seen, "work").size() > 1);

            final List<Map.Entry<String, JsonNode>> seen = events.seen();
            assertThat(seen.subList(seen.size() - 2, seen.size()).stream().map(Map.Entry::getKey))
                    .as("the board's change, then the work of the same read")
                    .containsExactly("change", "work");
            final JsonNode work = seen.getLast().getValue();
            assertThat(work.path("revision").asString())
                    .as("the change's revision")
                    .isEqualTo(seen.get(seen.size() - 2).getValue().path("revision").asString());
            assertThat(names(work))
                    .as("no fact of a run changed")
                    .containsExactlyInAnyOrder("frame", "revision", "generation");
        }
    }

    // Harm: an issue whose run is over, or that was moved out of work, keeps its old mark.
    @Test
    void anIssueMovedIntoWorkByHandIsToldAndLeavesOnceItIsMovedOut() throws Exception {
        try (Stream events = new Stream()) {
            events.until("the first work", seen -> !of(seen, "work").isEmpty());
            final JsonNode first = of(events.seen(), "work").getFirst();
            assertThat(first.path("issues").isArray()).as("read, and none").isTrue();
            assertThat(first.path("issues")).as("no issue has work").isEmpty();
            assertThat(first.path("stories").isArray()).as("read, and none").isTrue();

            store.edit("BB1", "Building", Worker.AGENT);
            changes.saved("project");
            events.until("the issue in work", seen -> of(seen, "work").size() > 1);
            assertThat(of(events.seen(), "work").getLast().at("/issues/0/noRunHere").asBoolean())
                    .as("in work with no run here")
                    .isTrue();

            store.edit("BB1", "Backlog", Worker.AGENT);
            changes.saved("project");
            events.until("the issue out of work", seen -> of(seen, "work").size() > 2);
            assertThat(of(events.seen(), "work").getLast().path("removedIssues").toString())
                    .as("the issue without work")
                    .isEqualTo("[\"BB1\"]");
        }
    }

    // Harm: a record nobody can read stops the board, or reads as a project without any work.
    @Test
    void aWorkRecordThatCannotBeReadIsToldAsUnavailableWhileTheBoardGoesOn() throws Exception {
        service.taskEvent("project", "build-1", started(order("ST1")));
        try (Stream events = new Stream()) {
            events.until("the first work", seen -> !of(seen, "work").isEmpty());

            records.forget("project");
            store.edit("BB1", "Review", Worker.AGENT);
            changes.saved("project");
            events.until("the record's refusal", seen -> of(seen, "work").size() > 1);

            assertThat(of(events.seen(), "change")).as("the board's change").hasSize(1);
            final JsonNode work = of(events.seen(), "work").getLast();
            assertThat(work.path("unavailable").asString()).as("why").contains("closed");
            assertThat(names(work))
                    .as("nothing said of any work")
                    .containsExactlyInAnyOrder(
                            "frame", "revision", "unavailable", "installation", "rules");
        }
    }

    // Harm: the window lists the running work without the work of its stories and issues, or takes
    // what was never read for none.
    @Test
    void theProjectsWorkNamesEveryRunAndEveryIssueWithWorkOrSaysItDoesNotKnow() throws Exception {
        final String offer = order("ST1");
        service.taskEvent("project", "build-1", started(offer));
        store.edit("BB1", "Building", Worker.AGENT);

        final JsonNode answer = read();

        assertThat(answer.path("stories")).as("each recorded run").hasSize(1);
        assertThat(answer.at("/stories/0/story").asString()).isEqualTo("ST1");
        assertThat(answer.at("/stories/0/work"))
                .as("the run as the story's own read answers it")
                .isEqualTo(got("/projects/project/stories/ST1/work").path("work"));
        assertThat(answer.path("issues")).as("the issue at work and the one elsewhere").hasSize(2);
        for (final JsonNode issue : answer.path("issues")) {
            final String id = issue.path("issue").asString();
            assertThat(issue)
                    .as("%s as its own read answers it", id)
                    .isEqualTo(got("/projects/project/issues/" + id + "/work").path("work"));
        }
        assertThat(answer.at("/issues/0/atWork").asBoolean()).as("AA1 at work").isTrue();
        assertThat(answer.at("/issues/1/noRunHere").asBoolean()).as("BB1 elsewhere").isTrue();
        assertThat(answer.at("/installation/kind").asString()).isEqualTo("READY");

        store.unheld = true;
        final JsonNode unread = read();
        assertThat(unread.path("runs")).as("the runs, from the record alone").hasSize(1);
        assertThat(unread.has("stories")).as("not known without a board").isFalse();
        assertThat(unread.has("issues")).as("not known without a board").isFalse();
    }

    // Harm: an issue without work reads as one that does not exist, or the other way round.
    @Test
    void anIssuesWorkIsARecordOfNothingWithoutAnyAndRefusedForAnUnknownId() throws Exception {
        final JsonNode none = got("/projects/project/issues/AA1/work");

        assertThat(none.path("revision").asString())
                .as("the board's revision")
                .isEqualTo(store.board().revision().value());
        assertThat(none.path("work"))
                .as("no work")
                .isEqualTo(
                        JSON.readTree(
                                """
                                {"issue": "AA1", "atWork": false, "needsYou": false,
                                 "readingStopped": false, "noRunHere": false, "attention": "NONE"}
                                """));
        final var unknown =
                mvc.perform(get("/projects/project/issues/ZZ9/work").with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(unknown.getStatus()).as("an id the board lacks").isEqualTo(404);
        assertThat(JSON.readTree(unknown.getContentAsString()).path("type").asString())
                .isEqualTo("urn:porelo-planner:NoSuchIssue");
    }

    private static List<String> names(final JsonNode object) {
        return object.properties().stream().map(Map.Entry::getKey).toList();
    }

    private static List<JsonNode> of(
            final List<Map.Entry<String, JsonNode>> events, final String kind) {
        return events.stream()
                .filter(event -> event.getKey().equals(kind))
                .map(Map.Entry::getValue)
                .toList();
    }

    private static int boards(final List<Map.Entry<String, JsonNode>> events) {
        return of(events, "board").size() + of(events, "change").size();
    }

    /** The project's stream, its whole events read as they come. */
    private final class Stream implements AutoCloseable {

        private final org.springframework.test.web.servlet.MvcResult opened;

        private Stream() throws Exception {
            opened =
                    mvc.perform(get("/projects/project/events").with(PersonCalls.mvc()))
                            .andReturn();
        }

        private List<Map.Entry<String, JsonNode>> seen() throws Exception {
            final List<Map.Entry<String, JsonNode>> events = new ArrayList<>();
            final String text = opened.getResponse().getContentAsString();
            final int end = text.lastIndexOf("\n\n");
            for (final String event : text.substring(0, Math.max(end, 0)).split("\n\n")) {
                String name = null;
                for (final String line : event.split("\n")) {
                    if (line.startsWith("event:")) {
                        name = line.substring("event:".length());
                    } else if (line.startsWith("data:") && name != null) {
                        events.add(
                                Map.entry(name, JSON.readTree(line.substring("data:".length()))));
                    }
                }
            }
            return events;
        }

        private void until(
                final String what,
                final java.util.function.Predicate<List<Map.Entry<String, JsonNode>>> seen)
                throws Exception {
            final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!seen.test(seen())) {
                assertThat(System.nanoTime())
                        .as("%s within 10 s, after %s", what, seen())
                        .isLessThan(deadline);
                Thread.sleep(5);
            }
        }

        @Override
        public void close() {
            opened.getRequest().getAsyncContext().complete();
        }
    }

    private static Report ended(final String offer) {
        return new Report(
                offer,
                Event.ENDED,
                "box-" + offer,
                "workstation",
                new Ended(Instant.EPOCH.toString(), false, "It broke.", "", 0, List.of(), null));
    }

    private JsonNode run(final JsonNode answer, final String story) {
        for (final JsonNode run : answer.path("runs")) {
            if (run.path("story").asString().equals(story)) {
                return run;
            }
        }
        throw new AssertionError("no run of " + story);
    }

    private int wantedOrNone(final JsonNode answer, final String story) {
        for (final JsonNode run : answer.path("runs")) {
            if (run.path("story").asString().equals(story)) {
                return run.path("keysWanted").asInt(-1);
            }
        }
        return 0;
    }

    private int wanted(final JsonNode answer, final String story) {
        return run(answer, story).path("keysWanted").asInt(-1);
    }

    private JsonNode read() throws Exception {
        final var response =
                mvc.perform(get("/projects/project/work").with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response: %s", response.getContentAsString())
                .isEqualTo(200);
        return JSON.readTree(response.getContentAsString());
    }

    private String order(final String story) {
        return order(story, "UNATTENDED");
    }

    private String order(final String story, final String mode) {
        service.orderStoryWork(
                "project",
                story,
                () ->
                        new WorkService.StartBody(
                                new PlanRequests.Request(
                                        "project",
                                        story,
                                        "Building",
                                        mode,
                                        Basis.of(store.board()),
                                        null,
                                        1,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null),
                                null),
                WorkService.FindingsWrite.NONE);
        return projects.work("project").snapshot().runs().get(story).offers().getFirst().id();
    }

    private static Report started(final String offer) {
        return new Report(offer, Event.STARTED, "box-" + offer, "workstation", null);
    }

    /** Two stories of one issue each, built by one rule. */
    private static final class Store implements PlanningStore {
        /** The board keeps the field Plan, which a released plan marks its issues in. */
        @Override
        public boolean keepsPlanMarks() {
            return true;
        }

        /** The project's work rules. */
        private volatile Work work;

        private Board current;
        private int saves = 1;
        private volatile boolean unreadable;
        private volatile boolean unheld;

        private Store() {
            build(Roles.AUTHOR);
        }

        /** Gives the one rule the role given, as a project whose rule names it would. */
        void build(final org.fuin.porelo.planner.core.Role role) {
            final WorkRule build =
                    new WorkRule(
                            List.of("Backlog"),
                            "Review",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT", "UNATTENDED"),
                            "Build {story} {issues}",
                            Map.of("codex", "model"),
                            role);
            work = new Work(Map.of("Building", build), List.of());
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(
                                            List.of("Backlog", "Building", "Review"),
                                            List.of(),
                                            List.of())
                                    .marked(List.of("Building"), "Review"),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "One",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null),
                                    new Story(
                                            "ST2",
                                            "Two",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("BB1"),
                                            "",
                                            null)),
                            List.of(issue("AA1", "Backlog"), issue("BB1", "Backlog")),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        private static Issue issue(final String id, final String state) {
            return new Issue(
                    id,
                    "alpha",
                    "Issue",
                    state,
                    null,
                    List.of(),
                    null,
                    null,
                    "",
                    Worker.AGENT,
                    Risk.ORDINARY);
        }

        /** Says no board is held while the test has it so. */
        @Override
        public java.util.Optional<Revision> held() {
            return unheld ? java.util.Optional.empty() : PlanningStore.super.held();
        }

        /** Sets an issue's state and worker as an edit made in the tracker does. */
        void edit(final String id, final String state, final Worker worker) {
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories(),
                            current.issues().stream()
                                    .map(
                                            i ->
                                                    i.id().equals(id)
                                                            ? new Issue(
                                                                    id,
                                                                    "alpha",
                                                                    "Edited",
                                                                    state,
                                                                    null,
                                                                    List.of(),
                                                                    null,
                                                                    null,
                                                                    "",
                                                                    worker,
                                                                    Risk.ORDINARY)
                                                            : i)
                                    .toList(),
                            current.repositories());
        }

        /** Supplies the same snapshot to every read. */
        @Override
        public Board board() {
            if (unreadable) {
                throw new org.fuin.porelo.planner.store.StoreException.Unreachable(
                        "store", "no route");
            }
            return current;
        }

        /** Keeps refresh local to the fake. */
        @Override
        public Board refresh() {
            return current;
        }

        /** Makes a start's effect visible on the board, as the store would. */
        @Override
        public Board save(final Revision revision, final Writes writes) {
            final List<Issue> issues =
                    current.issues().stream()
                            .map(
                                    i ->
                                            issue(
                                                            i.id(),
                                                            writes.issues()
                                                                    .getOrDefault(
                                                                            i.id(), i.state()))
                                                    .withPlan(planOf(writes, i)))
                            .toList();
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories(),
                            issues,
                            current.repositories());
            return current;
        }

        /** Writes a plan's mark in the field Plan of each issue of a story, as a release does. */
        void mark(final String story, final String mark) {
            final List<String> marked = current.story(story).map(Story::issues).orElseThrow();
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories(),
                            current.issues().stream()
                                    .map(i -> marked.contains(i.id()) ? i.withPlan(mark) : i)
                                    .toList(),
                            current.repositories());
        }

        /** An issue's field Plan after the writes: the text written, else the field it holds. */
        private static @Nullable String planOf(final Writes writes, final Issue issue) {
            final @Nullable String text = writes.plans().get(issue.id());
            if (text == null) {
                return issue.plan();
            }
            return text.isEmpty() ? null : text;
        }

        /** The fixture's stories hold one issue each. */
        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
