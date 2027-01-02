package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.OpenAnalysis;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.Journal;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.app.porelo.AnalysisTasks;
import org.fuin.porelo.planner.app.porelo.PoreloKeyStocks;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The analyses of stories over HTTP, each over a fake Porelo and a fake board. */
class AnalysisHttpTest {

    /** Whether Porelo refuses every Start, as for an agent that is not signed in. */
    private boolean refusesStarts;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Instant START = Instant.parse("2026-12-21T10:00:00Z");

    private static final String ANALYSES = "/projects/project/analyses";

    private static final Work RULES = asking(org.fuin.porelo.planner.core.WorkRule.Result.ANALYSIS);

    private static Work asking(final org.fuin.porelo.planner.core.WorkRule.Result result) {
        return new Work(
                Map.of(
                        "In analysis",
                        new org.fuin.porelo.planner.core.WorkRule(
                                List.of("Backlog"),
                                "Done",
                                null,
                                null,
                                org.fuin.porelo.planner.core.WorkRule.Per.REPOSITORY,
                                List.of("AGENT"),
                                "Analyze {story}: {issues}; {tasks}",
                                Map.of("claude", "opus"),
                                Map.of(),
                                result,
                                Roles.forRule(null, result))),
                List.of(),
                Map.of("analyst", Roles.ANALYST),
                null,
                new Work.AnalysisRules(
                        null,
                        null,
                        new Work.Lane(Roles.ANALYST, "claude", "opus"),
                        List.of(new Work.Reviewer("Architect", Roles.ANALYST, "codex", "large"))));
    }

    /** The project's work rules as the planner reads them now. */
    private volatile Work rules = RULES;

    private final FakePorelo porelo = new FakePorelo();

    /** The project's work as the served operations answer it. */
    private WorkService work;

    private final AtomicInteger keysLeft = new AtomicInteger(2);

    /** The release every key left carries, none where null. */
    private final AtomicReference<@Nullable Map<String, Object>> keysRelease =
            new AtomicReference<>();

    /** The tasks whose Stop Porelo does not answer. */
    private final java.util.Set<String> failingStops = ConcurrentHashMap.newKeySet();

    /** How many ends of a stock Porelo leaves without an answer from now on. */
    private final AtomicInteger unansweredEnds = new AtomicInteger();

    /** What happens once as the keys left are counted the next time. */
    private final AtomicReference<Runnable> atCount = new AtomicReference<>(() -> {});

    /** While set, every Start waits until it is counted down. */
    private volatile @Nullable CountDownLatch startsHeld;

    /** Counted down by the first Start that waits. */
    private final CountDownLatch starting = new CountDownLatch(1);

    private final AtomicInteger containers = new AtomicInteger();

    /** The result each task hands in, by its container. */
    private final Map<String, String> results = new ConcurrentHashMap<>();

