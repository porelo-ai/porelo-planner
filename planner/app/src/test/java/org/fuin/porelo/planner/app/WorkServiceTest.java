package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.planner.StoryWorkProposalRequest;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ShownRun;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Work use cases over the endpoint fixtures' store behavior, without HTTP. */
class WorkServiceTest {
    private Store store;
    private Projects projects;

    /** The work records, for a test that holds one locked. */
    private final WorkRecord workRecords = new WorkRecord(java.util.Map.of(), true);

    private ChangesRegistry changes;
    private WorkService service;
    private final CountDownLatch releasePolls = new CountDownLatch(1);
    private final AtomicInteger reports = new AtomicInteger();

    /** A stop that says nothing of the run it stops. */
    private static final ShownRun NOT_SHOWN = new ShownRun(null, null, null);

    @BeforeEach
    void serve() {
        store = new Store();
        projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work), workRecords);
        projects.put("project", "https://example.org/store.git", null);
        final var scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        if (!releasePolls.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "releasePolls was not counted down within 30 s");
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects.tracker(), Duration.ofHours(1), scheduler);
        projects.onTaskReported(project -> reports.incrementAndGet());
        service = new WorkService(projects, changes);
    }

    @AfterEach
    void close() {
        releasePolls.countDown();
        changes.close();
        projects.forgetAll();
    }

    private Supplier<WorkService.StartBody> start(final Basis seen) {
        return start("Building", seen, null);
    }

    private static Supplier<WorkService.StartBody> start(
            final String to,
            final Basis seen,
            final @Nullable List<WorkService.RepositoryChoice> repositories) {
        return () ->
                new WorkService.StartBody(
                        new PlanRequests.Request(
                                "project", "ST1", to, "AGENT", seen, null, 1, null, null, null,
                                null, null),
                        repositories);
    }

    private String offer() {
        service.orderStoryWork(
                "project", "ST1", start(Basis.of(store.board())), WorkService.FindingsWrite.NONE);
        return projects.work("project").snapshot().runs().get("ST1").offers().getFirst().id();
    }

    @Test
    void anOrderOnAMachineThatLacksAFunctionIsRefusedBeforeItsFindingsAreWritten() {
        // Harm: the person's findings land on an issue for work this machine cannot start, or the
        // run stands though nothing of it can.
        final List<String> written = new java.util.ArrayList<>();
        projects.work("project").functions(() -> java.util.Set.of("TaskControl", "Machine"));

        assertThatThrownBy(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        () ->
                                                new WorkService.StartBody(
                                                        new PlanRequests.Request(
                                                                "project",
                                                                "ST1",
                                                                "Building",
                                                                "AGENT",
                                                                Basis.of(store.board()),
                                                                null,
                                                                1,
                                                                null,
                                                                null,
                                                                null,
                                                                null,
                                                                "The findings."),
                                                        null),
                                        (given, project, issue, seen, edit) -> {
                                            written.add(issue);
                                            throw new AssertionError("findings were written");
                                        }))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.core.WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("FunctionsNotOffered");
                            assertThat(refused.parameters())
                                    .as("every missing function at once")
                                    .isEqualTo(
                                            Map.of(
                                                    "project",
                                                    "project",
                                                    "functions",
                                                    List.of(
                                                            "TaskReports",
                                                            "TaskHistory",
                                                            "TaskCertificates",
                                                            "Projects",
                                                            "Gate")));
                            assertThat(Refusal.work(refused).status())
                                    .as("a conflict with this machine")
                                    .isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        });

        assertThat(written).as("no findings").isEmpty();
        assertThat(projects.work("project").snapshot().runs()).as("no run").isEmpty();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue where it was")
                .isEqualTo("Backlog");
    }

    @Test
    void anOrderWhoseRoleNamesAToolNotReleasedIsRefusedBeforeItsFindingsAreWritten() {
        // Harm: the person's findings land on an issue, or its run stands, for work whose task
        // Porelo will refuse.
        final List<String> written = new java.util.ArrayList<>();
        final Map<String, WorkRule> rules =
                new java.util.LinkedHashMap<>(
                        Roles.withTools(store.work, "Reworking", "planner").rules());
        final WorkRule rework = rules.get("Reworking");
        // A rework from outside its reading takes the person's findings.
        rules.put(
                "Reworking",
                new WorkRule(
                        List.of("Backlog"),
                        rework.done(),
                        rework.then(),
                        rework.blocked(),
                        rework.per(),
                        rework.modes(),
                        rework.order(),
                        rework.models(),
                        rework.role()));
        store.work = new Work(rules, List.of());
        projects.tools(
                new org.fuin.porelo.planner.core.ToolCheck(
                        (project, tools) ->
                                new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer
                                        .NotReleased("planner", "access write")));

        assertThatThrownBy(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        () ->
                                                new WorkService.StartBody(
                                                        new PlanRequests.Request(
                                                                "project",
                                                                "ST1",
                                                                "Reworking",
                                                                "AGENT",
                                                                Basis.of(store.board()),
                                                                null,
                                                                1,
                                                                null,
                                                                null,
                                                                null,
                                                                null,
                                                                "The findings."),
                                                        null),
                                        (given, project, issue, seen, edit) -> {
                                            written.add(issue);
                                            throw new AssertionError("findings were written");
                                        }))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("ToolNotReleased");
                            assertThat(refused.parameters())
                                    .isEqualTo(
                                            Map.of(
                                                    "role",
                                                    store.work
                                                            .rules()
                                                            .get("Reworking")
                                                            .role()
                                                            .name(),
                                                    "server",
                                                    "planner",
                                                    "entry",
                                                    "access write"));
                            assertThat(Refusal.work(refused).status())
                                    .isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        });

        assertThat(written).as("no findings").isEmpty();
        assertThat(projects.work("project").snapshot().runs()).as("no run").isEmpty();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue where it was")
                .isEqualTo("Backlog");
    }

    @Test
    void anOrderAndItsPlansAreJudgedByWhatPoreloDescribesAsThePlannerIsWired(
            @TempDir final java.nio.file.Path state) {
        // Harm: the planner is put together without the reader of Porelo's functions, so every
        // check passes over a machine that lacks one.
        final ScriptedPorelo porelo =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        return Map.of(
                                "functions",
                                List.of(
                                        "TaskControl",
                                        "TaskReports",
                                        "TaskHistory",
                                        "TaskCertificates",
                                        "Projects",
                                        "Machine",
                                        "Messaging",
                                        "TaskFiles"),
                                "protections",
                                List.of());
                    }
                };
        wire(porelo, state);

        assertThatThrownBy(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start(Basis.of(store.board())),
                                        WorkService.FindingsWrite.NONE))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.core.WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("FunctionsNotOffered");
                            assertThat(refused.parameters())
                                    .containsEntry("functions", List.of("Gate"));
                        });
    }

    /** Puts the planner's projects together as its configuration does, over a Porelo. */
    private void wire(final ScriptedPorelo porelo, final java.nio.file.Path state) {
        final var absent =
                new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        changes.close();
        projects.forgetAll();
        projects =
                new StoreConfiguration()
                        .projects(
                                new TrackerProjects(
                                        (project, repository, branch) ->
                                                new TrackerProjects.Opened(store),
                                        workRecords.files(),
                                        new RunnerQueues(),
                                        TrackerTells.atOnce()),
                                absent.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                absent.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockStore.class),
                                workRecords,
                                absent.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                org.fuin.porelo.planner.core.porelo.Installation.READY,
                                org.fuin.porelo.planner.store.files.PrivateFiles.ofSystem(),
                                state.toString(),
                                org.fuin.porelo.planner.core.features.FeatureHolder.none(),
                                porelo);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service = new WorkService(projects, changes);
    }

    // Harm: the planner is put together without the question for a role's tools, or believes a
    // Porelo that dropped them, so work stands whose task lacks what its role names.
    @ParameterizedTest
    @CsvSource({"1.3, planner, access read", "1.2,,"})
    void anOrderWithToolsIsJudgedByPoreloAsThePlannerIsWired(
            final String version,
            final @Nullable String server,
            final @Nullable String entry,
            @TempDir final java.nio.file.Path state) {
        final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        wire(
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        asked.add(method);
                        return switch (method) {
                            case "Info" ->
                                    Map.of(
                                            "contracts",
                                            List.of(
                                                    Map.of(
                                                            "contract",
                                                            "TaskControl",
                                                            "version",
                                                            version)));
                            case "CanStart" -> {
                                if (server == null) {
                                    yield Map.of("ready", true, "outcome", "READY");
                                }
                                throw refusal(
                                        method,
                                        "StartRuleBroken",
                                        Map.of(
                                                "rule",
                                                "toolNotReleased",
                                                "detail",
                                                server + " " + entry));
                            }
                            default ->
                                    Map.of(
                                            "functions",
                                            org
                                                    .fuin
                                                    .porelo
                                                    .planner
                                                    .core
                                                    .porelo
                                                    .NeededFunctions
                                                    .EVERY_RUN
                                                    .stream()
                                                    .toList());
                        };
                    }
                },
                state);
        // The wired planner reads its rules from the project's file; here they are the test's own.
        final org.fuin.porelo.planner.core.ToolCheck wired = projects.tools();
        changes.close();
        projects.forgetAll();
        serve();
        store.work = Roles.withTools(store.work, "Building", "planner");
        projects.tools(wired);
        final Map<String, Object> named = new java.util.LinkedHashMap<>();
        named.put("role", store.work.rules().get("Building").role().name());
        if (server != null) {
            named.put("server", server);
            named.put("entry", entry);
        }

        assertThatThrownBy(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start(Basis.of(store.board())),
                                        WorkService.FindingsWrite.NONE))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("ToolNotReleased");
                            assertThat(refused.parameters()).isEqualTo(named);
                        });
        assertThat(asked).contains("Info").doesNotContain("Start");
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue where it was")
                .isEqualTo("Backlog");
    }

    @Test
    void aCheckIsRefusedWherePoreloHandsNoTaskItsFiles() {
        // Harm: the issues of a check are taken for tasks that are never given their texts.
        final AnalysisStore stages = analysis();
        projects.work("project")
                .functions(
                        () -> {
                            final var offered =
                                    new java.util.HashSet<>(
                                            org.fuin.porelo.planner.core.porelo.NeededFunctions
                                                    .EVERY_RUN);
                            offered.add("Messaging");
                            return offered;
                        });

        assertThatThrownBy(() -> stageOffer(stages))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.core.WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters())
                                        .containsEntry("functions", List.of("TaskFiles")));
    }

    private Report started(final String offer) {
        return new Report(offer, Event.STARTED, "box-" + offer, "workstation", null);
    }

    private Report ended(final String offer, final String answer, final boolean landed) {
        return new Report(
                offer,
                Event.ENDED,
                "box-" + offer,
                "workstation",
                new Ended(
                        Instant.EPOCH.toString(),
                        true,
                        "",
                        answer,
                        0,
                        landed
                                ? List.of(
                                        new NextStep.Landing(
                                                "porelo/build",
                                                "refs/landed/build/porelo/build",
                                                "origin/landed/build/porelo/build",
                                                "0123456789abcdef0123456789abcdef01234567"))
                                : List.of()));
    }

    private static Changes.Frame announced(final Changes.Subscription window) throws Exception {
        final var frame = window.nextFrame(Duration.ZERO);
        assertThat(frame)
                .as("the use case announces its saved board or run generation")
                .isPresent();
        return frame.orElseThrow();
    }

    /**
     * The runs as a follower reads them once it was told that something changed beside the board.
     */
    private Map<String, Run> toldRuns(final Changes.Subscription window) throws Exception {
        assertThat(window.nextTold(Duration.ZERO).told()).as("the change is told").isTrue();
        return projects.work("project").snapshot().runs();
    }

    @Test
    void aStartRecordsItsOffersAndAnnouncesWithoutWritingTheBoard() throws Exception {
        // Harm: the planner starts an offer that is absent from the record or the windows.
        try (var window = changes.subscribe("project")) {
            final String offer = offer();
            assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                    .as("the offered task is kept before it can start")
                    .extracting(Offer::id)
                    .containsExactly(offer);
            assertThat(store.saves).as("an offer changes no planning state").isEqualTo(1);
            assertThat(toldRuns(window))
                    .as("the offered run reaches the window")
                    .containsKey("ST1");
        }
    }

    @Test
    void aStaleStartIsRefusedBeforeAnyOfferCanLeave() {
        // Harm: work based on an older story would replace someone else's plan.
        final Basis old = new Basis(Map.of("ST1", Version.of("earlier", "ST1")));
        assertThat(
                        catchThrowable(
                                () ->
                                        service.orderStoryWork(
                                                "project",
                                                "ST1",
                                                start(old),
                                                WorkService.FindingsWrite.NONE)))
                .as("the story changed since it was seen")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(projects.work("project").snapshot().runs()).as("no offer recorded").isEmpty();
        assertThat(store.saves).as("no state written").isEqualTo(1);
    }

    @Test
    void coresRuleRefusesAnUnavailableTargetWithoutRecordingWork() {
        // Harm: a task would run outside the workflow's working states.
        final var request =
                new PlanRequests.Request(
                        "project",
                        "ST1",
                        "Review",
                        "AGENT",
                        Basis.of(store.board()),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.orderStoryWork(
                                                "project",
                                                "ST1",
                                                () -> new WorkService.StartBody(request, null),
                                                WorkService.FindingsWrite.NONE));
        assertThat(refusal.name())
                .as("core refuses a target that offers no work")
                .isEqualTo("WorkNotAllowed");
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartForAMissingStoryIsToldBeforeItsBodyIsRead() {
        // Harm: a start for a story the board no longer holds would be answered as a bad body,
        // so the window would not learn the story is gone.
        final AtomicInteger read = new AtomicInteger();
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST9",
                                        () -> {
                                            read.incrementAndGet();
                                            throw WorkRefusal.invalidSettings();
                                        },
                                        WorkService.FindingsWrite.NONE));
        assertThat(refused)
                .as("the story is not on the board")
                .isInstanceOf(StoreException.NoSuchStory.class);
        assertThat(read.get()).as("the body is not read for a missing story").isZero();
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartTowardAStateTheWorkflowLacksIsRefusedAsInvalidSettingsBeforeItsVersions() {
        // Harm: a start toward a state no board column shows would be told to look at the board
        // again, as if a newer board would take it.
        final Basis old = new Basis(Map.of("ST1", Version.of("earlier", "ST1")));
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start("Nowhere", old, null),
                                        WorkService.FindingsWrite.NONE));
        assertThat(refused)
                .as("the target is no state of the workflow, whatever the versions seen")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("InvalidSettings"));
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartNamingARoleTheWorkRulesLackIsRefusedAsInvalidSettings() {
        // Harm: a caller could hand a main rights its role does not define.
        final var choice =
                new WorkService.RepositoryChoice(
                        "alpha",
                        List.of("AA1"),
                        "main",
                        "no-such-role",
                        "codex",
                        "model",
                        "Build it.",
                        null);
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start("Building", Basis.of(store.board()), List.of(choice)),
                                        WorkService.FindingsWrite.NONE));
        assertThat(refused)
                .as("the role is not the work rules'")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("InvalidSettings"));
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void anEventWritesTheStoreAndAnnouncesBothTheBoardAndTheReport() throws Exception {
        // Harm: planning and task watches would retain the state from before a task started.
        final String offer = offer();
        try (var window = changes.subscribe("project")) {
            service.taskEvent("project", "build", started(offer));
            assertThat(store.board().issue("AA1").orElseThrow().state())
                    .as("the start reached the store")
                    .isEqualTo("Building");
            assertThat(store.saves).as("the start wrote once").isEqualTo(2);
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the saved state reaches the window")
                    .isEqualTo("Building");
            assertThat(reports.get()).as("the task watch reads again").isEqualTo(1);
        }
    }

    @Test
    void anUnknownEventIsRefusedAndStillTellsTheTaskWatch() {
        // Harm: a foreign offer could move an issue, or a failed report could leave task watches
        // stale.
        final String unknown = java.util.UUID.randomUUID().toString();
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () -> service.taskEvent("project", "build", started(unknown)));
        assertThat(refusal.name())
                .as("the offer is not this project's")
                .isEqualTo("TaskNotAnswered");
        assertThat(store.saves).as("no state written").isEqualTo(1);
        assertThat(reports.get()).as("a refused event still wakes the task watch").isEqualTo(1);
    }

    @Test
    void aStopRejectsAnotherRunAndAnnouncesTheExactRunItStops() throws Exception {
        // Harm: an old stop would cancel a replacement run, or another window would offer
        // follow-ups.
        offer();
        final Run run = projects.work("project").snapshot().runs().get("ST1");
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.stopStoryWork(
                                                "project",
                                                "ST1",
                                                new ShownRun(
                                                        java.util.UUID.randomUUID().toString(),
                                                        null,
                                                        null),
                                                given -> Set.of()));
        assertThat(refusal.name()).as("the window saw another run").isEqualTo("RunChanged");
        assertThat(projects.work("project").snapshot().runs().get("ST1").stopped())
                .as("a stale stop changed nothing")
                .isFalse();
        try (var window = changes.subscribe("project")) {
            service.stopStoryWork(
                    "project", "ST1", new ShownRun(run.id(), null, null), given -> Set.of());
            assertThat(toldRuns(window).get("ST1").stopped())
                    .as("the stop reaches other windows even at the same board revision")
                    .isTrue();
        }
        assertThat(store.saves).as("a stop only changes the run record").isEqualTo(1);
    }

    @Test
    void aStopStopsTheStartedTaskByItsOffersKey() {
        // Harm: stopping the run leaves the task it started running, spending the person's agent.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script().then(new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.Stopped());
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        new TaskHelds(),
                        new org.fuin.porelo.planner.core.RunStops(lookup, stops));

        stopping.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        assertThat(lookup.script().calls())
                .as("the task is found by its offer's key")
                .containsExactly(List.of("project", offer));
        assertThat(stops.script().calls())
                .as("its container is stopped")
                .containsExactly(List.of("project", "box-" + offer));
    }

    @Test
    void aStopLooksTheRunsTasksUpOnceFromTheRunsStartLessTheClockSkew() {
        // Harm: each offer of a run lists Porelo's tasks and reads every record from the epoch.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script().then(new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.Stopped());
        final String began = projects.work("project").snapshot().runs().get("ST1").since();

        stopping(lookup, stops).stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        assertThat(lookup.manyCalls())
                .as("one lookup of the offer's key, from the run's start less the skew")
                .containsExactly(
                        List.of(
                                "project",
                                List.of(offer),
                                Instant.parse(began).minus(PlaceWatch.SKEW)));
    }

    @Test
    void aStopEndsTheRunsKeyStockOnceAndAgainAtTheNextPassWhereItFailed() {
        // Harm: a stopped plan's certified keys stay valid, so its stock is drawn from for ever.
        offer();
        final String run = projects.work("project").snapshot().runs().get("ST1").id();
        final var stocks = new org.fuin.porelo.planner.core.porelo.FakeKeyStocks();
        stocks.ends()
                .then(new org.fuin.porelo.planner.core.porelo.KeyStocks.EndStock.Failed("down"));
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        new TaskHelds(),
                        org.fuin.porelo.planner.core.RunStops.unavailable(),
                        stocks);

        stopping.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());
        stopping.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());
        assertThat(stocks.ends().calls())
                .as("a stop never waits for Porelo: the starter's pass makes the call")
                .isEmpty();
        stopping.stockEnds().pass();
        assertThat(stocks.ends().calls())
                .as("a second stop of the same run asked for nothing more")
                .containsExactly(List.of("project", "planner/" + run));
        stopping.stockEnds().pass();
        stopping.stockEnds().pass();

        assertThat(stocks.ends().calls())
                .as("the failed end is tried again, once, and no more once it is done")
                .containsExactly(
                        List.of("project", "planner/" + run), List.of("project", "planner/" + run));
    }

    @Test
    void aTaskThatHoldsWorkStaysAndItsIssueAsksThePersonWithPorelosWords() {
        // Harm: a held task shown as stopped, so its unpushed work is forgotten.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.HoldsWork(
                                "2 commits never reached the gate"));
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        new TaskHelds(),
                        new org.fuin.porelo.planner.core.RunStops(lookup, stops));

        final var reply = stopping.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        final var issue = reply.work().issues().getFirst();
        assertThat(String.valueOf(issue.reason())).as("the person is asked").isEqualTo("STOP_HELD");
        assertThat(issue.startRefusal().detail())
                .as("Porelo's words reach the person")
                .isEqualTo("2 commits never reached the gate");
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .status())
                .as("the task's offer stays started")
                .isEqualTo("STARTED");
    }

    @Test
    void theFollowTakesAnEndThatCameFromTheRecordsAloneOnce() throws Exception {
        // Harm: with no window connected a task's end is never taken, so the run's next offer
        // never starts; or an end seen twice is saved twice.
        final String offer = offer();
        final Instant began = Instant.parse("2026-11-10T08:00:00Z");
        final java.util.concurrent.atomic.AtomicReference<
                        List<org.fuin.porelo.planner.core.TaskRecord>>
                records = new java.util.concurrent.atomic.AtomicReference<>(List.of());
        final TaskFollower follower =
                new TaskFollower(
                        projects,
                        service,
                        new org.fuin.porelo.planner.app.porelo.PoreloTaskLook(
                                (project, since) -> records.get()),
                        new org.fuin.porelo.planner.core.ResultTaking(
                                new org.fuin.porelo.planner.core.porelo.FakeTaskResults(),
                                AgentTexts::resultFromBytes,
                                service::takeStageResult));
        records.set(
                List.of(
                        new org.fuin.porelo.planner.core.TaskRecord(
                                        "box-" + offer,
                                        "box-" + offer,
                                        "project",
                                        null,
                                        List.of(),
                                        began,
                                        began.plusSeconds(60),
                                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                                        List.of(),
                                        offer)
                                .withClosing(
                                        new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                                new Ended(
                                                        began.plusSeconds(60).toString(),
                                                        true,
                                                        "",
                                                        "Built",
                                                        0),
                                                List.of()))));

        follower.changed("project");
        follower.changed("project");

        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!"ENDED"
                        .equals(
                                projects.work("project")
                                        .snapshot()
                                        .runs()
                                        .get("ST1")
                                        .offers()
                                        .getFirst()
                                        .status())
                && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        follower.close();
        final Offer taken =
                projects.work("project").snapshot().runs().get("ST1").offers().getFirst();
        assertThat(taken.status()).as("the record's end ended the offer").isEqualTo("ENDED");
        assertThat(taken.containerId()).as("bound by the record's task").isEqualTo("box-" + offer);
    }

    private static void until(final java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("the condition did not hold within 10 seconds");
            }
            Thread.sleep(20);
        }
    }

    private TaskFollower followerOver(
            final WorkService through, final org.fuin.porelo.planner.core.TaskRecords reading) {
        return followerOver(through, reading, Duration.ofMillis(20));
    }

    private TaskFollower followerOver(
            final WorkService through,
            final org.fuin.porelo.planner.core.TaskRecords reading,
            final Duration pause) {
        return new TaskFollower(
                projects,
                through,
                new org.fuin.porelo.planner.app.porelo.PoreloTaskLook(reading),
                new org.fuin.porelo.planner.core.ResultTaking(
                        new org.fuin.porelo.planner.core.porelo.FakeTaskResults(),
                        AgentTexts::resultFromBytes,
                        through::takeStageResult),
                pause);
    }

    @Test
    void aChangeThatComesAsThePassesEndIsFollowedByAnotherPass() throws Exception {
        // Harm: a task's start or end goes unseen until the project's next change, so its issue
        // and plan stand still meanwhile.
        offer();
        final AtomicInteger passes = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            passes.incrementAndGet();
                            return List.of();
                        });
        final AtomicInteger ends = new AtomicInteger();
        final CountDownLatch sent = new CountDownLatch(1);
        follower.ending(
                project -> {
                    if (ends.incrementAndGet() == 1) {
                        follower.changed(project);
                        sent.countDown();
                    }
                });
        try {
            follower.changed("project");
            assertThat(sent.await(10, TimeUnit.SECONDS)).as("the passes ended once").isTrue();

            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (passes.get() < 2 && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertThat(passes).as("the pass before the change and the one after it").hasValue(2);
        } finally {
            follower.close();
        }
    }

    @Test
    void aThreadThatEndsLeavesThePassBegunMeanwhileTheOnlyOne() throws Exception {
        // Harm: two passes run over one project at once, so an event of a task is taken twice.
        offer();
        final AtomicInteger passes = new AtomicInteger();
        final CountDownLatch second = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            if (passes.incrementAndGet() == 2) {
                                second.countDown();
                                awaited(release);
                            }
                            return List.of();
                        });
        final AtomicInteger ends = new AtomicInteger();
        follower.ending(
                project -> {
                    if (ends.incrementAndGet() == 1) {
                        // The first thread ends only once the next pass is under way.
                        follower.changed(project);
                        awaited(second);
                    }
                });
        try {
            follower.changed("project");
            awaited(second);
            for (int change = 0; change < 50; change++) {
                follower.changed("project");
                Thread.sleep(10);
            }
            assertThat(passes).as("passes begun while the second one runs").hasValue(2);
        } finally {
            release.countDown();
            follower.close();
        }
    }

    private static void awaited(final CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("not reached within 10 seconds");
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void eachOfManyChangesFromSeveralThreadsIsFollowedByAPassAndNoTwoPassesRunAtOnce()
            throws Exception {
        // Harm: one change of many is dropped, or a thread that ends lets a second pass run beside
        // the one begun meanwhile, so an event is taken twice.
        offer();
        final var clock = new java.util.concurrent.atomic.AtomicLong();
        final var began = new java.util.concurrent.atomic.AtomicLong();
        final AtomicInteger under = new AtomicInteger();
        final AtomicInteger most = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            began.accumulateAndGet(clock.incrementAndGet(), Math::max);
                            most.accumulateAndGet(under.incrementAndGet(), Math::max);
                            java.util.concurrent.locks.LockSupport.parkNanos(3_000_000);
                            under.decrementAndGet();
                            return List.of();
                        });
        // The gap is a few instructions wide, so it is held open for the changes to meet it.
        follower.ending(project -> java.util.concurrent.locks.LockSupport.parkNanos(2_000_000));
        try (var threads = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 60; round++) {
                final List<java.util.concurrent.Callable<Long>> changing = new ArrayList<>();
                for (int sender = 0; sender < 4; sender++) {
                    final long after = (round * 5 + sender * 3) % 10;
                    changing.add(
                            () -> {
                                Thread.sleep(after);
                                final long sent = clock.incrementAndGet();
                                follower.changed("project");
                                return sent;
                            });
                }
                for (final var sent : threads.invokeAll(changing)) {
                    final long change = sent.get();
                    final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (began.get() < change && System.nanoTime() < end) {
                        Thread.sleep(1);
                    }
                    assertThat(began.get())
                            .as("a pass began after each change of round %s", round)
                            .isGreaterThan(change);
                }
            }
        } finally {
            follower.close();
        }
        assertThat(most).as("passes over the project at once").hasValue(1);
    }

    private static org.fuin.porelo.planner.core.TaskRecord recordOf(
            final String offer, final Instant began, final Instant ended) {
        final var record =
                new org.fuin.porelo.planner.core.TaskRecord(
                        "box-" + offer,
                        "box-" + offer,
                        "project",
                        null,
                        List.of(),
                        began,
                        ended,
                        ended == null ? null : org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                        List.of(),
                        offer);
        return ended == null
                ? record
                : record.withClosing(
                        new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                new Ended(ended.toString(), true, "", "Built", 0), List.of()));
    }

    private String statusOf(final String offer) {
        return projects.work("project").snapshot().runs().get("ST1").offers().stream()
                .filter(o -> o.id().equals(offer))
                .findFirst()
                .orElseThrow()
                .status();
    }

    /** The offer's run after its task's end was taken, with the gate answering as given. */
    private Run endedWith(
            final org.fuin.porelo.planner.core.PlaceReviews gate, final AtomicInteger asked)
            throws Exception {
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> List.of(recordOf(offer, began, began.plusSeconds(60))));
        follower.gate(
                (project, place, task) -> {
                    asked.incrementAndGet();
                    assertThat(place)
                            .as("the task's own push is asked for")
                            .isEqualTo(
                                    org.fuin.porelo.planner.core.RunPlace.gate(
                                            null, "box-" + offer));
                    return gate.open(project, place, task);
                });
        follower.changed("project");
        until(() -> statusOf(offer).equals("ENDED"));
        follower.close();
        return projects.work("project").snapshot().runs().get("ST1");
    }

    private static org.fuin.porelo.planner.core.ReviewOpen pushWaits() {
        return new org.fuin.porelo.planner.core.ReviewOpen(
                "a".repeat(40),
                org.fuin.porelo.planner.core.ReviewOpen.Decision.OPEN,
                null,
                null,
                Instant.EPOCH,
                List.of(),
                0,
                0,
                true,
                null,
                "1",
                null);
    }

    @Test
    void aBuildWhoseTaskTheGateKnowsNoPushOfAsksThePerson() throws Exception {
        // Harm: the issue of a task that changed nothing goes to Review by itself.
        final Run run =
                endedWith(
                        (project, place, task) -> {
                            throw new org.fuin.porelo.planner.core.PlaceReviews.Refused(
                                    "PlaceUnreadable", "NoSuchPush");
                        },
                        new AtomicInteger());

        assertThat(run.issues().get("AA1").reason())
                .as("the person is asked")
                .isEqualTo("NOTHING_PUSHED");
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays where its task worked it")
                .isEqualTo("Building");
    }

    @Test
    void aBuildWhosePushWaitsGoesOnAlsoWhereTheGateAnswersOnlyAtTheNextPass() throws Exception {
        // Harm: a gate that did not answer once is taken for no push, or holds the work back.
        final AtomicInteger asked = new AtomicInteger();
        final Run run =
                endedWith(
                        (project, place, task) -> {
                            if (asked.get() == 1) {
                                throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                        "porelod is silent");
                            }
                            return pushWaits();
                        },
                        asked);

        assertThat(asked.get()).as("asked again at the next pass, then no more").isEqualTo(2);
        assertThat(run.issues().get("AA1").needsYou()).as("nobody is asked").isFalse();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the work goes on")
                .isNotEqualTo("Building");
    }

    @Test
    void aBuildWaitsAsLongAsTheGateGivesNoAnswerAndGoesOnOnceItDoes() throws Exception {
        // Harm: the issue of a task that pushed nothing goes on because the gate was silent for
        // long enough; or the log fills at every pass while it is.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final AtomicInteger asked = new AtomicInteger();
        final var answers = new java.util.concurrent.atomic.AtomicBoolean();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> List.of(recordOf(offer, began, began.plusSeconds(60))));
        follower.gate(
                (project, place, task) -> {
                    asked.incrementAndGet();
                    if (!answers.get()) {
                        throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered("silent");
                    }
                    return pushWaits();
                });
        final var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(TaskFollower.class);
        final var lines =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            follower.changed("project");
            for (int pass = 0; pass < TaskFollower.MOST_NO_ANSWERS + 3; pass++) {
                final int before = asked.get();
                follower.changed("project");
                until(() -> asked.get() > before || statusOf(offer).equals("ENDED"));
                until(follower::idle);
            }
            assertThat(statusOf(offer)).as("its end is not taken").isNotEqualTo("ENDED");
            assertThat(store.board().issue("AA1").orElseThrow().state())
                    .as("the issue stays")
                    .isEqualTo("Building");
            assertThat(lines.list.stream().map(e -> e.getFormattedMessage()).toList())
                    .as("the silence is said once")
                    .filteredOn(line -> line.contains("has no answer yet"))
                    .hasSize(1);

            answers.set(true);
            follower.changed("project");
            until(() -> statusOf(offer).equals("ENDED"));
        } finally {
            follower.close();
            logger.detachAppender(lines);
        }
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .issues()
                                .get("AA1")
                                .needsYou())
                .as("nobody is asked")
                .isFalse();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the work goes on")
                .isNotEqualTo("Building");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource({
        "all of it landed,true,APPROVED,true,true",
        "a commit or a changed file is still held,false,APPROVED,true,false",
        "a later push still waits,true,OPEN,false,false",
        "another push landed last,true,APPROVED,false,false"
    })
    void workATaskLeftUnpushedGoesOnOnceWhenAllOfItLandedAndWaitsQuietlyUntilThen(
            final String what,
            final boolean nothingHeld,
            final org.fuin.porelo.planner.core.ReviewOpen.Decision decision,
            final boolean sameCommit,
            final boolean goesOn)
            throws Exception {
        // Harm: a person pushed the work a task had left and it landed, yet its story never goes
        // on and the log fills at every pass; or it goes on while a part is still missing.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final String commit = "b".repeat(40);
        final var record =
                new java.util.concurrent.atomic.AtomicReference<>(
                        leftRecord(offer, began, List.of()));
        final AtomicInteger looks = new AtomicInteger();
        final AtomicInteger asked = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(record.get());
                        });
        follower.leftovers(container -> nothingHeld);
        follower.gate(
                (project, place, task) -> {
                    asked.incrementAndGet();
                    return new org.fuin.porelo.planner.core.ReviewOpen(
                            commit,
                            decision,
                            decision == org.fuin.porelo.planner.core.ReviewOpen.Decision.OPEN
                                    ? null
                                    : sameCommit ? commit : "c".repeat(40),
                            decision == org.fuin.porelo.planner.core.ReviewOpen.Decision.OPEN
                                    ? null
                                    : "main",
                            began,
                            List.of(),
                            0,
                            0,
                            true,
                            null,
                            "v1");
                });
        final var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(TaskFollower.class);
        final var lines =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            follower.changed("project");
            until(() -> statusOf(offer).equals("ENDED"));
            until(follower::idle);
            assertThat(
                            projects.work("project")
                                    .snapshot()
                                    .runs()
                                    .get("ST1")
                                    .issues()
                                    .get("AA1")
                                    .reason())
                    .as("the work left behind asks")
                    .isEqualTo("UNPUSHED");

            record.set(
                    leftRecord(
                            offer,
                            began,
                            List.of(
                                    new org.fuin.porelo.planner.core.NextStep.Landing(
                                            "feature/cart",
                                            "refs/landed/task/feature/cart",
                                            "origin/landed/task/feature/cart",
                                            commit))));
            // Several passes see the same landing.
            for (int pass = 0; pass < 3; pass++) {
                final int before = looks.get();
                follower.changed("project");
                until(() -> looks.get() > before);
                until(follower::idle);
            }
        } finally {
            follower.close();
            logger.detachAppender(lines);
        }

        final Run run = projects.work("project").snapshot().runs().get("ST1");
        assertThat(landed(offer)).as("the landing is taken").isEqualTo(goesOn);
        assertThat(run.issues().get("AA1").needsYou())
                .as("the person is asked")
                .isNotEqualTo(goesOn);
        assertThat(store.board().issue("AA1").orElseThrow().state().equals("Building"))
                .as("the issue stays where its task worked it")
                .isNotEqualTo(goesOn);
        assertThat(run.offers().stream().filter(o -> o.binding().reading()).count())
                .as("readings offered")
                .isEqualTo(goesOn ? 1 : 0);
        assertThat(lines.list.stream().map(e -> e.getFormattedMessage()).toList())
                .as("no pass is refused the landing")
                .noneMatch(line -> line.contains("was not taken"));
        assertThat(asked.get())
                .as("times the gate was asked: once for a landing taken, never while work is held")
                .satisfies(
                        times -> {
                            if (goesOn) {
                                assertThat(times).isEqualTo(1);
                            } else if (!nothingHeld) {
                                assertThat(times).isZero();
                            } else {
                                assertThat(times).isPositive();
                            }
                        });
    }

    @Test
    void aTaskThatPushedNothingGoesOnOnceWhenAPersonPushedItsWorkAndItLanded() throws Exception {
        // Harm: the person pushes the work by hand, yet goes on being asked about it, and its
        // landing is refused at every pass.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final Instant ended = began.plusSeconds(60);
        final String commit = "b".repeat(40);
        final var record =
                new java.util.concurrent.atomic.AtomicReference<>(recordOf(offer, began, ended));
        final var pushed = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(record.get());
                        });
        follower.leftovers(container -> true);
        follower.gate(
                (project, place, task) -> {
                    if (!pushed.get()) {
                        throw new org.fuin.porelo.planner.core.PlaceReviews.Refused(
                                "PlaceUnreadable", "NoSuchPush");
                    }
                    return new org.fuin.porelo.planner.core.ReviewOpen(
                            commit,
                            org.fuin.porelo.planner.core.ReviewOpen.Decision.APPROVED,
                            commit,
                            "main",
                            began,
                            List.of(),
                            0,
                            0,
                            true,
                            null,
                            "v1");
                });
        final var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(TaskFollower.class);
        final var lines =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            follower.changed("project");
            until(() -> statusOf(offer).equals("ENDED"));
            until(follower::idle);
            assertThat(
                            projects.work("project")
                                    .snapshot()
                                    .runs()
                                    .get("ST1")
                                    .issues()
                                    .get("AA1")
                                    .reason())
                    .as("the person is asked")
                    .isEqualTo("NOTHING_PUSHED");

            pushed.set(true);
            record.set(
                    recordOf(offer, began, ended)
                            .withClosing(
                                    new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                            new Ended(ended.toString(), true, "", "Built", 0),
                                            List.of(
                                                    new org.fuin.porelo.planner.core.NextStep
                                                            .Landing(
                                                            "feature/cart",
                                                            "refs/landed/task/feature/cart",
                                                            "origin/landed/task/feature/cart",
                                                            commit)))));
            // Several passes see the same landing.
            for (int pass = 0; pass < 3; pass++) {
                final int before = looks.get();
                follower.changed("project");
                until(() -> looks.get() > before);
                until(follower::idle);
            }
        } finally {
            follower.close();
            logger.detachAppender(lines);
        }

        final Run run = projects.work("project").snapshot().runs().get("ST1");
        assertThat(lines.list.stream().map(e -> e.getFormattedMessage()).toList())
                .as("no pass is refused the landing")
                .noneMatch(line -> line.contains("was not taken"));
        assertThat(landed(offer)).as("the landing is taken").isTrue();
        assertThat(run.issues().get("AA1").needsYou()).as("the question ends").isFalse();
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue goes on")
                .isNotEqualTo("Building");
        assertThat(run.offers().stream().filter(o -> o.binding().reading()).count())
                .as("one reading is offered")
                .isEqualTo(1);
    }

    /** Passes three times over one record and gives the lines the follower logged. */
    private List<String> passedOver(
            final java.util.function.Supplier<org.fuin.porelo.planner.core.TaskRecord> record)
            throws Exception {
        final String commit = "b".repeat(40);
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(record.get());
                        });
        follower.leftovers(container -> true);
        follower.gate(
                (project, place, task) ->
                        new org.fuin.porelo.planner.core.ReviewOpen(
                                commit,
                                org.fuin.porelo.planner.core.ReviewOpen.Decision.APPROVED,
                                commit,
                                "main",
                                Instant.EPOCH,
                                List.of(),
                                0,
                                0,
                                true,
                                null,
                                "v1"));
        final var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(TaskFollower.class);
        final var lines =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            for (int pass = 0; pass < 3; pass++) {
                final int before = looks.get();
                follower.changed("project");
                // A pass reads no record once nothing waits on a task any more.
                final Instant until = Instant.now().plusMillis(500);
                until(() -> looks.get() > before || Instant.now().isAfter(until));
                until(follower::idle);
            }
        } finally {
            follower.close();
            logger.detachAppender(lines);
        }
        return lines.list.stream().map(e -> e.getFormattedMessage()).toList();
    }

    /** A record whose work landed, ended so many seconds after its start as told. */
    private static org.fuin.porelo.planner.core.TaskRecord landedRecord(
            final String offer,
            final Instant began,
            final int seconds,
            final int unpushed,
            final org.fuin.porelo.planner.core.WorkEnds.Declared declared,
            final String answer) {
        final Instant ended = began.plusSeconds(seconds);
        return recordOf(offer, began, ended)
                .withClosing(
                        new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                new Ended(
                                        ended.toString(),
                                        true,
                                        declared == null ? "" : "It waits for a key",
                                        answer,
                                        unpushed,
                                        List.of(),
                                        declared),
                                List.of(
                                        new org.fuin.porelo.planner.core.NextStep.Landing(
                                                "feature/cart",
                                                "refs/landed/task/feature/cart",
                                                "origin/landed/task/feature/cart",
                                                "b".repeat(40)))));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = org.fuin.porelo.planner.core.WorkEnds.Declared.class,
            names = {"BLOCKED", "FAILED"})
    void aTaskResumedAfterItLeftWorkIsJudgedByItsNewestEnd(
            final org.fuin.porelo.planner.core.WorkEnds.Declared declared) throws Exception {
        // Harm: the person resumed the task, it says its work is blocked, and its story goes on
        // all the same by the end before, with that end's words.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        passedOver(() -> leftRecord(offer, began, List.of()));

        final List<String> lines =
                passedOver(() -> landedRecord(offer, began, 80, 0, declared, "Blocked now"));

        assertThat(projects.work("project").snapshot().runs().get("ST1").issues().get("AA1"))
                .as("the person is still asked")
                .satisfies(p -> assertThat(p.reason()).isEqualTo("UNPUSHED"));
        assertThat(store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays")
                .isEqualTo("Building");
        assertThat(lines)
                .as("nothing is refused")
                .noneMatch(line -> line.contains("was not taken"));

        passedOver(() -> landedRecord(offer, began, 100, 0, null, "Done at last"));

        final Run run = projects.work("project").snapshot().runs().get("ST1");
        assertThat(run.issues().get("AA1").needsYou()).as("resumed once more, done").isFalse();
        assertThat(run.offers().getFirst().ended().answer())
                .as("the words of the end it goes on by")
                .isEqualTo("Done at last");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"BLOCKED", "FAILED", "stopped"})
    void aLandingTheRunCannotTakeIsNotOfferedAgainAndAgain(final String how) throws Exception {
        // Harm: a landing that moves nothing any more writes a warning at every pass, for ever.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final boolean stopped = how.equals("stopped");
        if (stopped) {
            passedOver(() -> leftRecord(offer, began, List.of()));
            projects.work("project").stop("ST1");
        }

        final List<String> lines =
                passedOver(
                        () ->
                                landedRecord(
                                        offer,
                                        began,
                                        60,
                                        stopped ? 1 : 0,
                                        stopped
                                                ? null
                                                : org.fuin.porelo.planner.core.WorkEnds.Declared
                                                        .valueOf(how),
                                        "Built"));

        assertThat(statusOf(offer)).as("its end is taken").isEqualTo("ENDED");
        assertThat(landed(offer)).as("its landing moves nothing").isFalse();
        assertThat(lines)
                .as("nothing is refused")
                .noneMatch(line -> line.contains("was not taken"));
    }

    /** A task that finished with one commit left unpushed, and what of its work landed since. */
    private static org.fuin.porelo.planner.core.TaskRecord leftRecord(
            final String offer,
            final Instant began,
            final List<org.fuin.porelo.planner.core.NextStep.Landing> landed) {
        final Instant ended = began.plusSeconds(60);
        return recordOf(offer, began, ended)
                .withClosing(
                        new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                new Ended(ended.toString(), true, "", "Built", 1), landed));
    }

    @Test
    void theFollowReadsBackToBeforeAStartedTasksStartWhateverWasSavedMeanwhile() throws Exception {
        // Harm: an end that came before the planner noted the start is never read, so the run
        // never goes on.
        final String offer = offer();
        final Instant began = Instant.now();
        final List<Instant> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            asked.add(since);
                            return List.of(recordOf(offer, began, null));
                        });

        follower.changed("project");
        until(() -> statusOf(offer).equals("STARTED"));
        follower.changed("project");
        until(() -> asked.size() >= 2);
        follower.close();

        assertThat(asked.getLast())
                .as("the read of a started task reaches back to before its start")
                .isBefore(began);
    }

    @Test
    void theFollowOfAnEndedTaskWaitingForItsLandingReadsBackToBeforeItsEndAndTakesALaterLanding()
            throws Exception {
        // Harm: the person approves the work after the task's run ended, and Porelo writes the
        // landing into the ended record then; a read that starts after that end never sees the
        // record again, so the landing is never taken and the readers never come.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(120);
        final Instant ended = began.plusSeconds(60);
        final List<Instant> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicReference<org.fuin.porelo.planner.core.TaskRecord>
                record =
                        new java.util.concurrent.atomic.AtomicReference<>(
                                recordOf(offer, began, ended));
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            asked.add(since);
                            final var each = record.get();
                            return since == null || !each.endedAt().isBefore(since)
                                    ? List.of(each)
                                    : List.of();
                        });

        follower.changed("project");
        until(() -> statusOf(offer).equals("ENDED"));
        final int before = asked.size();
        record.set(
                new org.fuin.porelo.planner.core.TaskRecord(
                                "box-" + offer,
                                "box-" + offer,
                                "project",
                                null,
                                List.of(),
                                began,
                                ended,
                                org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                                List.of(),
                                offer)
                        .withClosing(
                                new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                        new Ended(ended.toString(), true, "", "Built", 0),
                                        List.of(
                                                new org.fuin.porelo.planner.core.NextStep.Landing(
                                                        "porelo/box-" + offer,
                                                        "refs/porelo/landed/box-"
                                                                + offer
                                                                + "/porelo/box-"
                                                                + offer,
                                                        "origin/landed/box-"
                                                                + offer
                                                                + "/porelo/box-"
                                                                + offer,
                                                        "a".repeat(40))))));
        follower.changed("project");
        until(() -> asked.size() > before && landed(offer));
        follower.close();

        assertThat(asked.getLast())
                .as("the read of an ended task waiting for its landing reaches back before its end")
                .isBeforeOrEqualTo(ended);
        assertThat(landed(offer)).as("the landing written after the end is taken").isTrue();
    }

    @Test
    void anEndedOfferWhoseRecordIsGoneStopsHoldingTheReadOpen() throws Exception {
        // Harm: an ended offer whose record Porelo no longer keeps makes every later pass read
        // ever more of Porelo's records.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        service.taskEvent("project", "build", ended(offer, "Built", false));
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of();
                        });

        follower.changed("project");
        until(() -> looks.get() == 1 && follower.idle());
        follower.changed("project");
        Thread.sleep(300);
        follower.close();

        assertThat(looks.get())
                .as("the settled offer waits on no record, so the next pass reads nothing")
                .isEqualTo(1);
    }

    @Test
    void anEndedOfferWhoseRecordEndedFailedStopsHoldingTheReadOpen() throws Exception {
        // Harm: an ended offer whose task failed makes every later pass read ever more records.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        service.taskEvent("project", "build", ended(offer, "Built", false));
        final Instant began = Instant.now().minusSeconds(120);
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(
                                    new org.fuin.porelo.planner.core.TaskRecord(
                                            "box-" + offer,
                                            "box-" + offer,
                                            "project",
                                            null,
                                            List.of(),
                                            began,
                                            began.plusSeconds(60),
                                            org.fuin.porelo.planner.core.TaskRecord.End.FAILED,
                                            List.of(),
                                            offer));
                        });

        follower.changed("project");
        until(() -> looks.get() == 1 && follower.idle());
        follower.changed("project");
        Thread.sleep(300);
        follower.close();

        assertThat(looks.get())
                .as("the settled offer waits on no record, so the next pass reads nothing")
                .isEqualTo(1);
    }

    @Test
    void theFailedReworkOfATaskSettlesNothingOfTheWorkItsBuildLeftAtTheGate() throws Exception {
        // Harm: the build's push waits at the gate, yet its work is taken as never landing since a
        // later run of its task failed, so its approval is never seen.
        final String build = offer();
        service.taskEvent("project", "build", started(build));
        service.taskEvent("project", "build", ended(build, "Built", false));
        final Instant now = Instant.now();
        assertThat(
                        projects.work("project")
                                .placeRead(
                                        "ST1",
                                        "AA1",
                                        new org.fuin.porelo.planner.core.PlaceRead.Opened(
                                                org.fuin.porelo.planner.core.RunPlace.gate(
                                                        null, "build"),
                                                "build",
                                                new org.fuin.porelo.planner.core.ReviewOpen(
                                                        "a".repeat(40),
                                                        org.fuin.porelo.planner.core.ReviewOpen
                                                                .Decision.OPEN,
                                                        null,
                                                        null,
                                                        now,
                                                        List.of(
                                                                new org.fuin.porelo.planner.core
                                                                        .ReviewOpen.Point(
                                                                        "t1", null, null, "owner",
                                                                        now)),
                                                        0,
                                                        0,
                                                        true,
                                                        null,
                                                        "v1"))))
                .isEqualTo(org.fuin.porelo.planner.core.WorkRun.PlaceOutcome.REWORK);
        final String rework =
                projects.work("project").snapshot().runs().get("ST1").offers().getLast().id();
        service.taskEvent("project", "build", started(rework));
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(
                                    new org.fuin.porelo.planner.core.TaskRecord(
                                            "box-" + build,
                                            "build",
                                            "project",
                                            null,
                                            List.of(),
                                            now.minusSeconds(120),
                                            now.plusSeconds(60),
                                            org.fuin.porelo.planner.core.TaskRecord.End.FAILED,
                                            List.of(),
                                            build));
                        });

        follower.changed("project");
        until(() -> looks.get() > 0 && follower.idle());
        follower.close();

        assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                .filteredOn(offer -> offer.id().equals(build))
                .singleElement()
                .satisfies(
                        offer ->
                                assertThat(offer.ended().neverLands())
                                        .as("its push may still land")
                                        .isNull());
    }

    @Test
    void aBuildWhoseReworkLandedWaitsForNoLandingOfItsOwn() throws Exception {
        // Harm: the build stays waiting to land until its run is over, so the run's keys are never
        // ended and each change reads Porelo's records back to its start.
        final String build = offer();
        service.taskEvent("project", "build", started(build));
        service.taskEvent("project", "build", ended(build, "Built", false));
        final Instant now = Instant.now();
        assertThat(
                        projects.work("project")
                                .placeRead(
                                        "ST1",
                                        "AA1",
                                        new org.fuin.porelo.planner.core.PlaceRead.Opened(
                                                org.fuin.porelo.planner.core.RunPlace.gate(
                                                        null, "build"),
                                                "build",
                                                new org.fuin.porelo.planner.core.ReviewOpen(
                                                        "a".repeat(40),
                                                        org.fuin.porelo.planner.core.ReviewOpen
                                                                .Decision.OPEN,
                                                        null,
                                                        null,
                                                        now,
                                                        List.of(
                                                                new org.fuin.porelo.planner.core
                                                                        .ReviewOpen.Point(
                                                                        "t1", null, null, "owner",
                                                                        now)),
                                                        0,
                                                        0,
                                                        true,
                                                        null,
                                                        "v1"))))
                .isEqualTo(org.fuin.porelo.planner.core.WorkRun.PlaceOutcome.REWORK);
        final String rework =
                projects.work("project").snapshot().runs().get("ST1").offers().getLast().id();
        service.taskEvent("project", "build", started(rework));
        service.taskEvent("project", "build", ended(rework, "Reworked", true));
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(
                                    new org.fuin.porelo.planner.core.TaskRecord(
                                            "box-" + build,
                                            "build",
                                            "project",
                                            null,
                                            List.of(),
                                            now.minusSeconds(120),
                                            now.plusSeconds(60),
                                            org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                                            List.of(),
                                            build));
                        });

        follower.changed("project");
        until(() -> looks.get() > 0 && follower.idle());
        follower.close();

        assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                .filteredOn(offer -> offer.id().equals(build))
                .singleElement()
                .satisfies(
                        offer ->
                                assertThat(offer.ended().neverLands())
                                        .as("its rework carries its work")
                                        .isEqualTo("A later run of its task landed its work."));
    }

    @Test
    void aSettledOffersReasonSurvivesARestartWithNoSecondSettleAndNoReadBackForIt()
            throws Exception {
        // Harm: a restarted planner reads Porelo's records back for an offer whose work never
        // lands, and settles it again, since its reason was only kept in memory.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        service.taskEvent("project", "build", ended(offer, "Built", false));
        final TaskFollower first = followerOver(service, (project, since) -> List.of());

        first.changed("project");
        until(
                () ->
                        projects.work("project")
                                        .snapshot()
                                        .runs()
                                        .get("ST1")
                                        .offers()
                                        .getFirst()
                                        .ended()
                                        .neverLands()
                                != null);
        first.close();
        final String reason =
                projects.work("project")
                        .snapshot()
                        .runs()
                        .get("ST1")
                        .offers()
                        .getFirst()
                        .ended()
                        .neverLands();
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower restarted =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of();
                        });

        restarted.changed("project");
        Thread.sleep(300);
        restarted.close();

        assertThat(looks.get()).as("no read of Porelo's records for a settled offer").isZero();
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .ended()
                                .neverLands())
                .as("the reason of the first settle stands")
                .isEqualTo(reason);
    }

    @Test
    void aReaderThatEndedIsSettledAsLandingNothingThoughItsCloneIsItsOwn() throws Exception {
        // Harm: every pass reads Porelo's records for a reader that may not push, and the keys of
        // its plan are never given back.
        final String build = offer();
        service.taskEvent("project", "build", started(build));
        service.taskEvent("project", "build", ended(build, "Built", true));
        final String reader =
                projects.work("project").snapshot().runs().get("ST1").offers().getLast().id();
        service.taskEvent("project", "read", started(reader));
        service.taskEvent("project", "read", ended(reader, "Findings:", false));
        final Instant began = Instant.now().minusSeconds(120);
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(recordOf(reader, began, began.plusSeconds(60)));
                        });

        follower.changed("project");
        until(() -> looks.get() == 1 && follower.idle());
        follower.close();

        assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                .filteredOn(offer -> offer.id().equals(reader))
                .singleElement()
                .satisfies(
                        offer ->
                                assertThat(offer.ended().neverLands())
                                        .as("settled by its role, which holds no push")
                                        .contains("no right to push"));
    }

    private boolean landed(final String offer) {
        return projects.work("project").snapshot().runs().get("ST1").offers().stream()
                .filter(o -> o.id().equals(offer))
                .map(Offer::ended)
                .anyMatch(e -> e != null && !e.landed().isEmpty());
    }

    @Test
    void aLookThatCouldNotBeReadIsTriedAgainByTheFollowerItselfAfterAPause() throws Exception {
        // Harm: with no window and no other change, an end Porelo answered badly once is never
        // taken.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(60);
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            if (looks.getAndIncrement() == 0) {
                                throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                        "echo marker");
                            }
                            return List.of(recordOf(offer, began, began.plusSeconds(30)));
                        });

        follower.changed("project");

        until(() -> statusOf(offer).equals("ENDED"));
        follower.close();
        assertThat(looks.get()).as("read again without a second change").isGreaterThan(1);
    }

    @Test
    void aChangeEndsThePauseAfterALookThatCouldNotBeRead() throws Exception {
        // Harm: one read that failed lets the planner look at its tasks only minutes later, though
        // Porelo told it of each change.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(60);
        final AtomicInteger looks = new AtomicInteger();
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            if (looks.getAndIncrement() == 0) {
                                throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                        "echo marker");
                            }
                            return List.of(recordOf(offer, began, began.plusSeconds(30)));
                        },
                        Duration.ofHours(1));
        follower.changed("project");
        until(() -> looks.get() == 1 && follower.idle());

        follower.changed("project");

        until(() -> statusOf(offer).equals("ENDED"));
        follower.close();
    }

    @Test
    void aFollowerIsNotIdleWhileAPassTakesAnEventAndIdleAgainBetweenItsPasses() throws Exception {
        // Harm: the planner ends for its update in the middle of a pass that writes a task's event
        // into the work record and moves its issue.
        final String offer = offer();
        final Instant began = Instant.now().minusSeconds(60);
        final java.util.concurrent.CountDownLatch entered =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final TaskFollower follower =
                followerOver(
                        service,
                        (project, since) -> {
                            entered.countDown();
                            try {
                                if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                    throw new IllegalStateException(
                                            "release was not counted down within 30 s");
                                }
                            } catch (final InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                            return List.of(recordOf(offer, began, null));
                        });
        assertThat(follower.idle()).as("before any pass").isTrue();

        follower.changed("project");
        assertThat(entered.await(10, TimeUnit.SECONDS)).as("the pass reads").isTrue();

        assertThat(follower.idle()).as("a pass is under way").isFalse();
        release.countDown();
        until(follower::idle);
        follower.close();
    }

    private WorkService stopping(
            final org.fuin.porelo.planner.core.porelo.FakeTaskLookup lookup,
            final org.fuin.porelo.planner.core.porelo.FakeTaskStops stops) {
        return new WorkService(
                projects,
                changes,
                new TaskHelds(),
                new org.fuin.porelo.planner.core.RunStops(lookup, stops));
    }

    private static final org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task LISTED =
            new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                    "box-x", org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING);

    @Test
    void aStopPorelosAnswerCouldNotBeReadIsSaidOnTheOfferAndAskedAgainWithNoSecondPress()
            throws Exception {
        // Harm: a stop that failed is neither said nor tried again, and the task runs on.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.NotReadable(),
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script().then(new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.Stopped());
        final WorkService through = stopping(lookup, stops);
        final TaskFollower follower = followerOver(through, (project, since) -> List.of());
        through.owingStops(follower::changed);

        through.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        final Offer said =
                projects.work("project").snapshot().runs().get("ST1").offers().getFirst();
        assertThat(said.startRefusal())
                .as("said on the offer")
                .isNotNull()
                .satisfies(r -> assertThat(r.name()).isEqualTo("StopPending"));
        until(() -> !stops.script().calls().isEmpty());
        follower.close();
        assertThat(stops.script().calls())
                .as("the task was stopped by the planner's own second ask")
                .containsExactly(List.of("project", "box-" + offer));
    }

    @Test
    void aTaskWhoseOfferWasVoidedBeforeItsStartWasReportedIsFoundByItsKeyAndStopped() {
        // Harm: a task started but not yet reported runs on unfollowed after the run was stopped.
        final String offer = offer();
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script().then(LISTED);
        stops.script().then(new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.Stopped());

        stopping(lookup, stops).stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .status())
                .as("the offer was voided")
                .isEqualTo("VOID");
        assertThat(stops.script().calls())
                .as("the task its key names is stopped")
                .containsExactly(List.of("project", "box-x"));
    }

    @Test
    void aStartedOfferWhoseKeyNamesNoTaskAnyMoreEndsAsStoppedByThePlanner() {
        // Harm: the stopped run waits for an end that never comes and its lane stays taken.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();

        stopping(lookup, stops).stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        assertThat(statusOf(offer)).as("ended by the planner's own report").isEqualTo("STOPPED");
    }

    @Test
    void aTaskOfAnotherContainerCarryingTheOffersKeyIsNotStoppedAndTheOfferSaysSo() {
        // Harm: any program of the account gives its task an offer's key and gets it stopped.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script().then(LISTED);

        stopping(lookup, stops).stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of());

        assertThat(stops.script().calls()).as("nothing was stopped").isEmpty();
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .startRefusal())
                .as("the offer says so")
                .isNotNull();
    }

    @Test
    void theAssistantsStartRecordsItsOfferAloneAndTheCoreRefusesNoWords() throws Exception {
        // Harm: an assistant whose offer is not recorded is a task like any other, without the
        // rights the person started it for.
        projects.tools(TestProjects.RELEASED);
        final String offer;
        try (var window = changes.subscribe("project")) {
            offer =
                    service.startAssistant("project", "Keep the data.", false, null, null, null)
                            .task()
                            .offer();
            assertThat(projects.work("project").snapshot().boardAssistants())
                    .as("the key the planner knows it by")
                    .containsOnlyKeys(offer);
            assertThat(window.nextFrame(Duration.ZERO))
                    .as("the start announces no board change")
                    .isEmpty();
        }
        assertThat(service.lastAssistant("project"))
                .as("a window opened anew finds the start by its key")
                .isNotNull()
                .satisfies(
                        last -> {
                            assertThat(last.key()).isEqualTo(offer);
                            assertThat(last.state()).isEqualTo("starting");
                        });
        assertThat(
                        catchThrowable(
                                () ->
                                        service.startAssistant(
                                                "project", "", false, null, null, null)))
                .as("no words")
                .isInstanceOf(WorkRefusal.class);
        assertThat(store.saves).as("the start writes no planning state").isEqualTo(1);
    }

    /** The standing tasks named for the work on ST1's repository, or null for none. */
    private @Nullable List<String> named(final ReworkTasks.Judge judge, final Duration limit) {
        service.goingOnIn(new ReworkTasks(judge, limit));
        return service.proposeStoryWork(
                        "project", "ST1", new StoryWorkProposalRequest("Building", null))
                .repositories()
                .getFirst()
                .goesOnIn();
    }

    @Test
    void aProposalNamesTheStandingTasksItsWorkGoesOnInJudgedOutsideTheRecordsLock() {
        // Harm: the window cannot have the task certified before the order, or every save of the
        // project waits while Porelo is asked.
        final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        assertThat(
                        named(
                                (project, story, repository, issues) -> {
                                    // A proposal takes the record's lock, so this waits under it.
                                    projects.work(project).proposed(story, "Building", null);
                                    asked.add(project + " " + story + " " + issues.getFirst());
                                    return List.of("build");
                                },
                                Duration.ofSeconds(10)))
                .as("the task named")
                .containsExactly("build");
        assertThat(asked).as("asked once").containsExactly("project ST1 AA1");
    }

    @Test
    void aProposalStandsWithoutThemWherePoreloFailsOrIsSlowOrNamesNone() {
        // Harm: nobody can start work while Porelo does not answer for a pull request.
        final List<@Nullable List<String>> failed = new ArrayList<>();
        assertThat(
                        catchThrowable(
                                () ->
                                        failed.add(
                                                named(
                                                        (project, story, repository, issues) -> {
                                                            throw new IllegalStateException(
                                                                    "echo marker");
                                                        },
                                                        Duration.ofSeconds(10)))))
                .as("a failed judgment")
                .isNull();
        assertThat(failed).as("no task after a failed judgment").containsOnlyNulls();
        final CountDownLatch never = new CountDownLatch(1);
        assertThat(
                        named(
                                (project, story, repository, issues) -> {
                                    try {
                                        never.await(5, TimeUnit.SECONDS);
                                    } catch (final InterruptedException stopped) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return List.of("late");
                                },
                                Duration.ofMillis(50)))
                .as("a slow one")
                .isNull();
        assertThat(named((project, story, repository, issues) -> List.of(), Duration.ofSeconds(10)))
                .as("no task is left out, not an empty list")
                .isNull();
    }

    @Test
    void aProposalUsesTheCoreRulesAndRecordsNothing() {
        // Harm: merely inspecting work must never cause tasks to be offered.
        assertThat(
                        service.proposeStoryWork(
                                "project", "ST1", new StoryWorkProposalRequest("Building", null)))
                .as("a valid proposal")
                .isNotNull();
        assertThat(
                        catchThrowable(
                                () ->
                                        service.proposeStoryWork(
                                                "project",
                                                "ST1",
                                                new StoryWorkProposalRequest("Review", null))))
                .as("the core rejects unavailable work")
                .isInstanceOf(WorkRefusal.class);
        assertThat(projects.work("project").snapshot().runs())
                .as("no run recorded by a proposal")
                .isEmpty();
    }

    @Test
    void aForeignStageResultIsTakenForNoOfferAndWritesNothing() {
        // Harm: a result of another project's task would write this project's issues.
        final var taken =
                service.takeStageResult(
                        "project",
                        "build",
                        java.util.UUID.randomUUID().toString(),
                        new HandedResults.HandIn(null, "No result.", List.of()));
        assertThat(taken)
                .as("the offer is foreign, so there is no outcome to take")
                .isEqualTo(org.fuin.porelo.planner.core.ResultTaking.Taken.TAKEN);
        assertThat(store.saves).as("no planning write").isEqualTo(1);
    }

    private String stoppedReading() {
        final String build = offer();
        service.taskEvent("project", "build", started(build));
        service.taskEvent("project", "build", ended(build, "Built", true));
        final String reader =
                projects.work("project").snapshot().runs().get("ST1").offers().getLast().id();
        service.taskEvent("project", "read", started(reader));
        service.taskEvent(
                "project",
                "read",
                ended(reader, "Findings:\n1. blocking | - | - | Preserve data", false));
        return reader;
    }

    private PlanRequests.ReadingRequest choice(final int round, final Basis seen) {
        return new PlanRequests.ReadingRequest(
                "ST1", round, "REVIEW_ANYWAY", "", seen, null, null, null);
    }

    @Test
    void aReadingChoiceRejectsStaleRoundsAndVersionsThenWritesAndAnnounces() throws Exception {
        // Harm: a choice made for older findings or an older issue would discard current work.
        final Basis before = Basis.of(store.board());
        stoppedReading();
        final int saved = store.saves;
        final WorkRefusal wrongRound =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.chooseReading(
                                                "project",
                                                "AA1",
                                                choice(2, Basis.of(store.board()))));
        assertThat(wrongRound.name())
                .as("the completed reading changed")
                .isEqualTo("ReadingRoundChanged");
        assertThat(catchThrowable(() -> service.chooseReading("project", "AA1", choice(1, before))))
                .as("the issue changed since it was seen")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(store.saves).as("refused choices wrote nothing").isEqualTo(saved);
        try (var window = changes.subscribe("project")) {
            service.chooseReading("project", "AA1", choice(1, Basis.of(store.board())));
            assertThat(store.board().issue("AA1").orElseThrow().state())
                    .as("the choice reached the store")
                    .isEqualTo("Review");
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the saved choice reaches other windows")
                    .isEqualTo("Review");
        }
    }

    @Test
    void coreRefusesAReadingChoiceBeforeTheReadingStops() {
        // Harm: a choice could discard findings that have not arrived yet.
        offer();
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.chooseReading(
                                                "project",
                                                "AA1",
                                                choice(1, Basis.of(store.board()))));
        assertThat(refusal.name())
                .as("there is no completed stopped reading")
                .isEqualTo("ReadingNotStopped");
        assertThat(store.saves).as("no planning state changed").isEqualTo(1);
    }

    @Test
    void everyWorkWriterWaitsForTheProjectsExistingWriter() throws Exception {
        // Harm: two writers could replace each other's offers or record generations.
        projects.tools(TestProjects.RELEASED);
        final String offer = offer();
        final List<Runnable> writers =
                List.of(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start(Basis.of(store.board())),
                                        WorkService.FindingsWrite.NONE),
                        () -> service.taskEvent("project", "build", started(offer)),
                        () -> service.stopStoryWork("project", "ST1", NOT_SHOWN, given -> Set.of()),
                        () ->
                                service.startAssistant(
                                        "project", "Keep the data.", false, null, null, null),
                        () ->
                                service.chooseReading(
                                        "project", "AA1", choice(1, Basis.of(store.board()))),
                        () ->
                                service.takeStageResult(
                                        "project",
                                        "build",
                                        offer,
                                        new HandedResults.HandIn(null, "No result.", List.of())));
        for (final Runnable writer : writers) {
            final CountDownLatch held = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch entered = new CountDownLatch(1);
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                final var owner =
                        threads.submit(
                                () ->
                                        workRecords
                                                .open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(
                                                        session -> {
                                                            held.countDown();
                                                            try {
                                                                if (!release.await(
                                                                        30,
                                                                        java.util.concurrent
                                                                                .TimeUnit
                                                                                .SECONDS)) {
                                                                    throw new IllegalStateException(
                                                                            "release was not counted down within 30 s");
                                                                }
                                                            } catch (
                                                                    final InterruptedException
                                                                            interrupted) {
                                                                Thread.currentThread().interrupt();
                                                            }
                                                            return true;
                                                        }));
                try {
                    assertThat(held.await(2, TimeUnit.SECONDS))
                            .as("the competing writer holds the lock")
                            .isTrue();
                    final var waiting =
                            threads.submit(
                                    () -> {
                                        entered.countDown();
                                        return catchThrowable(writer::run);
                                    });
                    assertThat(entered.await(2, TimeUnit.SECONDS))
                            .as("the use case is trying to write")
                            .isTrue();
                    assertThat(catchThrowable(() -> waiting.get(100, TimeUnit.MILLISECONDS)))
                            .as("the use case cannot finish while another writer holds the project")
                            .isInstanceOf(TimeoutException.class);
                    release.countDown();
                    waiting.get(2, TimeUnit.SECONDS);
                    owner.get(2, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
            }
        }
    }

    private AnalysisStore analysis() {
        changes.close();
        projects.forgetAll();
        final AnalysisStore stages = new AnalysisStore();
        projects = TestProjects.of(Openers.ruled(() -> stages, () -> stages.work));
        projects.put("project", "https://example.org/store.git", null);
        final var scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        if (!releasePolls.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "releasePolls was not counted down within 30 s");
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects.tracker(), Duration.ofHours(1), scheduler);
        service = new WorkService(projects, changes);
        return stages;
    }

    private String stageOffer(final AnalysisStore stages) {
        final var request =
                new PlanRequests.Request(
                        "project",
                        "ST1",
                        "In analysis",
                        "AGENT",
                        Basis.of(stages.board()),
                        null,
                        1,
                        null,
                        null,
                        null,
                        null,
                        null);
        return service.orderStoryWork(
                        "project",
                        "ST1",
                        () -> new WorkService.StartBody(request, null),
                        WorkService.FindingsWrite.NONE)
                .tasks()
                .getFirst()
                .offer();
    }

    /**
     * A readiness check of AA1: ready, not ready for want of a plan, or with a ready no boolean.
     */
    private HandedResults.HandIn result(final @Nullable Boolean ready) {
        return new HandedResults.HandIn(
                new HandedResults.File(
                        "porelo-stage-result-1",
                        "READINESS",
                        List.of(
                                new HandedResults.Entry(
                                        "AA1",
                                        ready,
                                        Boolean.FALSE.equals(ready) ? List.of("PLAN") : null,
                                        Boolean.FALSE.equals(ready) ? "No plan section." : null))),
                null,
                List.of());
    }

    @Test
    void aStageResultReachesTheStoreOnceAndAnnouncesItsSavedIssues() throws Exception {
        // Harm: the board could show a checked issue without its verdict, or save the same result
        // twice.
        final AnalysisStore stages = analysis();
        final String offer = stageOffer(stages);
        service.taskEvent("project", "analyze", started(offer));
        try (var window = changes.subscribe("project")) {
            final var saved = service.takeStageResult("project", "analyze", offer, result(true));
            final var again = service.takeStageResult("project", "analyze", offer, result(false));
            assertThat(stages.results).as("one result was saved").hasSize(1);
            assertThat(stages.results.getFirst().verdicts().getFirst().reason())
                    .as("the first result stands: ready")
                    .isNull();
            assertThat(List.of(saved, again))
                    .as("each is taken, the second answered from the first outcome")
                    .containsOnly(org.fuin.porelo.planner.core.ResultTaking.Taken.TAKEN);
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the stage's saved state reaches the window")
                    .isEqualTo("Analyzed");
        }
    }

    @Test
    void aStageResultBeforeStartOrWithInvalidFieldsSavesNothing() {
        // Harm: an unstarted task or a malformed result would count an issue checked.
        final AnalysisStore stages = analysis();
        final String offer = stageOffer(stages);
        service.takeStageResult("project", "analyze", offer, result(true));
        assertThat(projects.work("project").snapshot().results())
                .as("a task that has not started leaves no outcome")
                .isEmpty();
        service.taskEvent("project", "analyze", started(offer));
        service.takeStageResult("project", "analyze", offer, result(null));
        assertThat(projects.work("project").snapshot().results().get(offer).status())
                .as("a readiness that says neither ready nor not, recorded as the offer's outcome")
                .isEqualTo(HandedResults.REFUSED);
        assertThat(stages.results).as("no result saved after either refusal").isEmpty();
    }

    @Test
    void anEventOfAStartedOfferRefusesAnotherTaskOrContainer() {
        // Harm: a report could rebind an offer to a different running task.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final int saved = store.saves;
        final WorkRefusal conflict =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.taskEvent(
                                                "project",
                                                "other",
                                                new Report(
                                                        offer,
                                                        Event.STARTED,
                                                        "another-box",
                                                        "workstation",
                                                        null)));
        assertThat(conflict.name())
                .as("an offer is bound to exactly one task and container")
                .isEqualTo("TaskEventConflict");
        assertThat(store.saves)
                .as("a conflicting event changes no planning state")
                .isEqualTo(saved);
    }

    @Test
    void everyRefusedWriteStillAnnouncesTheBoardTheStoreNowHolds() throws Exception {
        // Harm: a write refused after a concurrent board change could leave other windows stale.
        final String offer = offer();
        final List<Runnable> refused =
                List.of(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start(Basis.of(store.board())),
                                        WorkService.FindingsWrite.NONE),
                        () ->
                                service.taskEvent(
                                        "project",
                                        "foreign",
                                        started(java.util.UUID.randomUUID().toString())),
                        () ->
                                service.stopStoryWork(
                                        "project",
                                        "ST1",
                                        new ShownRun(
                                                java.util.UUID.randomUUID().toString(), null, null),
                                        given -> Set.of()),
                        () ->
                                service.chooseReading(
                                        "project", "AA1", choice(1, Basis.of(store.board()))));
        int revision = 10;
        for (final Runnable write : refused) {
            try (var window = changes.subscribe("project")) {
                final Board before = store.current;
                store.current =
                        new Board(
                                new Revision("r" + revision++),
                                before.workflow(),
                                before.stories(),
                                before.issues(),
                                before.repositories());
                assertThat(catchThrowable(write::run))
                        .as("the core refused the write")
                        .isInstanceOf(WorkRefusal.class);
                assertThat(announced(window).board().revision())
                        .as("the refusal's finally still tells the window the current board")
                        .isEqualTo(store.current.revision());
            }
        }
    }

    private static final class AnalysisStore implements PlanningStore {
        /** The project's work rules. */
        private volatile Work work;

        private Board current;
        private final Map<String, String> states = new java.util.LinkedHashMap<>();
        private final List<StageResult> results = new ArrayList<>();
        private int saves;

        /** One issue AA1 in Backlog and a readiness check from it. */
        AnalysisStore() {
            this(
                    "In analysis",
                    new WorkRule(
                            List.of("Backlog"),
                            "Analyzed",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Check {story}: {issues}; {tasks}",
                            Map.of("codex", "model"),
                            Map.of(),
                            WorkRule.Result.READINESS,
                            Roles.forRule(null, WorkRule.Result.READINESS)),
                    List.of("Backlog", "In analysis", "Analyzed", "Finished"),
                    "Backlog",
                    List.of("AA1"));
        }

        AnalysisStore(
                final String working,
                final WorkRule rule,
                final List<String> workflow,
                final String from,
                final List<String> ids) {
            ids.forEach(id -> states.put(id, from));
            work = new Work(Map.of(working, rule), List.of());
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(workflow, List.of(), List.of("Finished"))
                                    .marked(List.of(working), null),
                            List.of(new Story("ST1", "Story", from, "High", null, ids, "", null)),
                            issues(),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        private List<Issue> issues() {
            return states.entrySet().stream()
                    .map(
                            entry ->
                                    new Issue(
                                            entry.getKey(),
                                            "alpha",
                                            "Issue",
                                            entry.getValue(),
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "**What must be true.** It works.",
                                            Worker.AGENT,
                                            Risk.ORDINARY))
                    .toList();
        }

        private void moved(final Map<String, String> to) {
            saves++;
            states.putAll(to);
            current =
                    new Board(
                            new Revision("r" + (saves + 1)),
                            current.workflow(),
                            current.stories(),
                            issues(),
                            current.repositories());
        }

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
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            writes.issues().forEach((id, state) -> to.put(id, state));
            moved(to);
            return current;
        }

        @Override
        public Board saveResult(
                final Revision revision,
                final StageResult result,
                final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable StageEntry
                        stage) {
            results.add(result);
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            result.issues().forEach(issue -> to.put(issue.id(), issue.to()));
            result.verdicts().forEach(verdict -> to.put(verdict.id(), verdict.to()));
            moved(to);
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }

    private static final class Store implements PlanningStore {
        /** The project's work rules. */
        private volatile Work work;

        private Board current;
        private int saves = 1;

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
