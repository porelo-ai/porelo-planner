package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Plans;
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
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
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
        projects = new Projects((project, repository, branch) -> store);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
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
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT),
                                        service),
                                new StoryWorkController(
                                        BoardService.of(
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT),
                                        service))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
        planned =
                new PlannedProjects(
                        projects, changes, Duration.ofMillis(20), Duration.ofSeconds(1));
        rule = new ProjectRule(planned);
        listing =
                MockMvcBuilders.standaloneSetup(
                                new ProjectsController(
                                        rule, planned, service, projects::held, null))
                        .setControllerAdvice(new Problems(projects))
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
                new org.fuin.porelo.planner.store.Role(
                        "lead",
                        org.fuin.porelo.planner.store.Role.End.PUSHES_WORK,
                        org.fuin.porelo.planner.store.Role.Workspace.OWN,
                        false,
                        true,
                        List.of(
                                org.fuin.porelo.planner.store.Role.Right.PUSH,
                                org.fuin.porelo.planner.store.Role.Right.START)));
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
                                "https://example.org/far.git")));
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
                    projects.work("project").snapshot().runs().get("ST1").offers().getFirst().id();
            // The starter's pass starts it and saves that apart from the release; the report
            // comes once that save has settled, as Porelo's report follows its start.
            eventually(
                    "the first story's start saved",
                    () ->
                            asked.contains(running)
                                    && projects.work("project")
                                                    .snapshot()
                                                    .runs()
                                                    .get("ST1")
                                                    .pending()
                                            == null);
            service.taskEvent("project", "build-1", started(running));
            release(starter, "ST2");

            final List<String> chosen =
                    projects.work("project").snapshot().runs().get("ST2").repositories().stream()
                            .filter(repository -> repository.repository().equals("alpha"))
                            .flatMap(repository -> repository.subAgents().stream())
                            .map(org.fuin.porelo.planner.core.WorkProposal.Assignment::name)
                            .toList();
            for (final String path :
                    List.of(
                            "/projects/project/stories/ST2/work",
                            "/projects/project/stories/ST2")) {
                final JsonNode read = got(path);
                final JsonNode groups =
                        (path.endsWith("/work") ? read : read.path("story"))
                                .path("work")
                                .path("groups");
                assertThat(groups).as("one group of the story at %s", path).hasSize(1);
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
        try (OfferStarter first = starter(offer -> new PoreloStarts.Outcome.NoAnswer(), held())) {
            release(first, "ST1");
            eventually("the plan held", () -> held(plan()));
        }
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
            assertThat(reason.path("holds")).as("the emergency hold alone").hasSize(1);
            assertThat(reason.path("holds").get(0).path("kind").asString())
                    .as("by its kind")
                    .isEqualTo("emergency");
            assertThat(reason.path("holds").get(0).path("liftable").asBoolean())
                    .as("which the person lifts")
                    .isTrue();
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

    /** A starter over the project's runs with the Start and holds given, handed the orders. */
    private OfferStarter starter(final PoreloStarts starts, final StartsHolds holds) {
        return starter(starts, holds, () -> true);
    }

    /** As above, with the planner's read of Porelo's task records as the test gives it. */
    private OfferStarter starter(
            final PoreloStarts starts,
            final StartsHolds holds,
            final java.util.function.BooleanSupplier recordsRead) {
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
                        recordsRead);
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
                    final var run = projects.work("project").snapshot().runs().get(story);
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

        private Board current;
        private int saves = 1;
        private volatile boolean unreadable;

        private Store() {
            build(Roles.AUTHOR);
        }

        /** Gives the one rule the role given, as a project whose rule names it would. */
        void build(final org.fuin.porelo.planner.store.Role role) {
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
                            new Work(Map.of("Building", build), List.of()),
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
                            current.work(),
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
                            current.work(),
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