    /** Porelo's task records the usage is summed from. */
    private final List<TaskRecord> records = new CopyOnWriteArrayList<>();

    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.ready());

    private final MovingClock clock = new MovingClock();

    private Store store;

    private ChangesRegistry changes;

    private AnalysisService service;

    private AnalysisPorts ports;

    /** The stocks still to end, as one life of the planner knows them. */
    private StockEnds stocks;

    private MockMvc mvc;

    private Projects projects;

    @BeforeEach
    void serveTheAnalysesOverAFakePoreloAndBoard() {
        store = new Store(List.of("AA1", "AA2", "AA3"));
        porelo.answers(this::answer);
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> rules),
                        new WorkRecord(Map.of(), true),
                        new RunnerQueues(),
                        installation::get);
        projects.put("project", "https://example.org/p/project.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        final Journal journal = new MemoryJournal();
        stocks = stocks();
        ports =
                new AnalysisPorts() {
                    @Override
                    public boolean mock() {
                        return false;
                    }

                    @Override
                    public Journal journal(final String project) {
                        return journal;
                    }

                    @Override
                    public AgentTasks tasks(
                            final String project,
                            final Function<String, @Nullable Role> roles,
                            final java.util.function.Supplier<RepositoryKeys> repositories,
                            final java.util.function.UnaryOperator<String> numbers) {
                        return new AnalysisTasks(
                                porelo,
                                project,
                                "machine-a",
                                roles,
                                java.util.Set::of,
                                (name, since) -> List.copyOf(records),
                                repositories,
                                numbers);
                    }

                    @Override
                    public StockEnds stocks() {
                        return stocks;
                    }
                };
        service = service();
        final EventsController events =
                new EventsController(projects, changes, Duration.ofHours(1), new TaskHelds());
        events.analyses(service);
        projects.storyAnalyses(service::ofStory);
        work = new WorkService(projects, changes);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new AnalysisController(service),
                                events,
                                RunOperations.over(projects, changes, CommandQueues.DIRECT, work))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @AfterEach
    void closeTheFollower() {
        changes.close();
    }

    @Test
    void makeAnswersTheIdAndTheReleaseAndStartsNothing() throws Exception {
        // Harm: an analysis starts agents before the person released their keys, or the window
        // is not told what to release.
        final JsonNode made = json(post(ANALYSES, made()), 200);

        assertThat(made.path("analysis").asString()).as("its id").isNotBlank();
        assertThat(made.path("agents")).as("one lane and the reviewer").hasSize(2);
        final JsonNode release = made.path("release");
        assertThat(release.path("stock").asString())
                .as("the stock of the analysis")
                .isEqualTo("planner/analysis/" + made.path("analysis").asString());
        assertThat(release.path("tasksWanted").asInt()).as("one task per agent").isEqualTo(2);
        assertThat(release.path("wholeProject").asBoolean())
                .as("the reviewer reads every repository")
                .isTrue();
        assertThat(release.path("releaseRepositories").get(0).path("repository").asString())
                .as("the lane's repository")
                .isEqualTo("alpha");
        assertThat(release.path("until").asString())
                .as("the end it gets at a start now: one hour without the key")
                .isEqualTo(START.plus(Duration.ofHours(1)).toString());
        assertThat(methods()).as("nothing started, no stock read").doesNotContain("Start");
    }

    @Test
    void aStartPoreloRefusesAnswersPorelosRefusal() throws Exception {
        // Harm: the person reads that Porelo could not be reached, though it answered that the
        // agent is not signed in, which they can put right.
        final String id = madeId();
        refusesStarts = true;

        final JsonNode refused = json(post(ANALYSES + "/" + id + "/start", ""), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisStartRefused");
        assertThat(refused.path("detail").asString()).doesNotContain("reached", "SignInNeeded");
        final JsonNode refusal = refused.path("parameters").path("refusal");
        assertThat(refusal.path("name").asString()).isEqualTo("SignInNeeded");
        assertThat(refusal.path("parameters").path("agent").asString()).isEqualTo("claude");
        assertThat(refusal.path("detail").asString()).as("Porelo sent no words").isEmpty();
    }

    @Test
    void startAnswersEachAgentsTaskAndEachStartDrawsFromTheAnalysisStock() throws Exception {
        // Harm: an agent runs without a key of the analysis's stock, or the window cannot follow
        // the task it was given.
        final String id = madeId();

        final JsonNode started = json(post(ANALYSES + "/" + id + "/start", ""), 200);

        assertThat(started.path("agents")).as("each agent").hasSize(2);
        for (final JsonNode agent : started.path("agents")) {
            assertThat(agent.path("task").path("machine").asString())
                    .as("the machine")
                    .isEqualTo("machine-a");
            assertThat(agent.path("task").path("project").asString())
                    .as("the project")
                    .isEqualTo("project");
            assertThat(agent.path("task").path("name").asString())
                    .as("the container Start answered")
                    .startsWith("task-");
        }
        final List<Map<String, Object>> starts = asked("Start");
        assertThat(starts).as("one Start per agent").hasSize(2);
        for (final Map<String, Object> start : starts) {
            assertThat(start.get("certifiedAhead"))
                    .as("each draws from the analysis's stock")
                    .isEqualTo("planner/analysis/" + id);
            assertThat(start.get("conversation"))
                    .as("the analysis's chat")
                    .isEqualTo("analysis-" + id);
            assertThat(start.get("mode")).as("an agent's task").isEqualTo("AGENT");
            assertThat(String.valueOf(start.get("callerKey")))
                    .as("a key of its own")
                    .startsWith("planner/analysis/" + id + "/");
        }
        assertThat(starts.get(0).get("repository")).as("the lane's repository").isEqualTo("alpha");
        assertThat(starts.get(0).get("readOnly")).as("read only").isEqualTo(true);
        assertThat(starts.get(1).get("allRepositories"))
                .as("the reviewer reads them all")
                .isEqualTo(true);
        assertThat(starts.get(1)).as("never readOnly beside it").doesNotContainKey("readOnly");
    }

    // Harm: an agent working without a gate reads as whole in the analysis, or its neighbor as
    // weaker.
    @Test
    void eachAgentAnswersWhatPorelosRecordOfItsOwnTaskSaysOfItsProtection() throws Exception {
        final String id = madeId();
        final JsonNode started = json(post(ANALYSES + "/" + id + "/start", ""), 200);
        final String first = started.path("agents").get(0).path("task").path("name").asString();
        final RunlessTasks read = new RunlessTasks();
        service.runless(read);
        final List<RunlessTasks.Asked> ran = service.ran("project");
        assertThat(ran).as("the task of each agent").hasSize(2);

        read.read(
                "project",
                List.of(
                        new org.fuin.porelo.planner.core.TaskRecord(
                                        first,
                                        first,
                                        "project",
                                        "alpha",
                                        List.of(),
                                        java.time.Instant.now(),
                                        null,
                                        null,
                                        List.of(),
                                        org.fuin.porelo.planner.core.Role.Workspace.OWN,
                                        null,
                                        null)
                                .withProtection(
                                        new org.fuin.porelo.planner.core.TaskProtection(
                                                true, "microsandbox", List.of("gate")))),
                ran);

        final JsonNode agents = json(get(ANALYSES + "/" + id), 200).path("agents");
        assertThat(agents.get(0).path("weaker").asBoolean()).as("its own word").isTrue();
        assertThat(agents.get(0).path("runtime").asString()).isEqualTo("microsandbox");
        assertThat(agents.get(0).path("lacks").get(0).asString()).isEqualTo("gate");
        assertThat(agents.get(1).has("weaker")).as("nothing read of the other").isFalse();
    }

    @Test
    void theAgentsAreGivenWhatTheBoardsFinishedIssuesTookAndNeverTheExpectedMinutes()
            throws Exception {
        // Harm: an agent estimates without the project's own figures, or takes the minutes only
        // expected of a size for measured ones.
        final String id = madeId();
        store.finish(5);

        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        assertThat(asked("Start"))
                .as("each agent's text")
                .hasSize(2)
                .allSatisfy(
                        start ->
                                assertThat(String.valueOf(start.get("given")))
                                        .contains(
                                                "- M: minutes median 30, 80th percentile 40, from"
                                                        + " 5 issues of this repository; new"
                                                        + " tokens median 3000, 80th percentile"
                                                        + " 4000, from 5 issues of this"
                                                        + " repository",
                                                "finished issues: BB1: Issue AA1 (size M, 10"
                                                        + " min, 1000 new tokens)")
                                        .as("the seed of size L")
                                        .doesNotContain("- L: ", "777"));
    }

    @Test
    void aStartWithTooFewKeysIsRefusedWithTheReleaseAndStartsNothing() throws Exception {
        // Harm: agents start without keys and fail one by one, or the person is not told what to
        // release.
        final String id = madeId();
        keysLeft.set(1);

        final JsonNode refused = json(post(ANALYSES + "/" + id + "/start", ""), 409);

        assertThat(refused.path("title").asString())
                .as("the refusal")
                .isEqualTo("AnalysisKeysNotReleased");
        assertThat(refused.path("parameters").path("release").path("tasksWanted").asInt())
                .as("the stock's total")
                .isEqualTo(2);
        assertThat(methods()).as("no Start").doesNotContain("Start");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"start", "again", "extend"})
    void aSecondCallDuringAStartIsRefusedAsBeingStartedAndAsksForNoKeys(final String call)
            throws Exception {
        // Harm: the first start drew a key, so the second call asks the person to release keys
        // that are not missing, and signing them serves nothing.
        final String id = "start".equals(call) ? madeId() : stoppedByTime();
        final String path = ANALYSES + "/" + id + "/" + call;
        final String body =
                "extend".equals(call) ? "{\"hours\":2,\"tokensPerIssue\":50000000}" : "";
        final CountDownLatch free = new CountDownLatch(1);
        startsHeld = free;
        final CompletableFuture<Integer> first =
                aside(post(path, body)).thenApply(MockHttpServletResponse::getStatus);
        try {
            assertThat(starting.await(10, TimeUnit.SECONDS)).as("the first starts").isTrue();
            keysLeft.set(1);

            final JsonNode refused = json(post(path, body), 409);

            assertThat(refused.path("title").asString())
                    .as("the refusal")
                    .isEqualTo("AnalysisRefused");
            assertThat(refused.path("parameters").path("code").asString())
                    .as("as being started")
                    .isEqualTo("STARTED");
        } finally {
            free.countDown();
        }
        assertThat(first)
                .as("the first start stands")
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo(200);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"start", "again", "extend"})
    void aCallThatAnotherStartOvertakesBeforeTheKeysAreCountedAsksForNoKeys(final String call)
            throws Exception {
        // Harm: both calls pass the first check, one draws the keys, and the other asks the person
        // to release keys that are not missing.
        final String id = "start".equals(call) ? madeId() : stoppedByTime();
        final String path = ANALYSES + "/" + id + "/" + call;
        final String body =
                "extend".equals(call) ? "{\"hours\":2,\"tokensPerIssue\":50000000}" : "";
        final CountDownLatch free = new CountDownLatch(1);
        startsHeld = free;
        final AtomicReference<CompletableFuture<Integer>> other = new AtomicReference<>();
        atCount.set(
                () -> {
                    other.set(
                            aside(post(path, body)).thenApply(MockHttpServletResponse::getStatus));
                    try {
                        assertThat(starting.await(10, TimeUnit.SECONDS))
                                .as("the other one starts")
                                .isTrue();
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                    keysLeft.set(1);
                });
        try {
            final JsonNode refused = json(post(path, body), 409);

            assertThat(refused.path("title").asString())
                    .as("the refusal")
                    .isEqualTo("AnalysisRefused");
            assertThat(refused.path("parameters").path("code").asString())
                    .as("as being started")
                    .isEqualTo("STARTED");
        } finally {
            free.countDown();
        }
        assertThat(other.get())
                .as("the other start stands")
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo(200);
    }

    @Test
    void theAnalysesAreNotIdleWhileOneStartsItsAgents() throws Exception {
        // Harm: the planner restarts after an update in the middle of a start, which loses it.
        final String id = madeId();
        assertThat(service.idle()).as("before the start").isTrue();
        final CountDownLatch free = new CountDownLatch(1);
        startsHeld = free;
        final CompletableFuture<Integer> start =
                aside(post(ANALYSES + "/" + id + "/start", ""))
                        .thenApply(MockHttpServletResponse::getStatus);
        try {
            assertThat(starting.await(10, TimeUnit.SECONDS)).as("its agents start").isTrue();
            assertThat(service.idle()).as("during the start").isFalse();
        } finally {
            free.countDown();
        }
        assertThat(start).succeedsWithin(Duration.ofSeconds(10)).isEqualTo(200);
        assertThat(service.idle()).as("after the start").isTrue();
    }

    @Test
    void extendAndAgainWithTooFewKeysAskForOneKeyForEachAgent() throws Exception {
        // Harm: an extension starts agents without keys, or more tasks can start than the person
        // released.
        final String id = stoppedByTime();
        keysLeft.set(0);
        final int startsBefore = asked("Start").size();

        final JsonNode extend =
                json(
                        post(ANALYSES + "/" + id + "/extend", "{\"hours\":2,\"tokensPerIssue\":5}"),
                        409);
        final JsonNode again = json(post(ANALYSES + "/" + id + "/again", ""), 409);

        assertThat(extend.path("title").asString()).isEqualTo("AnalysisKeysNotReleased");
        assertThat(extend.path("parameters").path("release").path("tasksWanted").asInt())
                .as("one unused key for each agent, the used ones not counted again")
                .isEqualTo(2);
        assertThat(again.path("parameters").path("release").path("tasksWanted").asInt())
                .as("the same for Analyze again")
                .isEqualTo(2);
        for (final JsonNode refused : List.of(extend, again)) {
            assertThat(refused.path("parameters").path("release").path("releaseRepositories"))
                    .as("one key for each repository, as many rounds as ran")
                    .isNotEmpty()
                    .allSatisfy(each -> assertThat(each.path("wanted").asInt()).isOne());
        }
        assertThat(again.path("title").asString()).isEqualTo("AnalysisKeysNotReleased");
        assertThat(extend.path("parameters").path("release").path("until").asString())
                .as("the new end the extension asks for")
                .isEqualTo(START.plus(Duration.ofHours(4)).toString());
        assertThat(again.path("parameters").path("release").path("until").asString())
                .as("the end Analyze again gives: now and the rules' hour, never a past end")
                .isEqualTo(START.plus(Duration.ofHours(3)).toString());
        assertThat(asked("Start")).as("no Start").hasSize(startsBefore);
        assertThat(json(get(ANALYSES + "/" + id), 200).path("end").asString())
                .as("the stopped analysis still shows the end it had")
                .isEqualTo(START.plus(Duration.ofHours(1)).toString());
    }

    @Test
    void aStartAnExtensionAndAnalyzeAgainWithAToolNotReleasedAreEachRefusedAndStartNothing()
            throws Exception {
        // Harm: agents start with fewer tools than their role names, or fail one by one, and the
        // person is asked to release keys for a start that is refused.
        final Role analyst = Roles.withTools(Roles.ANALYST, "planner");
        final String made = madeId();
        final String stopped = stoppedByTime();
        final int startsBefore = asked("Start").size();
        rules =
                new Work(
                        Roles.withTools(RULES, "In analysis", "planner").rules(),
                        List.of(),
                        Map.of("analyst", analyst),
                        null,
                        new Work.AnalysisRules(
                                null, null, new Work.Lane(analyst, "claude", "opus"), List.of()));
        keysLeft.set(0);
        projects.tools(
                new org.fuin.porelo.planner.core.ToolCheck(
                        (project, tools) ->
                                new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer
                                        .NotReleased("planner", null)));

        for (final JsonNode refused :
                List.of(
                        json(post(ANALYSES + "/" + made + "/start", ""), 409),
                        json(
                                post(
                                        ANALYSES + "/" + stopped + "/extend",
                                        "{\"hours\":2,\"tokensPerIssue\":5}"),
                                409),
                        json(post(ANALYSES + "/" + stopped + "/again", ""), 409))) {
            assertThat(refused.path("title").asString()).isEqualTo("ToolNotReleased");
            assertThat(refused.path("parameters").path("role").asString()).isEqualTo("analyst");
            assertThat(refused.path("parameters").path("server").asString()).isEqualTo("planner");
        }
        assertThat(asked("Start")).as("no Start").hasSize(startsBefore);
    }

    @Test
    void extendAfterABoundStartsInTheSameChatAndRemovesNothing() throws Exception {
        // Harm: an extension loses the chat's history, or a removal retires the chat's name.
        final String id = stoppedByTime();

        final JsonNode extended =
                json(
                        post(
                                ANALYSES + "/" + id + "/extend",
                                "{\"hours\":2,\"tokensPerIssue\":5000}"),
                        200);

        assertThat(extended.path("agents")).as("each agent anew").hasSize(2);
        final List<Map<String, Object>> starts = asked("Start");
        assertThat(starts).as("two starts and two more").hasSize(4);
        assertThat(starts.get(3).get("conversation"))
                .as("the same chat")
                .isEqualTo("analysis-" + id);
        assertThat(methods()).as("nothing removed").doesNotContain("Remove");
        final JsonNode analysis = json(get(ANALYSES + "/" + id), 200);
        assertThat(analysis.path("bound").asLong())
                .as("the new bound over three issues")
                .isEqualTo(15000);
        assertThat(analysis.path("state").asString()).isEqualTo("RUNNING");
    }

    @Test
    void theAnswerNamesTheHoursOfTheStartAndThenOfTheExtension() throws Exception {
        // Harm: the window shows an extension's time bound as the rules' or proposes the wrong
        // hours for the next one.
        final String id = madeId();
        assertThat(json(get(ANALYSES + "/" + id), 200).has("hours"))
                .as("no hours before the start")
                .isFalse();
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        assertThat(json(get(ANALYSES + "/" + id), 200).path("hours").asInt())
                .as("the rules' hour at the start")
                .isEqualTo(1);
        clock.move(Duration.ofHours(2));
        service.tick(List.of("project"));

        json(post(ANALYSES + "/" + id + "/extend", "{\"hours\":5,\"tokensPerIssue\":5000}"), 200);

        assertThat(json(get(ANALYSES + "/" + id), 200).path("hours").asInt())
                .as("the hours entered at the extension")
                .isEqualTo(5);
    }

    @Test
    void extendWithHoursOutOfRangeIsRefused() throws Exception {
        // Harm: an analysis runs for longer than a week, or never ends.
        final String id = stoppedByTime();

        final JsonNode refused =
                json(
                        post(
                                ANALYSES + "/" + id + "/extend",
                                "{\"hours\":169,\"tokensPerIssue\":5000}"),
                        409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("BOUNDS");
    }

    @Test
    void threeIssuesWithoutTheKeyGiveTheBuiltInBounds() throws Exception {
        // Harm: an analysis without rules runs without a bound, or with one that does not grow
        // with its issues.
        final String id = started();

        final JsonNode analysis = json(get(ANALYSES + "/" + id), 200);

        assertThat(analysis.path("bound").asLong())
                .as("40,000,000 per issue")
                .isEqualTo(120_000_000L);
        assertThat(analysis.path("end").asString())
                .as("one hour after the start")
                .isEqualTo(START.plus(Duration.ofHours(1)).toString());
    }

    @Test
    void anAcceptedProposalTellsEveryRunningAgentTheRevisionLine() throws Exception {
        // Harm: an agent goes on from a revision the person changed.
        final String id = estimation();
        giveAll(id, newIssue("p1"));

        final JsonNode answered =
                json(
                        post(
                                ANALYSES + "/" + id + "/answer",
                                "{\"point\":\"" + key(id, "p1") + "\",\"answer\":\"ACCEPT\"}"),
                        200);

        assertThat(answered.path("revision").asInt()).as("a new revision").isEqualTo(2);
        final List<Map<String, Object>> tells = asked("Tell");
        assertThat(tells).as("one Tell per running agent").hasSize(2);
        for (final Map<String, Object> tell : tells) {
            assertThat(String.valueOf(tell.get("text")))
                    .as("the fixed line")
                    .startsWith("Revision 2 of the analysis, from the planner:");
        }
        assertThat(tells.stream().map(tell -> tell.get("task")).toList())
                .as("each running task")
                .containsExactlyInAnyOrder("task-1", "task-2");
    }

    @Test
    void discussTellsThePointsWordsWithoutARevisionLine() throws Exception {
        // Harm: a discussion is taken as a decision.
        final String id = started();
        giveAll(id, finding("f1", false));

        json(
                post(
                        ANALYSES + "/" + id + "/answer",
                        "{\"point\":\"" + key(id, "f1") + "\",\"answer\":\"DISCUSS\"}"),
                200);

        final List<Map<String, Object>> tells = asked("Tell");
        assertThat(tells).as("the agent told").isNotEmpty();
        assertThat(tells)
                .allSatisfy(
                        tell ->
                                assertThat(String.valueOf(tell.get("text")))
                                        .as("no revision line")
                                        .doesNotContain("Revision ")
                                        .contains("They disagree."));
    }

    @Test
    void anUnknownPointIsRefused() throws Exception {
        // Harm: an answer to nothing is taken, or changes another point.
        final String id = started();

        final JsonNode refused =
                json(
                        post(
                                ANALYSES + "/" + id + "/answer",
                                "{\"point\":\"nothing\",\"answer\":\"ACCEPT\"}"),
                        409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("UNKNOWN_POINT");
    }

    @Test
    void acceptIsRefusedWhileABlockingFindingIsOpen() throws Exception {
        // Harm: an analysis is accepted over a finding that blocks it.
        final String id = started();
        giveAll(id, finding("f1", true));

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(methods()).as("the stock stays").doesNotContain("EndStock");
    }

    @Test
    void acceptingAnEstimationWritesItsFieldsAndNoPlanAndEndsTheStock() throws Exception {
        // Harm: an accepted estimation leaves its issues without their size, writes over the plan
        // the analysis left there, or leaves its keys usable.
        store.place(List.of("AA1"), Map.of());
        final String id = estimation();
        giveAll(id, analysisOf("i1", "AA1"));
        json(
                post(
                        ANALYSES + "/" + id + "/answer",
                        "{\"point\":\"" + key(id, "i1") + "\",\"answer\":\"ACCEPT\"}"),
                200);

        final JsonNode accepted = json(accepting(id), 200);

        assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
        assertThat(store.texts).as("the sections written").hasSize(1);
        assertThat(store.texts.getFirst().written())
                .as("what makes it uncertain alone, no plan and no acceptance")
                .containsOnly(Map.entry(TextEdit.Part.TO_BE_CHECKED, "- x"));
        assertThat(store.fields).as("size and estimate written").hasSize(1);
        assertThat(store.fields.getFirst().size()).isEqualTo("M");
        assertThat(store.fields.getFirst().estimateMinutes()).isEqualTo(90);
        assertThat(asked("EndStock"))
                .as("the stock ended")
                .singleElement()
                .satisfies(
                        end -> assertThat(end.get("purpose")).isEqualTo("planner/analysis/" + id));
    }

    @Test
    void whatMakesAnEstimateUncertainIsAddedToTheIssuesPointsToBeChecked() throws Exception {
        // Harm: a point the analysis left to be checked is erased unseen by the estimation, or the
        // person must say yes to a change that takes nothing away.
        store.text(
                "AA1",
                "**What must be true.** It works.\n\n## Plan\n\nDo it.\n\n"
                        + "## To be checked\n\n- x\n- Who signs?\n");
        store.place(List.of("AA1"), Map.of());
        final String id = estimation();
        giveAll(
                id,
                analysisOf("i1", "AA1")
                        .replace("\"toCheck\":[\"x\"]", "\"toCheck\":[\"x\",\"Is it slow?\"]"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        store.text(
                "AA1",
                "**What must be true.** It works.\n\n## Plan\n\nDo it.\n\n"
                        + "## To be checked\n\n- x\n- Who signs?\n- Added since.\n");
        assertThat(json(get(ANALYSES + "/" + id), 200).path("changed"))
                .as("nothing would be written over")
                .isEmpty();

        json(accepting(id), 200);

        assertThat(store.texts)
                .extracting(TextEdit::written)
                .as("every line that stood there, and the new one once")
                .containsExactly(
                        Map.of(
                                TextEdit.Part.TO_BE_CHECKED,
                                "- x\n- Who signs?\n- Added since.\n- Is it slow?"));
    }

    @Test
    void pointsToBeCheckedThatBeginWithCodeKeepNoEstimationFromBeingAccepted() throws Exception {
        // Harm: a text the board takes keeps the estimation of its issue from being accepted.
        store.text("AA1", "## To be checked\n\n    ## Retry syntax\n\n- Who signs?\n");
        store.place(List.of("AA1"), Map.of());
        final String id = estimation();
        giveAll(id, analysisOf("i1", "AA1"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);

        json(accepting(id), 200);

        assertThat(store.texts.getFirst().written().get(TextEdit.Part.TO_BE_CHECKED))
                .as("what stood there, and the new line")
                .contains("# Retry syntax", "- Who signs?\n- x");
        assertThat(store.fields).as("the size too").hasSize(1);
    }

    @Test
    void acceptWritesTheIssuesAcceptanceIntoItsAcceptanceSection() throws Exception {
        // Harm: the Acceptance the person accepted with the analysis never reaches the issue.
        store.place(List.of("AA1"), Map.of());
        final String id = started();
        giveAll(
                id,
                analysisOf("i1", "AA1")
                        .replace(
                                "\"toCheck\"", "\"acceptance\":\"The export opens.\",\"toCheck\""));
        json(
                post(
                        ANALYSES + "/" + id + "/answer",
                        "{\"point\":\"" + key(id, "i1") + "\",\"answer\":\"ACCEPT\"}"),
                200);

        json(accepting(id), 200);

        assertThat(store.texts.getFirst().written().get(TextEdit.Part.ACCEPTANCE))
                .as("the issue's Acceptance")
                .isEqualTo("The export opens.");
        assertThat(store.fields).as("no size or estimate of an analysis").isEmpty();
    }

    @Test
    void acceptWritesEachSettledScopeDecisionUnderTheIssuesOperatorDecisions() throws Exception {
        // Harm: the person's answer to a part no order names is lost at the acceptance, or the
        // decisions the issue held before are written over.
        store.text(
                "AA1", "**What must be true.** It works.\n\n## Operator decisions\n\n- Earlier.\n");
        // An issue of the own repository, which no lane analyzes: the reviewer alone reads it.
        store.place(List.of("AA1"), Map.of("AA1", "project"));
        final String id = started();
        results.put(
                "task-1",
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,\"state\":\"ASKING\","
                        + "\"findings\":[{\"id\":\"f1\",\"kind\":\"SCOPE\",\"issues\":[\"AA1\"],"
                        + "\"text\":\"The plan adds a setting no order names.\",\"blocks\":true}],"
                        + question("q1")
                                .replace(
                                        "\"text\":\"Which?\"",
                                        "\"finding\":\"f1\",\"text\":\"Which?\"")
                        + "}");
        service.tick(List.of("project"));
        for (final JsonNode question : json(get(ANALYSES + "/" + id), 200).path("questions")) {
            json(
                    post(
                            ANALYSES + "/" + id + "/questions",
                            "{\"answers\":[{\"question\":\""
                                    + question.path("key").asString()
                                    + "\",\"choice\":\"a\"}]}"),
                    200);
        }

        finished();
        json(accepting(id), 200);

        assertThat(store.texts)
                .as("the decision written as the issue's Operator decisions, after the earlier one")
                .singleElement()
                .satisfies(
                        edit ->
                                assertThat(edit.sections())
                                        .containsExactly(
                                                new TextEdit.Section(
                                                        "Operator decisions",
                                                        "- Earlier.\n- Which? A: First.")));
    }

    @Test
    void anAcceptedAnswerIsADecisionAndItsEntryIsOpenNoMore() throws Exception {
        // Harm: the accepted issue still says that what the person decided is not decided.
        final String open = "Until 2026-12-24 no language is set.";
        store.text("AA1", "## Open questions\n\n- " + open + "\n- Who pays?\n");
        // An issue of the own repository, which no lane analyzes: the reviewer alone reads it.
        store.place(List.of("AA1"), Map.of("AA1", "project"));
        final String id = started();
        giveAll(
                id,
                question("q1")
                        .replace(
                                "\"text\":\"Which?\"",
                                "\"open\":[{\"issue\":\"AA1\",\"words\":\"- "
                                        + open
                                        + "\"}],\"text\":\""
                                        + open
                                        + " Which?\""));
        json(answered(id, "Yes."), 200);
        finished();

        json(accepting(id), 200);

        assertThat(store.texts)
                .singleElement()
                .satisfies(
                        edit ->
                                assertThat(
                                                org.fuin.porelo.planner.store.issues.BodySections
                                                        .edited(
                                                                "AA1",
                                                                store.board()
                                                                        .issue("AA1")
                                                                        .orElseThrow()
                                                                        .text(),
                                                                edit))
                                        .isEqualTo(
                                                "## Open questions\n\n- Who pays?\n\n"
                                                        + "## Operator decisions\n\n- "
                                                        + open
                                                        + " Which? A: First.; Yes.\n"));
    }

    @Test
    void aPlanWrittenMeanwhileIsNamedByTheAnswerAndWrittenOverOnlyOnceItsKeyIsSent()
            throws Exception {
        // Harm: a person's own plan is replaced without a word.
        store.place(List.of("AA1"), Map.of());
        final String id = started();
        giveAll(id, analysisOf("i1", "AA1"));
        assertThat(json(get(ANALYSES + "/" + id), 200).path("changed")).isEmpty();
        store.text("AA1", "## Plan\n\nMine.\n");

        final JsonNode changed = json(get(ANALYSES + "/" + id), 200).path("changed");
        final JsonNode refused = json(accepting(id), 409);

        assertThat(changed).hasSize(1);
        assertThat(changed.get(0).path("issue").asString()).isEqualTo("AA1");
        assertThat(changed.get(0).path("part").asString()).isEqualTo("PLAN");
        assertThat(changed.get(0).has("now")).as("its text stands in the issue").isFalse();
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(refused.path("detail").asString())
                .isEqualTo(
                        "Not accepted, and nothing was saved: 1 issue was changed since the"
                                + " analysis began.");
        assertThat(reasons(refused)).containsExactly("AA1: its plan");
        assertThat(store.texts).isEmpty();
        assertThat(store.fields).isEmpty();

        final JsonNode accepted =
                json(accepting(id, List.of(changed.get(0).path("key").asString())), 200);

        assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
        assertThat(accepted.path("changed")).isEmpty();
        assertThat(store.texts).hasSize(1);
    }

    @Test
    void anIssueWhoseTextCannotTakeItsAnalysisRefusesTheAcceptWithNothingWritten()
            throws Exception {
        // Harm: the accept writes the first issue's analysis and fails at the second, so half of
        // what the person accepted stands while the analysis stays open.
        store.text("AA2", "**What must be true.** It holds.\n\n```text\nA fence left open.\n");
        store.place(List.of("AA1", "AA2"), Map.of());
        final String id = started();
        giveAll(
                id,
                analysisOf("i1", "AA1")
                        .replace(
                                "}]",
                                "},{\"id\":\"i2\",\"issue\":\"AA2\",\"plan\":\"Do it.\",\"size\":\"S\",\"estimate\":30,\"toCheck\":[]}]"));
        final JsonNode all = json(post(ANALYSES + "/" + id + "/accept-all", ""), 409);

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(refused.path("parameters").path("reasons").toString()).contains("AA2");
        assertThat(reasons(all)).as("Accept all alike").isEqualTo(reasons(refused));
        assertThat(store.texts).as("no section written").isEmpty();
        assertThat(store.fields).as("no field written").isEmpty();
        assertThat(json(get(ANALYSES + "/" + id), 200).path("state").asString())
                .as("the analysis stays open")
                .isNotEqualTo("ACCEPTED");
    }

    @Test
    void anAcceptWithDatedLinesInTwoIssuesNamesBothAndWritesNothing() throws Exception {
        // Harm: the first issue is written and the second fails, so half of what the person
        // accepted stands, and the window names neither the issue nor its line.
        final String id = started();
        giveAll(
                id,
                analysesOf("Do it.", "First.\nShip on 2026-12-24.", "Due December 24, at noon."));
        final JsonNode all = json(post(ANALYSES + "/" + id + "/accept-all", ""), 409);

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(reasons(refused))
                .as("one reason for each issue refused, with its line")
                .satisfiesExactly(
                        reason ->
                                assertThat(reason)
                                        .contains("AA2", "TextDated", "Plan line 2")
                                        .contains("Ship on 2026-12-24."),
                        reason ->
                                assertThat(reason)
                                        .contains("AA3", "TextDated", "Plan line 1")
                                        .contains("Due December 24, at noon."));
        assertThat(reasons(all)).as("Accept all alike").isEqualTo(reasons(refused));
        assertThat(store.texts).as("no section written").isEmpty();
        assertThat(store.fields).as("no field written").isEmpty();
    }

    @Test
    void anAcceptWritesTheOtherIssuesOnceTheRefusedAnalysisIsRejected() throws Exception {
        // Harm: one analysis the board refuses holds every other one back for good.
        final String id = started();
        giveAll(id, analysesOf("Do it.", "Ship on 2026-12-24.", "Do that."));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 409);
        json(accepting(id), 409);

        // Both agents gave the same points, so each one's analysis of the issue is rejected.
        for (final JsonNode point : json(get(ANALYSES + "/" + id), 200).path("points")) {
            if (point.path("id").asString().equals("i2")) {
                json(
                        post(
                                ANALYSES + "/" + id + "/answer",
                                "{\"point\":\""
                                        + point.path("key").asString()
                                        + "\",\"answer\":\"REJECT\",\"reason\":\"Dated.\"}"),
                        200);
            }
        }
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        final JsonNode accepted = json(accepting(id), 200);

        assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
        assertThat(store.texts.stream().map(edit -> edit.written().get(TextEdit.Part.PLAN)))
                .as("the plans of the other two issues")
                .containsExactly("Do it.", "Do that.");
    }

    @Test
    void anIssueTheBoardHoldsBackRefusesTheAcceptWithNothingWritten() throws Exception {
        // Harm: an issue a warning holds back is refused only after the first issue is written.
        store.held = "AA2";
        store.place(List.of("AA1", "AA2", "AA3"), Map.of());
        final String id = started();
        giveAll(id, analysesOf("Do it.", "Do this.", "Do that."));
        final JsonNode all = json(post(ANALYSES + "/" + id + "/accept-all", ""), 409);

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(reasons(refused))
                .as("the issue held back")
                .singleElement()
                .satisfies(reason -> assertThat(reason).contains("AA2", "EditNotAllowed"));
        assertThat(reasons(all)).as("Accept all alike").isEqualTo(reasons(refused));
        assertThat(store.texts).as("no section written").isEmpty();
    }

    @Test
    void aRefusalAfterAWriteNamesTheIssueItsCodeAndTheIssuesWritten() throws Exception {
        // Harm: the person is not told that part of the analysis stands on the board already.
        final String id = estimation();
        giveAll(
                id,
                analysesOf("Do it.", "Do this.", "Do that.")
                        .replaceAll(
                                "\"plan\":(\"[^\"]*\"),([^}]*)\"toCheck\":\\[]",
                                "$2\"toCheck\":[$1]"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        store.refusedText = "AA2";

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(reasons(refused))
                .as("the issue refused with its code, its other part, then what stands")
                .satisfiesExactly(
                        reason -> assertThat(reason).contains("AA2: its text", "ItemChanged"),
                        reason -> assertThat(reason).contains("AA2: its size and estimate"),
                        reason ->
                                assertThat(reason)
                                        .contains("Written already", "AA1", "AA3")
                                        .doesNotContain("AA2"));
        assertThat(json(get(ANALYSES + "/" + id), 200).path("state").asString())
                .as("the analysis stays open")
                .isNotEqualTo("ACCEPTED");

        store.refusedText = null;
        json(accepting(id), 200);

        assertThat(store.texts)
                .extracting(edit -> edit.written().get(TextEdit.Part.TO_BE_CHECKED))
                .as("the next try writes the refused one alone")
                .containsExactly("- Do it.", "- Do that.", "- Do this.");
    }

    @Test
    void anAnalysisAndItsStreamAnswerWhileItsAcceptWaitsForTheBoard() throws Exception {
        // Harm: a slow tracker keeps the window from showing any analysis of the project, and a
        // second click on Accept waits as long.
        store.place(List.of("AA1"), Map.of());
        final String id = started();
        giveAll(id, analysisOf("i1", "AA1"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch free = new CountDownLatch(1);
        store.afterText =
                () -> {
                    writing.countDown();
                    try {
                        assertThat(free.await(30, TimeUnit.SECONDS)).as("let go on").isTrue();
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                };
        final CompletableFuture<Integer> accept =
                aside(accepting(id)).thenApply(MockHttpServletResponse::getStatus);
        try {
            assertThat(writing.await(10, TimeUnit.SECONDS)).as("the accept writes").isTrue();

            assertThat(aside(get(ANALYSES + "/" + id)))
                    .as("the analysis as it stood before")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .satisfies(answer -> assertThat(answer.getStatus()).isEqualTo(200))
                    .satisfies(
                            answer ->
                                    assertThat(answer.getContentAsString())
                                            .contains("\"state\":\"RUNNING\""));
            final MockHttpServletResponse stream =
                    mvc.perform(get("/projects/project/events")).andReturn().getResponse();
            final long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!stream.getContentAsString().contains("event:analysis")
                    && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            assertThat(stream.getContentAsString())
                    .as("the stream's frame of the analysis")
                    .contains("event:analysis", "\"analysis\":\"" + id + "\"");
            assertThat(aside(accepting(id)))
                    .as("a second accept refused at once")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .satisfies(answer -> assertThat(answer.getStatus()).isEqualTo(409))
                    .satisfies(
                            answer ->
                                    assertThat(answer.getContentAsString())
                                            .contains("AnalysisRefused", "NOT_ACCEPTABLE"));
        } finally {
            free.countDown();
        }
        assertThat(accept)
                .as("the accept ends")
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo(200);
        assertThat(store.texts).as("written once").hasSize(1);
    }

    @Test
    void anAcceptAfterAFailedOneWritesNoDecisionTwice() throws Exception {
        // Harm: each try of an accept that fails further on adds the person's decision to the
        // issue once more.
        store.place(List.of("AA1", "AA2"), Map.of());
        final String id = started();
        final String scope =
                question("q1")
                        .replace("\"text\":\"Which?\"", "\"finding\":\"f1\",\"text\":\"Which?\"");
        results.put(
                "task-1",
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,\"state\":\"ASKING\","
                        + analysesOf("Do it.", "Do this.")
                        + ",\"findings\":[{\"id\":\"f1\",\"kind\":\"SCOPE\",\"issues\":[\"AA1\"],"
                        + "\"text\":\"No order names it.\",\"blocks\":true}],"
                        + scope
                        + "}");
        results.put(
                "task-2",
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,\"state\":\"DONE\"}");
        service.tick(List.of("project"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        json(
                post(
                        ANALYSES + "/" + id + "/questions",
                        "{\"answers\":[{\"question\":\""
                                + json(get(ANALYSES + "/" + id), 200)
                                        .path("questions")
                                        .get(0)
                                        .path("key")
                                        .asString()
                                + "\",\"choice\":\"a\"}]}"),
                200);
        finished();
        store.afterText =
                () -> {
                    // The board holds the decision once it is written.
                    if (!store.texts.getLast().sections().isEmpty()) {
                        store.text("AA1", "## Operator decisions\n\n- Which? A: First.\n");
                    }
                };
        store.refusedText = "AA2";
        json(accepting(id), 409);
        assertThat(decisions()).as("written before the refusal").hasSize(1);
        store.refusedText = null;

        json(accepting(id), 200);

        assertThat(decisions()).as("not written again").hasSize(1);
        assertThat(store.texts.getLast().written().get(TextEdit.Part.PLAN))
                .as("the issue refused before is written now")
                .isEqualTo("Do this.");
    }

    @Test
    void aChangeBetweenTheTwoWritesOfAnIssueIsNotWrittenOver() throws Exception {
        // Harm: a size or an estimate somebody set between the two writes is lost unseen.
        store.place(List.of("AA1"), Map.of());
        final String id = estimation();
        giveAll(id, analysisOf("i1", "AA1"));
        json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);
        store.afterText = () -> store.text("AA1", "Changed meanwhile.");

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(reasons(refused))
                .as("the issue, the code and that its text stands")
                .satisfiesExactly(
                        reason ->
                                assertThat(reason)
                                        .contains("AA1: its size and estimate", "ItemChanged"),
                        reason -> assertThat(reason).isEqualTo("Written already: AA1 (its text)."));
        assertThat(store.fields).as("the change not written over").isEmpty();
    }

    @Test
    void aDecisionWrittenByAnotherWhileOneIsAddedIsNotWrittenOver() throws Exception {
        // Harm: a decision somebody writes between the acceptance's read of the issue and its write
        // is lost unseen.
        store.text("AA1", "## Operator decisions\n\n- Earlier.\n");
        // An issue of the own repository, which no lane analyzes: the reviewer alone reads it.
        store.place(List.of("AA1"), Map.of("AA1", "project"));
        final String id = started();
        results.put(
                "task-1",
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,\"state\":\"ASKING\","
                        + "\"findings\":[{\"id\":\"f1\",\"kind\":\"SCOPE\",\"issues\":[\"AA1\"],"
                        + "\"text\":\"No order names it.\",\"blocks\":true}],"
                        + question("q1")
                                .replace(
                                        "\"text\":\"Which?\"",
                                        "\"finding\":\"f1\",\"text\":\"Which?\"")
                        + "}");
        service.tick(List.of("project"));
        json(
                post(
                        ANALYSES + "/" + id + "/questions",
                        "{\"answers\":[{\"question\":\""
                                + json(get(ANALYSES + "/" + id), 200)
                                        .path("questions")
                                        .get(0)
                                        .path("key")
                                        .asString()
                                + "\",\"choice\":\"a\"}]}"),
                200);
        finished();
        // Once the decision is built on the text read, before it is written.
        store.atEdit =
                () -> store.text("AA1", "## Operator decisions\n\n- Earlier.\n- Another's.\n");

        final JsonNode refused = json(accepting(id), 409);

        assertThat(reasons(refused))
                .as("the issue and that it changed")
                .singleElement()
                .satisfies(reason -> assertThat(reason).contains("AA1", "ItemChanged"));
        assertThat(store.texts).as("the other's decision not written over").isEmpty();
    }

    @Test
    void aBlockerSetByAnotherWhileOneIsAcceptedIsNotWrittenOver() throws Exception {
        // Harm: a blocker somebody sets between the answer's read of the issue and its write is
        // lost unseen, so the plan starts the issue too early.
        final String id = started();
        giveAll(
                id,
                "\"proposals\":[{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\",\"issue\":\"AA2\","
                        + "\"blocker\":\"AA1\",\"text\":\"After.\"}]");
        final String point = key(id, "b1");
        // The first read is the one the blockers are built on.
        store.afterRead(1, () -> store.blockedBy("AA2", List.of("AA3")));

        json(
                post(
                        ANALYSES + "/" + id + "/answer",
                        "{\"point\":\"" + point + "\",\"answer\":\"ACCEPT\"}"),
                409);

        assertThat(store.blockers).as("the other's blocker not written over").isEmpty();
    }

    @Test
    void aStartOfAnAnalysisRuleMakesTheStorysAnalysisAndItsAcceptanceMovesTheIssuesOn()
            throws Exception {
        // Harm: a story whose working state asks for its analysis starts no analysis, its issues
        // move on before the person accepted it, or never move on once the person did.
        final String id = acceptableOfAStart();
        assertThat(states()).as("being analyzed until then").containsOnly("In analysis");

        json(accepting(id), 200);

        assertThat(states())
                .as("the story's issues in the rule's done state as the accept answers")
                .containsOnly("Done");
    }

    @Test
    void aStoryWithNoIssueLeftIsNotAnalyzedAndTheReasonNamesIt() throws Exception {
        // Harm: agents are paid to analyze a story that has nothing in it to analyze.
        store.place(List.of(), Map.of());

        final JsonNode refused = json(post(ANALYSES, made()), 409);

        assertThat(refused.path("title").asString()).as("refused").isEqualTo("AnalysisRefused");
        assertThat(refused.path("detail").asString())
                .as("why, and which story")
                .contains("its pre-analysis finds its first issues", "ST1");
        assertThat(asked("Start")).as("no agent").isEmpty();
    }

    @Test
    void anAcceptTakesTheUndecidedPointsAndLeavesTheIssueOfARejectedPlanWhereItStands()
            throws Exception {
        // Harm: what the person had not decided is dropped at the acceptance, or an issue whose
        // plan they rejected goes on to be built without one.
        final String id = acceptableOfAStart();
        rejected(id, "i2");

        json(accepting(id), 200);

        assertThat(store.texts.stream().map(edit -> edit.written().get(TextEdit.Part.PLAN)))
                .as("the accepted and the undecided plans, the rejected one not")
                .containsExactlyInAnyOrder("Do it.", "Do that.");
        assertThat(states())
                .as("the rejected one's issue stays where the start moved it")
                .containsExactly("Done", "In analysis", "Done");
        service.tick(List.of("project"));
        assertThat(states())
                .as("also at the next poll")
                .containsExactly("Done", "In analysis", "Done");
    }

    @Test
    void anAcceptThatDoesNotNameTheUndecidedPointsIsRefusedWithTheirNumber() throws Exception {
        // Harm: a yes counts for points the person was never shown.
        final String id = started();
        giveAll(id, analysesOf("Do it.", "Do this.", "Do that."));

        final JsonNode refused =
                json(post(ANALYSES + "/" + id + "/accept", "{\"undecided\":[]}"), 409);

        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(reasons(refused))
                .containsExactly("6 undecided points are not named by the acceptance.");
        assertThat(store.texts).as("nothing written").isEmpty();
    }

    /** The three issues' analyses and the proposals given, each kind, issue and blocker. */
    private static String proposals(final String... parts) {
        final List<String> all = new ArrayList<>();
        for (int at = 0; at < parts.length; at += 3) {
            all.add(
                    "{\"id\":\"b"
                            + (at / 3 + 1)
                            + "\",\"kind\":\""
                            + parts[at]
                            + "\",\"issue\":\""
                            + parts[at + 1]
                            + "\",\"blocker\":\""
                            + parts[at + 2]
                            + "\",\"text\":\"After.\"}");
        }
        return analysesOf("Do it.", "Do this.", "Do that.")
                + ",\"proposals\":["
                + String.join(",", all)
                + "]";
    }

    @Test
    void aBlockerThatClosesACircleRefusesTheAcceptWithNothingWrittenAndNamesIt() throws Exception {
        // Harm: the accept writes the plans and then fails at the blocker, or two issues wait for
        // each other and neither is ever built.
        rules = withoutReviewers();
        store.blockedBy("AA2", List.of("AA3"));
        store.blockedBy("AA3", List.of("AA1"));
        final String id = started();
        giveAll(id, proposals("BLOCKER_ADDED", "AA1", "AA2"));

        final JsonNode refused = json(accepting(id), 409);

        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ACCEPTABLE");
        assertThat(refused.path("detail").asString())
                .isEqualTo("Not accepted, and nothing was saved: 1 point cannot be taken over.");
        assertThat(reasons(refused))
                .as("the issue, its blocker and the circle")
                .containsExactly(
                        "AA1 waits on AA2: on the board AA2 already waits on AA3, on the board AA3"
                                + " already waits on AA1, so each would wait for the other. Reject"
                                + " this proposal, then accept the analysis again.");
        final JsonNode all = json(post(ANALYSES + "/" + id + "/accept-all", ""), 409);
        assertThat(all.path("detail")).as("Accept all alike").isEqualTo(refused.path("detail"));
        assertThat(reasons(all)).isEqualTo(reasons(refused));
        assertThat(store.texts).as("no section written").isEmpty();
        assertThat(
                        json(get(ANALYSES + "/" + id), 200)
                                .path("points")
                                .findValuesAsString("standing"))
                .as("no point accepted")
                .containsOnly("OPEN");

        rejected(id, "b1");
        json(accepting(id), 200);
        assertThat(store.texts).as("the rest written").hasSize(3);
        assertThat(store.blockers).as("the blocker not").isEmpty();
    }

    @Test
    void aBlockerTurnedRoundIsTakenAndTwoThatCloseACircleTogetherAreBothNamed() throws Exception {
        // Harm: the analysis can never turn a blocker round, or two proposals each fine alone make
        // a circle together that is found halfway.
        rules = withoutReviewers();
        store.blockedBy("AA2", List.of("AA1"));
        final String id = started();
        giveAll(
                id,
                proposals(
                        "BLOCKER_ADDED",
                        "AA1",
                        "AA2",
                        "BLOCKER_REMOVED",
                        "AA2",
                        "AA1",
                        "BLOCKER_ADDED",
                        "AA2",
                        "AA3",
                        "BLOCKER_ADDED",
                        "AA3",
                        "AA1"));

        assertThat(reasons(json(accepting(id), 409)))
                .as("the three that close it")
                .satisfiesExactly(
                        reason ->
                                assertThat(reason)
                                        .contains("AA1 waits on AA2: by another proposal"),
                        reason ->
                                assertThat(reason)
                                        .contains("AA2 waits on AA3: by another proposal"),
                        reason ->
                                assertThat(reason)
                                        .contains("AA3 waits on AA1: by another proposal"));
        assertThat(store.blockers).as("nothing written").isEmpty();

        rejected(id, "b4");
        json(accepting(id), 200);
        assertThat(store.board().issue("AA1").orElseThrow().blockedBy()).containsExactly("AA2");
        assertThat(store.board().issue("AA2").orElseThrow().blockedBy()).containsExactly("AA3");
    }

    @Test
    void aNewIssueOfADatedTextGoesBackToItsAgent() throws Exception {
        // Harm: the person accepts the analysis and only then learns that the board refuses it.
        rules = withoutReviewers();
        final String id = started();
        results.put(
                "task-1",
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,\"state\":\"DONE\","
                        + analysesOf("Do it.", "Do this.", "Do that.")
                        + ",\"proposals\":[{\"id\":\"n1\",\"kind\":\"NEW_ISSUE\",\"story\":\"ST1\","
                        + "\"repository\":\"alpha\",\"title\":\"Split\","
                        + "\"text\":\"Ship on 2026-12-24.\",\"size\":\"S\",\"estimate\":30}]}");

        service.tick(List.of("project"));

        assertThat(json(get(ANALYSES + "/" + id), 200).path("points")).as("points").isEmpty();
        assertThat(asked("Tell"))
                .as("what the agent is told")
                .singleElement()
                .satisfies(
                        tell ->
                                assertThat(String.valueOf(tell.get("text")))
                                        .contains("proposals[0]: ", "Ship on 2026-12-24."));
    }

    @Test
    void aNewIssueInAStoryAWarningHoldsBackRefusesTheAcceptWithNothingWritten() throws Exception {
        // Harm: the accept writes the board halfway and fails at the new issue.
        rules = withoutReviewers();
        final String id = started();
        giveAll(
                id,
                analysesOf("Do it.", "Do this.", "Do that.")
                        + ",\"proposals\":[{\"id\":\"n1\",\"kind\":\"NEW_ISSUE\",\"story\":\"ST1\","
                        + "\"repository\":\"alpha\",\"title\":\"Split\","
                        + "\"text\":\"A part.\",\"size\":\"S\",\"estimate\":30}]");
        store.storyHeld = true;
        store.text("AA1", "");

        assertThat(reasons(json(accepting(id), 409)))
                .singleElement()
                .satisfies(
                        reason ->
                                assertThat(reason)
                                        .contains(
                                                "New issue \"Split\" in ST1",
                                                "its worker is unknown"));
        assertThat(store.texts).as("nothing written").isEmpty();
    }

    @Test
    void movesRefusedAtTheAcceptanceAreWrittenAtTheNextPoll() throws Exception {
        // Harm: the tracker refuses the moves once at the acceptance, and the story waits for the
        // person forever, though nobody can accept the analysis again.
        final String id = acceptableOfAStart();
        store.refuseSave = true;

        final JsonNode accepted = json(accepting(id), 200);
        assertThat(accepted.path("movesTo").asString()).as("where they go").isEqualTo("Done");
        assertThat(states()).as("the moves refused").containsOnly("In analysis");

        service.tick(List.of("project"));

        assertThat(states()).as("moved on at the next poll").containsOnly("Done");
    }

    @Test
    void movesThatFailAfterTheAcceptanceLeaveItStandingWithItsStockEnded() throws Exception {
        // Harm: the analysis stands accepted while its answer fails and its stock of keys stays
        // released, because the moves after it failed.
        final String id = acceptableOfAStart();
        // The working state no longer asks for an analysis, so its moves fail.
        rules = new Work(Map.of(), RULES.faults(), RULES.roles(), RULES.plan(), RULES.analysis());

        final JsonNode accepted = json(accepting(id), 200);

        assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
        assertThat(asked("EndStock")).as("the stock ended").hasSize(1);
        assertThat(states()).as("nothing moved").containsOnly("In analysis");
    }

    /**
     * Starts the story's work in its analysis state and brings the analysis it made to where the
     * person can accept it; answers its id.
     */
    private String acceptableOfAStart() throws Exception {
        final String id = ordered(order());
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        giveAll(id, analysesOf("Do it.", "Do this.", "Do that."));
        json(
                post(
                        ANALYSES + "/" + id + "/answer",
                        "{\"point\":\"" + key(id, "i1") + "\",\"answer\":\"ACCEPT\"}"),
                200);
        return id;
    }

    /** Orders the story's analysis; answers its id. */
    private String ordered(final String order) throws Exception {
        final JsonNode answer = json(post("/projects/project/stories/ST1/work", order), 200);
        assertThat(answer.path("tasks")).as("no task of a stage").isEmpty();
        return answer.path("analysis").asString();
    }

    /** The order with choices for the analysis's two agents. */
    private String order(final String lane, final String agent, final int hours) {
        return order().replaceFirst("}$", "")
                + ",\"comment\":\"Mind the old pages.\",\"analysis\":{\"agents\":[{\"name\":\""
                + lane
                + "\",\"agent\":\""
                + agent
                + "\",\"model\":\"sonnet\",\"effort\":\"high\"},{\"name\":\"Architect\","
                + "\"agent\":\"codex\",\"model\":\"large\"}],\"hours\":"
                + hours
                + ",\"tokensPerIssue\":7}}";
    }

    @Test
    void theChoicesOfTheStartReachEveryAgentAndItsBounds() throws Exception {
        // Harm: the person chooses a model, an effort, bounds and a comment, and the agents start
        // with the rules' own values.
        final String id = ordered(order("alpha", "claude", 5));
        assertThat(json(get(ANALYSES + "/" + id), 200).path("release").path("until").asString())
                .as("the release ends as the chosen hours do")
                .isEqualTo(START.plus(Duration.ofHours(5)).toString());

        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        final List<Map<String, Object>> starts = asked("Start");
        assertThat(starts).hasSize(2);
        assertThat(starts.get(0)).containsEntry("model", "sonnet").containsEntry("effort", "high");
        assertThat(starts.get(1)).containsEntry("model", "large").doesNotContainKey("effort");
        assertThat(starts)
                .as("the comment")
                .allSatisfy(
                        start ->
                                assertThat(String.valueOf(start.get("prompt")))
                                        .contains("Mind the old pages."));
        final JsonNode running = json(get(ANALYSES + "/" + id), 200);
        assertThat(running.path("hours").asInt()).isEqualTo(5);
        assertThat(running.path("bound").asLong()).as("seven for each issue").isEqualTo(21);
    }

    @Test
    void theProposalNamesTheAnalysisItWouldMakeAndMakesNone() throws Exception {
        // Harm: the person starts an analysis without seeing its agents, or looking at the
        // proposal already makes one.
        final JsonNode proposal =
                json(
                        post("/projects/project/stories/ST1/proposal", "{\"to\":\"In analysis\"}"),
                        200);

        final JsonNode analysis = proposal.path("analysis");
        assertThat(analysis.path("agents").findValuesAsString("name"))
                .containsExactly("alpha", "Architect");
        assertThat(analysis.path("agents").findValuesAsString("kind"))
                .containsExactly("LANE", "REVIEWER");
        assertThat(analysis.path("agents").get(0).path("offered").findValuesAsString("agent"))
                .as("the lane's own program, then the reviewer's")
                .containsExactly("claude", "codex");
        assertThat(analysis.path("agents").get(1).path("offered").findValuesAsString("model"))
                .as("the reviewer's own program, then the lane's")
                .containsExactly("large", "opus");
        assertThat(analysis.path("hours").asInt()).isEqualTo(1);
        assertThat(proposal.path("repositories")).as("no main of a stage").isEmpty();
        assertThat(proposal.path("releaseRepositories").findValuesAsString("repository"))
                .as("the lane's repository")
                .containsExactly("alpha");
        assertThat(proposal.path("wholeProject").asBoolean()).as("the reviewer's").isTrue();
        assertThat(service.open("project")).as("nothing made").isEmpty();
    }

    @Test
    void choicesThatDoNotFitMoveAndMakeNothing() throws Exception {
        // Harm: a choice for an agent the analysis does not have is dropped unseen, and the story
        // is analyzed by other agents than the person chose.
        final JsonNode unknown =
                json(post("/projects/project/stories/ST1/work", order("gamma", "claude", 5)), 400);
        final JsonNode hours =
                json(
                        post("/projects/project/stories/ST1/work", order("alpha", "claude", 169)),
                        400);
        final JsonNode program =
                json(post("/projects/project/stories/ST1/work", order("alpha", "gemini", 5)), 400);

        assertThat(unknown.path("title").asString()).isEqualTo("InvalidSettings");
        assertThat(hours.path("title").asString()).isEqualTo("InvalidSettings");
        assertThat(program.path("title").asString()).isEqualTo("WorkNotAllowed");
        assertThat(states()).as("nothing moved").containsOnly("Backlog");
        assertThat(service.open("project")).as("nothing made").isEmpty();
        assertThat(projects.work("project").snapshot().runs()).as("no run left").isEmpty();
        assertThat(methods()).as("no agent started").doesNotContain("Start");
    }

    @Test
    void aModelThatIsNoNameMovesAndMakesNothing() throws Exception {
        // Harm: an empty model is taken, and the agents run on a model nobody chose.
        final String chosen = order("alpha", "claude", 5);
        for (final String model : List.of("", " ", "a\\nb")) {
            final JsonNode refused =
                    json(
                            post(
                                    "/projects/project/stories/ST1/work",
                                    chosen.replace("sonnet", model)),
                            400);
            assertThat(refused.path("title").asString()).isEqualTo("InvalidSettings");
        }

        assertThat(states()).as("nothing moved").containsOnly("Backlog");
        assertThat(service.open("project")).as("nothing made").isEmpty();
        assertThat(projects.work("project").snapshot().runs()).as("no run left").isEmpty();
    }

    @Test
    void aProgramThatTakesNoModelIsChosenWithoutOne() throws Exception {
        // Harm: a program that takes no model cannot be chosen, since its empty model is refused.
        work.takingNoModel(() -> java.util.Set.of("claude"));

        assertThat(ordered(order("alpha", "claude", 5).replace("sonnet", ""))).isNotEmpty();
    }

    @Test
    void anOtherAgentProgramTheProjectNamesIsTheOnePoreloStarts() throws Exception {
        // Harm: the person sets another agent for a lane and a reviewer, and Porelo's tasks run
        // with the work rules' own.
        final String id =
                ordered(
                        order("alpha", "codex", 5)
                                .replace(
                                        "\"agent\":\"codex\",\"model\":\"large\"",
                                        "\"agent\":\"claude\",\"model\":\"opus\",\"effort\":\"low\""));

        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        final List<Map<String, Object>> starts = asked("Start");
        assertThat(starts.get(0))
                .as("the lane")
                .containsEntry("agent", "codex")
                .containsEntry("model", "sonnet")
                .containsEntry("effort", "high")
                .containsEntry("repository", "alpha");
        assertThat(starts.get(1))
                .as("the reviewer")
                .containsEntry("agent", "claude")
                .containsEntry("model", "opus")
                .containsEntry("effort", "low");
    }

    @Test
    void anOpenAnalysisAsksThePersonOnce() throws Exception {
        // Harm: a story of three issues asks three times for its one analysis, or a running
        // analysis asks though nobody can do anything.
        work.analyses(service::open);
        final String id = ordered(order());

        final JsonNode waits = json(get("/projects/project/work"), 200);

        assertThat(waits.path("needsYou"))
                .singleElement()
                .satisfies(
                        need -> {
                            assertThat(need.has("issue")).as("no issue").isFalse();
                            assertThat(need.path("since").asString()).isNotBlank();
                            final JsonNode analysis = need.path("analysis");
                            assertThat(analysis.path("analysis").asString()).isEqualTo(id);
                            assertThat(analysis.path("standing").asString())
                                    .isEqualTo("NOT_STARTED");
                            assertThat(analysis.path("stories").get(0).asString()).isEqualTo("ST1");
                        });
        assertThat(waits.path("runs")).as("its run is listed").hasSize(1);
        assertThat(work.itemsAskingPerson("project")).as("the count of the list").isEqualTo(1);

        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        assertThat(json(get("/projects/project/work"), 200).path("needsYou"))
                .as("nothing to do while it runs")
                .isEmpty();
        assertThat(json(get(ANALYSES + "/" + id), 200).path("standing").asString())
                .isEqualTo("RUNNING");
    }

    @Test
    void anOpenAnalysisNamesTheStateItsAcceptanceMovesTo() throws Exception {
        // Harm: the person accepts without being told that the issues move on, or is told of moves
        // that an analysis no run has never makes.
        final String ofRun = ordered(order());
        final String loose = madeId();

        assertThat(json(get(ANALYSES + "/" + ofRun), 200).path("movesTo").asString())
                .isEqualTo("Done");
        assertThat(json(get(ANALYSES + "/" + loose), 200).has("movesTo")).isFalse();

        store.moved("Backlog");
        assertThat(json(get(ANALYSES + "/" + ofRun), 200).has("movesTo"))
                .as("somebody moved each of them away")
                .isFalse();
    }

    @Test
    void stopWorkEndsTheAnalysisAndMovesItsIssuesBack() throws Exception {
        // Harm: the agents of a stopped story work on, or its issues stay in the working state.
        final String id = ordered(order());
        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        json(post("/projects/project/stories/ST1/work/stop", "{}"), 200);

        assertThat(states()).as("moved back").containsOnly("Backlog");
        assertThat(service.open("project")).as("the analysis ended").isEmpty();
        assertThat(asked("Stop")).as("each agent stopped").hasSize(2);
    }

    /** The states of the story's issues as the tracker holds them. */
    private List<String> states() {
        return List.of(store.state("AA1"), store.state("AA2"), store.state("AA3"));
    }

    @Test
    void aStartOfAnAnalysisRuleWithoutTheHomeserverIsRefusedAsMakeAnalysisIs() throws Exception {
        // Harm: a Start makes an analysis whose chat cannot be had, or answers in words the window
        // does not know.
        installation.set(Installation.Fact.homeserverMissing());

        final JsonNode refused = json(post("/projects/project/stories/ST1/work", order()), 403);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisNeedsChat");
        assertThat(projects.work("project").snapshot().runs()).as("no run recorded").isEmpty();
    }

    @Test
    void acceptAllAcceptsEveryOpenPoint() throws Exception {
        // Harm: a point the person never saw stays open after accept all, or a rejected one
        // turns accepted.
        final String id = started();
        giveAll(id, finding("f1", false));

        final JsonNode all = json(post(ANALYSES + "/" + id + "/accept-all", ""), 200);

        assertThat(all.path("points").findValuesAsString("standing"))
                .as("every point")
                .containsOnly("ACCEPTED");
    }

    @Test
    void answerQuestionsAnswersTheBlock() throws Exception {
        // Harm: an answer to a question is lost, or reaches no agent.
        final String id = started();
        giveAll(id, question("q1"));
        final String key =
                json(get(ANALYSES + "/" + id), 200).path("questions").get(0).path("key").asString();

        final JsonNode answered =
                json(
                        post(
                                ANALYSES + "/" + id + "/questions",
                                "{\"answers\":[{\"question\":\"" + key + "\",\"choice\":\"a\"}]}"),
                        200);

        assertThat(answered.path("answeredAlready").isArray())
                .as("always named, empty here")
                .isTrue();
        assertThat(answered.path("answeredAlready")).isEmpty();
        assertThat(answered.path("analysis").path("questions").get(0).path("standing").asString())
                .isEqualTo("ANSWERED");
        assertThat(
                        answered.path("analysis")
                                .path("questions")
                                .get(0)
                                .path("answer")
                                .path("choice")
                                .asString())
                .isEqualTo("a");
    }

    @Test
    void aBlockWithAQuestionAnsweredAlreadyTakesTheOthersAndNamesThatOne() throws Exception {
        // Harm: one answer given on the console keeps the person from sending the whole block.
        final String id = started();
        giveAll(id, scopeQuestions());
        final List<String> keys = new ArrayList<>();
        json(get(ANALYSES + "/" + id), 200)
                .path("questions")
                .forEach(question -> keys.add(question.path("key").asString()));
        final String questions = ANALYSES + "/" + id + "/questions";
        final String second = "{\"question\":\"" + keys.get(1) + "\",\"choice\":\"a\"";
        json(post(questions, "{\"answers\":[" + second + "}]}"), 200);

        final JsonNode answered =
                json(
                        post(
                                questions,
                                "{\"answers\":["
                                        + second
                                        // A dated answer is refused, but this one is left out.
                                        + ",\"words\":\"By 2026-12-24.\"},{\"question\":\""
                                        + keys.get(0)
                                        + "\",\"choice\":\"a\"}]}"),
                        200);

        assertThat(answered.path("answeredAlready").valueStream().map(JsonNode::asString))
                .as("the one answered before")
                .containsExactly(keys.get(1));
        assertThat(answered.path("analysis").path("questions").findValuesAsString("standing"))
                .as("the other is taken, the other agent's stay open")
                .containsExactly("ANSWERED", "ANSWERED", "OPEN", "OPEN");
        assertThat(answered.path("analysis").path("questions").get(1).path("answer").has("words"))
                .as("the answer given before stands")
                .isFalse();
    }

    @Test
    void anAnswerThatWouldWriteADatedLineIsRefusedWithTheLineAndItsBlockStaysOpen()
            throws Exception {
        // Harm: an answer that cannot be changed later refuses every acceptance.
        final String id = started();
        giveAll(id, scopeQuestions());
        final List<String> keys = new ArrayList<>();
        json(get(ANALYSES + "/" + id), 200)
                .path("questions")
                .forEach(question -> keys.add(question.path("key").asString()));
        final String first = "{\"question\":\"" + keys.get(0) + "\",\"choice\":\"a\"}";
        final String second = "{\"question\":\"" + keys.get(1) + "\",\"choice\":\"a\"";

        final JsonNode refused =
                json(
                        post(
                                ANALYSES + "/" + id + "/questions",
                                "{\"answers\":["
                                        + first
                                        + ","
                                        + second
                                        + ",\"words\":\"Yes.\\nBy 2026-12-24.\"}]}"),
                        422);

        assertThat(refused.path("title").asString()).isEqualTo("TextDated");
        final JsonNode named = refused.path("parameters");
        assertThat(named.path("item").asString()).as("the question").isEqualTo(keys.get(1));
        assertThat(named.path("part").asString()).isEqualTo("answer");
        assertThat(named.path("line").asInt()).as("the line").isEqualTo(2);
        assertThat(named.path("text").asString()).isEqualTo("By 2026-12-24.");
        assertThat(
                        json(get(ANALYSES + "/" + id), 200)
                                .path("questions")
                                .findValuesAsString("standing"))
                .as("no answer of the block is recorded")
                .containsOnly("OPEN");

        final JsonNode taken =
                json(
                        post(
                                ANALYSES + "/" + id + "/questions",
                                "{\"answers\":[" + first + "," + second + "}]}"),
                        200);
        assertThat(taken.path("analysis").path("questions").get(1).path("standing").asString())
                .as("taken without the date")
                .isEqualTo("ANSWERED");
    }

    // Harm: a heading or an open code fence in an answer nobody can change refuses every
    // acceptance.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "Yes.\\n## Later\\nNot now. | Yes. ## Later Not now.",
                "Yes.\\n```\\nmake all | Yes. ``` make all"
            })
    void anAnswerOfSeveralLinesIsWrittenAsOneLineSoTheAcceptTakesIt(
            final String words, final String written) throws Exception {
        store.text(
                "AA1", "**What must be true.** It works.\n\n## Operator decisions\n\n- Earlier.\n");
        // An issue of the own repository, which no lane analyzes: the reviewer alone reads it.
        store.place(List.of("AA1"), Map.of("AA1", "project"));
        final String id = started();
        giveAll(id, scopeQuestions());
        json(answered(id, words), 200);

        finished();
        json(accepting(id), 200);

        assertThat(store.texts.getLast().sections())
                .as("the decisions, each one line")
                .singleElement()
                .satisfies(
                        section ->
                                assertThat(section.text().lines().toList())
                                        .contains("- Which? A: First.; " + written));
    }

    @Test
    void aDateBehindAnOpenCodeFenceIsRefusedWhenTheAnswerIsGiven() throws Exception {
        // Harm: the fence hides the date from the check, and the one line written shows it again,
        // so every acceptance is refused.
        final String id = started();
        giveAll(id, scopeQuestions());

        final JsonNode refused = json(answered(id, "Yes.\\n```\\nBy 2026-12-24."), 422);

        assertThat(refused.path("title").asString()).isEqualTo("TextDated");
        assertThat(
                        json(get(ANALYSES + "/" + id), 200)
                                .path("questions")
                                .findValuesAsString("standing"))
                .as("no answer is recorded")
                .containsOnly("OPEN");
    }

    /** Answers every question with its first choice, the last one with the words too. */
    private org.springframework.test.web.servlet.RequestBuilder answered(
            final String id, final String words) throws Exception {
        final List<String> answers = new ArrayList<>();
        json(get(ANALYSES + "/" + id), 200)
                .path("questions")
                .forEach(
                        question ->
                                answers.add(
                                        "{\"question\":\""
                                                + question.path("key").asString()
                                                + "\",\"choice\":\"a\""));
        return post(
                ANALYSES + "/" + id + "/questions",
                "{\"answers\":[" + String.join("},", answers) + ",\"words\":\"" + words + "\"}]}");
    }

    @Test
    void usageOverTheBoundStopsEveryTask() throws Exception {
        // Harm: an analysis spends past its bound.
        final String id = started();
        records.clear();
        records.add(record("task-1", 70_000_000L));
        records.add(record("task-2", 60_000_000L));

        service.tick(List.of("project"));

        assertThat(asked("Stop").stream().map(stop -> stop.get("task")).toList())
                .as("every task stopped")
                .containsExactlyInAnyOrder("task-1", "task-2");
        final JsonNode analysis = json(get(ANALYSES + "/" + id), 200);
        assertThat(analysis.path("state").asString()).isEqualTo("STOPPED");
        assertThat(analysis.path("stoppedBy").asString()).isEqualTo("USAGE");
    }

    @Test
    void anAgentsRequestWithoutCountsStopsNoAnalysisAndCountsAsAnAverageOne() throws Exception {
        // Harm: one request that broke off stops every agent of an analysis after three looks.
        final String id = started();
        records.clear();
        records.add(record("task-1", new TaskTokens(9_000_000L, 9, 0)));
        records.add(record("task-2", new TaskTokens(1_000_000L, 2, 1)));

        for (int look = 0; look < 3; look++) {
            service.tick(List.of("project"));
        }

        assertThat(asked("Stop")).as("no task stopped").isEmpty();
        final JsonNode analysis = json(get(ANALYSES + "/" + id), 200);
        assertThat(analysis.path("state").asString()).isEqualTo("RUNNING");
        assertThat(analysis.path("usage").asLong())
                .as("ten counted, one estimated")
                .isEqualTo(11_000_000L);
    }

    @Test
    void aResultFileNotFoundIsAnsweredAsFound() throws Exception {
        // Harm: an agent whose result file is missing looks as if it still worked.
        final String id = started();
        porelo.answers(
                call ->
                        "Result".equals(call.method())
                                ? Map.of("state", "none", "found", "missing")
                                : answer(call));

        service.tick(List.of("project"));

        final JsonNode analysis = json(get(ANALYSES + "/" + id), 200);
        assertThat(analysis.path("agents").findValuesAsString("found"))
                .as("each agent's file")
                .containsOnly("missing");
    }

    @Test
    void withoutTheHomeserverEveryAnalysisPathIsRefusedAndNothingStarts() throws Exception {
        // Harm: agents start an analysis whose chat cannot be had.
        installation.set(Installation.Fact.homeserverMissing());

        final JsonNode refused = json(post(ANALYSES, made()), 403);
        final JsonNode read = json(get(ANALYSES + "/a1"), 403);

        assertThat(refused.path("title").asString()).isEqualTo("AnalysisNeedsChat");
        assertThat(read.path("title").asString()).isEqualTo("AnalysisNeedsChat");
        assertThat(porelo.asked).as("Porelo never asked").isEmpty();
    }

    @Test
    void anUnknownAnalysisIsNotFound() throws Exception {
        // Harm: a mistyped id answers another analysis.
        final JsonNode refused = json(get(ANALYSES + "/a-none"), 404);

        assertThat(refused.path("title").asString()).isEqualTo("NoAnalysis");
    }

    @Test
    void anOpenAnalysisNamesEachOpenIssueOfItsStoryNobodyAnalyzes() throws Exception {
        // Harm: the planner knows that nobody analyzes an issue, and the person accepts unaware.
        store.place(List.of("AA1", "AA2"), Map.of("AA2", "project"));
        final String id = started();
        assertThat(notAnalyzed(id)).as("the own repository's").containsExactly("AA2");

        store.place(List.of("AA1", "AA2", "AA3"), Map.of("AA2", "project"));

        assertThat(notAnalyzed(id)).as("and one added since").containsExactly("AA2", "AA3");
        store.place(List.of("AA1", "AA3"), Map.of());
        assertThat(notAnalyzed(id)).as("not one that left its story").containsExactly("AA3");
        store.storyGone = true;
        store.place(List.of("AA1", "AA3"), Map.of());
        assertThat(notAnalyzed(id)).as("a story gone is left out, no error").isEmpty();
        store.storyGone = false;
        store.place(List.of("AA1", "AA3"), Map.of());
        service.end("project", id);
        assertThat(notAnalyzed(id)).as("none once ended").isEmpty();
    }

    private List<String> notAnalyzed(final String id) throws Exception {
        final List<String> named = new ArrayList<>();
        json(get(ANALYSES + "/" + id), 200)
                .path("notAnalyzed")
                .forEach(issue -> named.add(issue.asString()));
        return named;
    }

    @Test
    void theStreamSendsAnOpenAnalysisAgainOnceTheBoardAloneChangedWhatItNames() throws Exception {
        // Harm: the open page goes on saying that every issue is analyzed after one was added.
        final String id = started();
        final MockHttpServletResponse stream =
                mvc.perform(get("/projects/project/events")).andReturn().getResponse();
        await(stream, "\"analysis\":\"" + id + "\"");

        store.place(List.of("AA1", "AA2", "AA3", "AA4"), Map.of());
        store.text("AA4", "Added.");
        changes.saved("project");

        await(stream, "\"notAnalyzed\":[\"AA4\"]");
        assertThat(stream.getContentAsString())
                .as("the analysis with the issue added")
                .contains("\"notAnalyzed\":[\"AA4\"]");
    }

    private static void await(final MockHttpServletResponse stream, final String words)
            throws Exception {
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!stream.getContentAsString().contains(words) && System.nanoTime() < until) {
            Thread.sleep(20);
        }
    }

    @Test
    void theStreamSendsAnAnalysisAfterItsFirstBoard() throws Exception {
        // Harm: the window shows an analysis it never hears of, or misses its change.
        final String id = started();

        final MockHttpServletResponse stream =
                mvc.perform(get("/projects/project/events")).andReturn().getResponse();
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!stream.getContentAsString().contains("\"analysis\":\"" + id + "\"")
                && System.nanoTime() < until) {
            Thread.sleep(20);
        }

        final String body = stream.getContentAsString();
        assertThat(body).as("the analysis event").contains("event:analysis");
        assertThat(body.indexOf("event:analysis"))
                .as("after the first board")
                .isGreaterThan(body.indexOf("event:board"));
        assertThat(body).as("the analysis itself").contains("\"analysis\":\"" + id + "\"");
    }

    @Test
    void aStockWhoseKeysFitNoLaneIsRefusedWithTheRelease() throws Exception {
        // Harm: agents start on keys released for another repository and fail one by one, while
        // the person is told nothing is missing.
        store.place(List.of("AA1", "AA2", "AA3"), Map.of("AA3", "beta"));
        final String id = madeId();
        keysLeft.set(3);
        keysRelease.set(Map.of("repositories", List.of("alpha"), "wholeProject", true));

        final JsonNode refused = json(post(ANALYSES + "/" + id + "/start", ""), 409);

        assertThat(refused.path("title").asString())
                .as("three keys, none for lane beta")
                .isEqualTo("AnalysisKeysNotReleased");
        assertThat(refused.path("parameters").path("release").path("releaseRepositories"))
                .as("the release names both lanes' repositories")
                .extracting(each -> each.path("repository").asString())
                .containsExactly("alpha", "beta");
        assertThat(methods()).as("no Start").doesNotContain("Start");

        keysRelease.set(Map.of("repositories", List.of("alpha", "beta"), "wholeProject", true));
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        assertThat(asked("Start")).as("keys that fit every lane start them").hasSize(3);
    }

    @Test
    void anAnalysisIsReleasedAndStartedByPorelosKeysWhereTheForgeCallsTheRepositoriesOtherwise()
            throws Exception {
        // Harm: the window releases a repository Porelo does not know, or another one, so the
        // analysis never starts; or a lane reads another repository than its issues'.
        store.named =
                List.of(
                        new ProjectRepository("porelo-project", "project"),
                        new ProjectRepository("alpha", "core"),
                        new ProjectRepository("beta", "alpha"));
        store.place(List.of("AA1"), Map.of());
        final JsonNode made = json(post(ANALYSES, made()), 200);
        final String id = made.path("analysis").asString();
        assertThat(made.path("release").path("releaseRepositories"))
                .extracting(each -> each.path("repository").asString())
                .containsExactly("core");

        keysRelease.set(Map.of("repositories", List.of("alpha"), "wholeProject", true));
        assertThat(json(post(ANALYSES + "/" + id + "/start", ""), 409).path("title").asString())
                .as("released for beta, which Porelo calls alpha")
                .isEqualTo("AnalysisKeysNotReleased");

        keysRelease.set(Map.of("repositories", List.of("core"), "wholeProject", true));
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        assertThat(asked("Start"))
                .filteredOn(start -> start.containsKey("repository"))
                .extracting(start -> start.get("repository"))
                .as("the lane")
                .containsExactly("core");
    }

    @Test
    void theStockOfAnAcceptedAnalysisIsEndedAgainUntilPoreloAnswers() throws Exception {
        // Harm: the keys of an accepted analysis stay usable for good since Porelo restarted just
        // then.
        final String id = started();
        giveAll(id, analysesOf("Do it.", "Do this.", "Do that."));
        unansweredEnds.set(2);

        json(accepting(id), 200);

        assertStockIsAskedUntilItsThirdEnd(id);
    }

    @Test
    void theStockOfAnEndedAnalysisIsEndedAgainUntilPoreloAnswers() throws Exception {
        // Harm: the keys of a deleted draft's analysis stay usable for good since Porelo restarted
        // just then.
        final String id = started();
        unansweredEnds.set(2);

        service.end("project", id);

        assertStockIsAskedUntilItsThirdEnd(id);
    }

    @Test
    void anEndOfThePersonStopsTheAgentsEndsTheStockAndLeavesNoOpenAnalysis() throws Exception {
        // Harm: the button does nothing, or keys nobody uses stay released.
        final String id = started();
        assertThat(json(get(ANALYSES + "/" + id), 200).path("endable").asBoolean())
                .as("offered")
                .isTrue();

        final JsonNode ended = json(post(ANALYSES + "/" + id + "/end", ""), 200);

        assertThat(ended.path("state").asString()).isEqualTo("ENDED");
        assertThat(ended.has("standing")).as("no need of the person any more").isFalse();
        assertThat(ended.path("endable").asBoolean()).isFalse();
        assertThat(asked("Stop")).as("each agent's task").hasSize(2);
        assertThat(asked("EndStock"))
                .singleElement()
                .satisfies(
                        end -> assertThat(end.get("purpose")).isEqualTo("planner/analysis/" + id));
        assertThat(service().open("project")).as("nor after a restart").isEmpty();
        assertThat(store.texts).as("no issue written").isEmpty();
        assertNotEndable(id);
    }

    @Test
    void anAnalysisOfAStartedStoryIsNotEndedByItself() throws Exception {
        // Harm: the story's run waits for an analysis that is gone.
        final String id = acceptableOfAStart();

        assertNotEndable(id);

        assertThat(asked("Stop")).as("nothing stopped").isEmpty();
        assertThat(asked("EndStock")).as("its keys stay").isEmpty();
    }

    private void assertNotEndable(final String id) throws Exception {
        assertThat(json(get(ANALYSES + "/" + id), 200).path("endable").asBoolean()).isFalse();
        final JsonNode refused = json(post(ANALYSES + "/" + id + "/end", ""), 409);
        assertThat(refused.path("title").asString()).isEqualTo("AnalysisRefused");
        assertThat(refused.path("parameters").path("code").asString()).isEqualTo("NOT_ENDABLE");
    }

    private StockEnds stocks() {
        return new StockEnds(new PoreloKeyStocks(porelo, name -> RepositoryKeys.of(store.board())));
    }

    /** A service over the same journals and board, as a planner started anew has it. */
    private AnalysisService service() {
        return new AnalysisService(
                projects,
                changes,
                BoardService.of(
                        projects.tracker(),
                        changes,
                        CommandQueues.DIRECT,
                        Problems.ITEMS,
                        CallBudget.DEFAULT),
                ports,
                clock);
    }

    // Harm: keys nobody needs any more can still start agents for days.
    @Test
    void theStockOfAnEndedAnalysisIsEndedAfterARestart() throws Exception {
        final String id = started();
        final String running = started();
        unansweredEnds.set(1);
        service.end("project", id);
        assertThat(asked("EndStock")).as("asked, and not answered").hasSize(1);
        stocks = stocks();

        final AnalysisService restarted = service();
        restarted.tick(List.of("project"));
        restarted.tick(List.of("project"));

        assertThat(asked("EndStock"))
                .as("asked once more, and never for the running one " + running)
                .hasSize(2)
                .allSatisfy(
                        end -> assertThat(end.get("purpose")).isEqualTo("planner/analysis/" + id));
    }

    // Harm: every restart asks Porelo for the stock of every analysis ever made.
    @Test
    void theStockOfAnAnalysisEndedLongAgoIsNotAskedForAgain() throws Exception {
        final String id = started();
        service.end("project", id);
        stocks = stocks();
        clock.move(Duration.ofHours(169));

        service().tick(List.of("project"));

        assertThat(asked("EndStock")).as("the call of the end alone").hasSize(1);
    }

    /** Porelo answered neither the call nor the first poll, and answers the second. */
    private void assertStockIsAskedUntilItsThirdEnd(final String id) {
        assertThat(asked("EndStock")).as("asked within the call").hasSize(1);
        service.tick(List.of("project"));
        assertThat(asked("EndStock")).as("asked again by the next poll").hasSize(2);
        service.tick(List.of("project"));
        assertThat(asked("EndStock"))
                .as("and by the one after, which Porelo answers")
                .hasSize(3)
                .allSatisfy(
                        end -> assertThat(end.get("purpose")).isEqualTo("planner/analysis/" + id));
        service.tick(List.of("project"));
        assertThat(asked("EndStock")).as("not once it answered").hasSize(3);
    }

    @Test
    void anAcceptWhoseStopFailsEndsTheStockAndTheNextPollStopsTheTask() throws Exception {
        // Harm: an accepted analysis keeps its keys usable, or an agent runs on after it.
        final String id = started();
        giveAll(id, analysesOf("Do it.", "Do this.", "Do that."));
        failingStops.add("task-1");

        final JsonNode accepted = json(accepting(id), 200);

        assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
        assertThat(asked("EndStock")).as("the stock ended all the same").hasSize(1);
        failingStops.clear();
        service.tick(List.of("project"));
        assertThat(asked("Stop"))
                .as("the task left running is stopped by the next poll")
                .filteredOn(stop -> "task-1".equals(stop.get("task")))
                .hasSize(2);
    }

    // -- Helpers --

    private Map<String, Object> answer(final FakePorelo.Asked call) {
        return switch (call.method()) {
            case "StockLeft" -> {
                atCount.getAndSet(() -> {}).run();
                final List<Map<String, Object>> left = new ArrayList<>();
                final Map<String, Object> release = keysRelease.get();
                for (int i = 0; i < keysLeft.get(); i++) {
                    left.add(release == null ? Map.of() : Map.of("release", release));
                }
                yield Map.of("left", left);
            }
            case "Start" -> {
                if (refusesStarts) {
                    throw FakePorelo.refusal("Start", "SignInNeeded", Map.of("agent", "claude"));
                }
                final CountDownLatch held = startsHeld;
                if (held != null) {
                    starting.countDown();
                    try {
                        assertThat(held.await(30, TimeUnit.SECONDS)).as("let go on").isTrue();
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                }
                // Each task's record counts a little, so the usage is read and stays below the
                // bound.
                final String container = "task-" + containers.incrementAndGet();
                records.add(record(container, 1000L));
                yield Map.of("container", container);
            }
            case "Result" -> {
                final String content = results.get(String.valueOf(call.parameters().get("task")));
                yield content == null
                        ? Map.of("state", "none")
                        : Map.of("state", "handed", "content", content);
            }
            case "EndStock" -> {
                if (unansweredEnds.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                    throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered("echo marker");
                }
                yield Map.of();
            }
            // Every task started goes on.
            case "List" ->
                    Map.of(
                            "tasks",
                            java.util.stream.IntStream.rangeClosed(1, containers.get())
                                    .mapToObj(
                                            number ->
                                                    Map.of(
                                                            "name",
                                                            "task-" + number,
                                                            "project",
                                                            "project",
                                                            "running",
                                                            true))
                                    .toList());
            case "Stop" -> {
                if (failingStops.contains(String.valueOf(call.parameters().get("task")))) {
                    throw FakePorelo.refusal("Stop", "Unreachable", Map.of());
                }
                yield Map.of("outcome", "STOPPED");
            }
            default -> Map.of();
        };
    }

    private String made() throws Exception {
        final Board board = store.board();
        final Map<String, String> seen = new LinkedHashMap<>();
        final Story story = board.story("ST1").orElseThrow();
        seen.put(story.id(), story.version().value());
        for (final Issue issue : board.issues()) {
            seen.put(issue.id(), issue.version().value());
        }
        return JSON.writeValueAsString(Map.of("stories", List.of("ST1"), "seen", seen));
    }

    // Harm: an issue of the project's own repository, where no task works, gets a lane started in
    // that repository, which Porelo refuses, so the analysis never starts.
    @Test
    void anIssueOfTheOwnRepositoryIsReadByTheReviewerAndStartsNoTaskThere() throws Exception {
        store.place(List.of("AA1", "AA2"), Map.of("AA2", "project"));

        started();

        assertThat(asked("Start"))
                .as("the alpha lane and the reviewer, none in the own repository")
                .extracting(start -> start.get("repository"), start -> start.get("allRepositories"))
                .containsExactly(tuple("alpha", null), tuple(null, true));
    }

    // Harm: without a reviewer an issue of the own repository is analyzed by a lane Porelo refuses
    // to start there.
    @Test
    void withoutAReviewerTheOwnRepositorysLaneReadsEveryRepository() throws Exception {
        store.place(List.of("AA1", "AA2"), Map.of("AA2", "project"));
        rules = withoutReviewers();

        started();

        assertThat(asked("Start"))
                .as("the alpha lane, and the own repository's lane reading every repository")
                .extracting(start -> start.get("repository"), start -> start.get("allRepositories"))
                .containsExactly(tuple("alpha", null), tuple(null, true));
    }

    // Harm: a start, whose rules need no board, reads it once more than its stories need, so it
    // fails more often while the store reloads its board.
    @Test
    void aStartReadsTheBoardOnlyForTheStoriesItsAgentsAreGiven() throws Exception {
        final String id = madeId();
        final int before = store.reads.get();

        json(post(ANALYSES + "/" + id + "/start", ""), 200);

        assertThat(store.reads.get() - before).as("one read, for the stories").isEqualTo(1);
    }

    @Test
    void theListOfProjectsKnowsAnOpenAnalysisAndItsTasksWithNoBoardReadUntilItIsAccepted()
            throws Exception {
        // Harm: a running analysis nobody sees, since its project's board is not open; or one that
        // stands in the menu for good once the person accepted it.
        final String id = acceptableOfAStart();
        // By this call alone: the change just told is read aside for the streams, whenever that is.
        final int before = store.readsHere.get();

        final List<OpenAnalysis> open =
                java.util.Objects.requireNonNull(service.openAnalyses("project")).stream()
                        .map(AnalysisAnswers::open)
                        .toList();

        assertThat(store.readsHere.get() - before).as("boards read for the list").isZero();
        assertThat(open)
                .as("the one open analysis")
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.analysis()).isEqualTo(id);
                            assertThat(each.stories()).containsExactly("ST1");
                            assertThat(each.standing()).isEqualTo("READY");
                            assertThat(each.tasks())
                                    .as("the task of each agent")
                                    .hasSameSizeAs(asked("Start"));
                            assertThat(each.plan()).as("of no draft").isNull();
                        });

        json(accepting(id), 200);

        assertThat(service.openAnalyses("project")).as("gone once accepted").isEmpty();
    }

    // Harm: an analysis whose own-repository lane reads every repository is released with keys
    // for one repository, or without a key for that lane, so it never starts.
    @Test
    void theReleaseOfAnOwnRepositorysLaneNamesTheWholeProjectAndCountsTheLane() throws Exception {
        store.place(List.of("AA1", "AA2"), Map.of("AA2", "project"));
        rules = withoutReviewers();

        final JsonNode release = json(post(ANALYSES, made()), 200).path("release");

        assertThat(release.path("wholeProject").asBoolean()).as("the whole project").isTrue();
        assertThat(release.path("tasksWanted").asInt())
                .as("the alpha lane and the own one")
                .isEqualTo(2);
    }

    // Harm: a story of the own repository alone, with a reviewer, gets a lane Porelo refuses.
    @Test
    void onlyOwnRepositoryIssuesWithAReviewerGiveTheReviewerAlone() throws Exception {
        store.place(List.of("AA1"), Map.of("AA1", "project"));

        final JsonNode made = json(post(ANALYSES, made()), 200);

        assertThat(made.path("agents"))
                .extracting(agent -> agent.path("name").asString())
                .as("the reviewer alone")
                .containsExactly("Architect");
    }

    /** The test's work rules without a whole-set reviewer. */
    private static Work withoutReviewers() {
        return new Work(
                Map.of(),
                List.of(),
                Map.of("analyst", Roles.ANALYST),
                null,
                new Work.AnalysisRules(
                        null, null, new Work.Lane(Roles.ANALYST, "claude", "opus"), List.of()));
    }

    /** A Start of ST1's work in its analysis state, at the versions the board shows. */
    private String order() {
        return "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\"In analysis\","
                + "\"mode\":\"AGENT\",\"seen\":"
                + Seens.of(store.board())
                + ",\"readingRounds\":1}";
    }

    private String madeId() throws Exception {
        return json(post(ANALYSES, made()), 200).path("analysis").asString();
    }

    private String started() throws Exception {
        final String id = madeId();
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        return id;
    }

    /** The estimation the story's work makes, whose agents give sizes, started. */
    private String estimation() throws Exception {
        rules = asking(org.fuin.porelo.planner.core.WorkRule.Result.ESTIMATE);
        final String id = ordered(order());
        json(post(ANALYSES + "/" + id + "/start", ""), 200);
        return id;
    }

    /** An analysis whose end time stopped it. */
    private String stoppedByTime() throws Exception {
        final String id = started();
        clock.move(Duration.ofHours(2));
        service.tick(List.of("project"));
        assertThat(json(get(ANALYSES + "/" + id), 200).path("state").asString())
                .as("stopped by its end")
                .isEqualTo("STOPPED");
        return id;
    }

    /** Each agent hands in the same result with the member given, and the poll takes it. */
    private void giveAll(final String id, final String member) throws Exception {
        for (final Map<String, Object> start : asked("Start")) {
            results.put(
                    "task-" + (asked("Start").indexOf(start) + 1),
                    "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,"
                            + (member.contains("\"questions\"")
                                    ? "\"state\":\"ASKING\","
                                    : "\"state\":\"DONE\",")
                            + member
                            + "}");
        }
        service.tick(List.of("project"));
        assertThat(
                        json(get(ANALYSES + "/" + id), 200).path("points").size()
                                + json(get(ANALYSES + "/" + id), 200).path("questions").size())
                .as("the results taken")
                .isPositive();
    }

    /** Each agent hands its result in again as finished, once its questions are answered. */
    private void finished() {
        results.replaceAll((task, result) -> result.replace("\"ASKING\"", "\"DONE\""));
        service.tick(List.of("project"));
    }

    /** Accepts the analysis with each point the person has not decided, as they are shown it. */
    private org.springframework.test.web.servlet.RequestBuilder accepting(final String id)
            throws Exception {
        return accepting(id, List.of());
    }

    /** Accepts it as above, with the keys of the changed parts the person said yes to. */
    private org.springframework.test.web.servlet.RequestBuilder accepting(
            final String id, final List<String> changed) throws Exception {
        final List<String> undecided = new ArrayList<>();
        for (final JsonNode point : json(get(ANALYSES + "/" + id), 200).path("points")) {
            final String standing = point.path("standing").asString();
            if (!point.path("blocks").asBoolean(false)
                    && (standing.equals("OPEN") || standing.equals("IN_DISCUSSION"))) {
                undecided.add(point.path("key").asString());
            }
        }
        return post(
                ANALYSES + "/" + id + "/accept",
                JSON.writeValueAsString(
                        changed.isEmpty()
                                ? Map.of("undecided", undecided)
                                : Map.of("undecided", undecided, "changed", changed)));
    }

    /** Answers each point of the id, which both agents may give. */
    private void rejected(final String id, final String point) throws Exception {
        for (final JsonNode each : json(get(ANALYSES + "/" + id), 200).path("points")) {
            if (each.path("id").asString().equals(point)) {
                json(
                        post(
                                ANALYSES + "/" + id + "/answer",
                                "{\"point\":\""
                                        + each.path("key").asString()
                                        + "\",\"answer\":\"REJECT\",\"reason\":\"No.\"}"),
                        200);
            }
        }
    }

    /** The answer to a request sent beside the test. */
    private CompletableFuture<MockHttpServletResponse> aside(
            final org.springframework.test.web.servlet.RequestBuilder request) {
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        return mvc.perform(request).andReturn().getResponse();
                    } catch (final Exception failed) {
                        throw new IllegalStateException(failed);
                    }
                },
                command -> Thread.ofVirtual().start(command));
    }

    /** The texts written that change an issue's Operator decisions. */
    private List<TextEdit> decisions() {
        return store.texts.stream().filter(edit -> !edit.sections().isEmpty()).toList();
    }

    private String key(final String id, final String point) throws Exception {
        for (final JsonNode each : json(get(ANALYSES + "/" + id), 200).path("points")) {
            if (each.path("id").asString().equals(point)) {
                return each.path("key").asString();
            }
        }
        throw new AssertionError("no point " + point);
    }

    private static String analysisOf(final String id, final String issue) {
        return "\"issues\":[{\"id\":\""
                + id
                + "\",\"issue\":\""
                + issue
                + "\",\"plan\":\"Do it.\",\"size\":\"M\",\"estimate\":90,\"toCheck\":[\"x\"]}]";
    }

    /** An analysis of each of the three issues, with the plans given. */
    private static String analysesOf(final String... plans) {
        final List<String> all = new ArrayList<>();
        for (int at = 1; at <= plans.length; at++) {
            all.add(
                    "{\"id\":\"i"
                            + at
                            + "\",\"issue\":\"AA"
                            + at
                            + "\",\"plan\":\""
                            + plans[at - 1].replace("\n", "\\n")
                            + "\",\"size\":\"M\",\"estimate\":90,\"toCheck\":[]}");
        }
        return "\"issues\":[" + String.join(",", all) + "]";
    }

    /** Two SCOPE findings of AA1, each with the question to the person that carries it. */
    private static String scopeQuestions() {
        final List<String> findings = new ArrayList<>();
        final List<String> questions = new ArrayList<>();
        for (final String at : List.of("1", "2")) {
            findings.add(
                    "{\"id\":\"f"
                            + at
                            + "\",\"kind\":\"SCOPE\",\"issues\":[\"AA1\"],"
                            + "\"text\":\"No order names it.\",\"blocks\":true}");
            final String question = question("q" + at);
            questions.add(
                    question.substring("\"questions\":[".length(), question.length() - 1)
                            .replace(
                                    "\"text\":\"Which?\"",
                                    "\"finding\":\"f" + at + "\",\"text\":\"Which?\""));
        }
        return "\"findings\":["
                + String.join(",", findings)
                + "],\"questions\":["
                + String.join(",", questions)
                + "]";
    }

    private static List<String> reasons(final JsonNode refused) {
        final List<String> reasons = new ArrayList<>();
        refused.path("parameters").path("reasons").forEach(each -> reasons.add(each.asString()));
        return reasons;
    }

    private static String finding(final String id, final boolean blocks) {
        return "\"findings\":[{\"id\":\""
                + id
                + "\",\"kind\":\"CONTRACT\",\"issues\":[\"AA1\",\"AA2\"],"
                + "\"text\":\"They disagree.\",\"blocks\":"
                + blocks
                + "}]";
    }

    private static String newIssue(final String id) {
        return "\"proposals\":[{\"id\":\""
                + id
                + "\",\"kind\":\"SIZE\",\"issue\":\"AA2\",\"text\":\"Larger.\",\"size\":\"L\"}]";
    }

    private static String question(final String id) {
        return "\"questions\":[{\"id\":\""
                + id
                + "\",\"text\":\"Which?\",\"example\":\"Like this.\",\"issues\":[\"AA1\"],"
                + "\"choices\":[{\"id\":\"a\",\"text\":\"A\",\"line\":\"First.\",\"recommended\":true},"
                + "{\"id\":\"b\",\"text\":\"B\",\"line\":\"Second.\"}]}]";
    }

    private static TaskRecord record(final String task, final long tokens) {
        return record(task, new TaskTokens(tokens, 1, 0));
    }

    private static TaskRecord record(final String task, final TaskTokens tokens) {
        return new TaskRecord(
                        task, task, "project", null, List.of(), START, null, null, List.of(), null,
                        null, null, null)
                .withTokens(tokens);
    }

    private List<Map<String, Object>> asked(final String method) {
        return porelo.asked.stream()
                .filter(call -> call.method().equals(method))
                .map(FakePorelo.Asked::parameters)
                .toList();
    }

    private List<String> methods() {
        return porelo.asked.stream().map(FakePorelo.Asked::method).toList();
    }

    private static org.springframework.test.web.servlet.RequestBuilder post(
            final String path, final String body) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType("application/json")
                .content(body)
                .with(PersonCalls.mvc());
    }

    private JsonNode json(
            final org.springframework.test.web.servlet.RequestBuilder request, final int status)
            throws Exception {
        final MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    private static org.springframework.test.web.servlet.RequestBuilder get(final String path) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .with(PersonCalls.mvc());
    }

    /** A clock the test moves. */
    private static final class MovingClock extends Clock {
        private volatile Instant now = START;

        void move(final Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Keeps the analyses' events in memory. */
    private static final class MemoryJournal implements Journal {
        private final Map<String, List<Event>> events = new LinkedHashMap<>();

        @Override
        public synchronized void append(final String analysis, final Event event) {
            // Through the codec, so what is kept is what a file would give back.
            events.computeIfAbsent(analysis, any -> new ArrayList<>())
                    .add(AnalysisCodec.read(AnalysisCodec.write(event)));
        }

        @Override
        public synchronized List<String> analyses() {
            return List.copyOf(events.keySet());
        }

        @Override
        public synchronized List<Event> events(final String analysis) {
            return List.copyOf(events.getOrDefault(analysis, List.of()));
        }

        @Override
        public String text(final Result.Point point) {
            return AnalysisCodec.text(point);
        }

        @Override
        public String text(final Result.Question question) {
            return AnalysisCodec.text(question);
        }
    }

    /** A board of one story whose writes are kept, and whose moves stand. */
    private static final class Store implements PlanningStore {
        final List<TextEdit> texts = new CopyOnWriteArrayList<>();
        final List<Fields> fields = new CopyOnWriteArrayList<>();

        /** The issue a warning holds back, shown from the next place on. */
        volatile @Nullable String held;

        /** Whether a warning holds the story back, as one of an unknown state does. */
        volatile boolean storyHeld;

        /** The issue whose text is refused as changed since. */
        volatile @Nullable String refusedText;

        /** What happens right after a text is written. */
        volatile Runnable afterText = () -> {};

        /** What happens once, after a text edit is built on the board read and before its write. */
        volatile Runnable atEdit = () -> {};

        /** Whether the next save is refused as changed since, once. */
        volatile boolean refuseSave;

        private final Map<String, String> states = new ConcurrentHashMap<>();
        private final Map<String, String> bodies = new ConcurrentHashMap<>();
        private final Map<String, List<String>> waits = new ConcurrentHashMap<>();

        /** The blockers written. */
        final List<List<String>> blockers = new CopyOnWriteArrayList<>();

        private int readsLeft;
        private Runnable afterRead = () -> {};
        private volatile List<String> ids;
        private volatile Map<String, String> repositories = Map.of();
        private volatile Board current;

        /** How many finished issues of size M the board holds beside, from the next place on. */
        private volatile int finished;

        /** Whether the board shows no story, from the next place on. */
        volatile boolean storyGone;

        /** The project's repositories, the own one first, shown from the next place on. */
        volatile List<ProjectRepository> named =
                ProjectRepository.named(List.of("project", "alpha", "beta"));

        /** How often the board was read. */
        final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();

        /** How often the calling thread read it. */
        final ThreadLocal<Integer> readsHere = ThreadLocal.withInitial(() -> 0);

        Store(final List<String> ids) {
            this.ids = ids;
            current = built();
        }

        /** Shows the issues named, each in alpha unless the map names its repository. */
        void place(final List<String> ids, final Map<String, String> repositories) {
            this.ids = ids;
            this.repositories = repositories;
            current = built();
        }

        /** Shows so many finished issues of size M beside the story's. */
        void finish(final int count) {
            finished = count;
            current = built();
        }

        /** Gives an issue the text given. */
        void text(final String id, final String text) {
            bodies.put(id, text);
            current = built();
        }

        /** Shows an issue as waiting on the others given. */
        void blockedBy(final String id, final List<String> others) {
            waits.put(id, others);
            current = built();
        }

        /** Runs the step once, right after the board's read with the number given, from now on. */
        synchronized void afterRead(final int number, final Runnable step) {
            readsLeft = number;
            afterRead = step;
        }

        /** Moves every issue as somebody else does. */
        void moved(final String state) {
            List.of("AA1", "AA2", "AA3").forEach(id -> states.put(id, state));
            current = built();
        }

        String state(final String id) {
            return states.getOrDefault(id, "Backlog");
        }

        private Board built() {
            final List<Issue> issues = new ArrayList<>();
            for (final String id : ids) {
                final Issue issue =
                        new Issue(
                                id,
                                repositories.getOrDefault(id, "alpha"),
                                "Issue " + id,
                                state(id),
                                null,
                                waits.getOrDefault(id, List.of()),
                                null,
                                null,
                                bodies.getOrDefault(id, ""),
                                Worker.AGENT,
                                Risk.ORDINARY,
                                null,
                                null);
                issues.add(
                        id.equals(held)
                                ? issue.withWarnings(
                                        List.of(
                                                new Warning(
                                                        Warning.UNKNOWN_WORKER,
                                                        "its worker is unknown",
                                                        java.util.Set.of(Warning.Concern.WORKER))))
                                : issue);
            }
            for (int number = 1; number <= finished; number++) {
                issues.add(
                        new Issue(
                                        "BB" + number,
                                        "alpha",
                                        "Issue AA1",
                                        "Done",
                                        "M",
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        Worker.AGENT,
                                        Risk.ORDINARY,
                                        null,
                                        10.0 * number)
                                .withTokens(1000.0 * number));
            }
            return new Board(
                    new Revision("r" + states.hashCode() + "-" + bodies.hashCode()),
                    new Workflow(
                                    List.of("Backlog", "In analysis", "Done"),
                                    List.of(),
                                    finished == 0 ? List.of() : List.of("Done"))
                            .marked(List.of("In analysis"), null)
                            .withSeed(Map.of("L", 777.0)),
                    storyGone
                            ? List.of()
                            : List.of(
                                    new Story(
                                                    "ST1", "Story", "Backlog", "High", null, ids,
                                                    "", null)
                                            .withWarnings(
                                                    storyHeld
                                                            ? List.of(
                                                                    new Warning(
                                                                            Warning.UNKNOWN_WORKER,
                                                                            "its worker is unknown",
                                                                            java.util.Set.of(
                                                                                    Warning.Concern
                                                                                            .WORKER)))
                                                            : List.of())),
                    issues,
                    named);
        }

        @Override
        public Board board() {
            reads.incrementAndGet();
            readsHere.set(readsHere.get() + 1);
            final Board read = current;
            synchronized (this) {
                if (readsLeft > 0 && --readsLeft == 0) {
                    afterRead.run();
                }
            }
            return read;
        }

        @Override
        public Board refresh() {
            return current;
        }

        @Override
        public Board save(
                final Revision revision, final org.fuin.porelo.planner.store.Writes writes) {
            if (refuseSave) {
                refuseSave = false;
                throw new org.fuin.porelo.planner.store.StoreException.Changed(
                        List.copyOf(writes.issues().keySet()));
            }
            states.putAll(writes.issues());
            current = built();
            return current;
        }

        @Override
        public Board setFields(final Revision revision, final String id, final Fields edit) {
            fields.add(edit);
            return current;
        }

        @Override
        public Board setBlockedBy(
                final Revision revision, final String issue, final List<String> blockedBy) {
            blockers.add(blockedBy);
            blockedBy(issue, blockedBy);
            return current;
        }

        @Override
        public boolean textChanges(final String id, final TextEdit edit) {
            final Runnable step = atEdit;
            atEdit = () -> {};
            step.run();
            return true;
        }

        @Override
        public Board setText(final Revision revision, final String id, final TextEdit edit) {
            if (id.equals(refusedText)) {
                throw new org.fuin.porelo.planner.store.StoreException.Changed(List.of(id));
            }
            texts.add(edit);
            // As the store does, the board holds the save's own change at once.
            final StringBuilder body = new StringBuilder(bodies.getOrDefault(id, ""));
            edit.written()
                    .forEach(
                            (part, text) ->
                                    body.append("\n## ")
                                            .append(part.heading())
                                            .append("\n\n")
                                            .append(text)
                                            .append('\n'));
            text(id, body.toString());
            final Board saved = current;
            afterText.run();
            return saved;
        }
    }
}
