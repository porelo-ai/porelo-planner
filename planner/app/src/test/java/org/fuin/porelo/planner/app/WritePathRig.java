package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The planner's calls from HTTP to the tracker as production wires them, over a board of real size:
 * the controllers, the durable work record, the command queue and the call's hold, with an
 * adapter's issue tracker, the project's files and the token helper standing in on one clock.
 */
final class WritePathRig implements AutoCloseable {

    static final int ITEMS = StandInBoard.ITEMS;
    static final int STORIES = StandInBoard.STORIES;
    static final String PROJECT = StandInBoard.PROJECT;
    static final String OWN = StandInBoard.OWN;
    static final List<String> REPOSITORIES = StandInBoard.REPOSITORIES;

    static final JsonMapper JSON = new JsonMapper();

    /** A stop of every task of the project that Porelo refuses as it holds work. */
    private static final org.fuin.porelo.planner.core.RunStops HOLDING =
            new org.fuin.porelo.planner.core.RunStops(
                    (project, key) ->
                            new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                    "box-" + key,
                                    org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING),
                    (project, container) ->
                            new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.HoldsWork(
                                    "2 commits never reached the gate"));

    /** How long the ids of the project's analyses may take before an analysis counts as held. */
    private static final Duration ANALYSIS_LIMIT = Duration.ofSeconds(2);

    /** How long the token and the project's files are held. */
    static final Duration HOLD = Duration.ofSeconds(30);

    /**
     * The store's methods that write to the tracker; naming a task's call is no save of its own.
     */
    private static final java.util.Set<String> SAVES =
            java.util.Set.of(
                    "addUnlistedIssue",
                    "blockTogether",
                    "comment",
                    "correctLabels",
                    "createIdea",
                    "createIssue",
                    "createStoryFromIssues",
                    "save",
                    "saveResult",
                    "setBlockedBy",
                    "setFields",
                    "setStoryIssues",
                    "setText",
                    "write",
                    "writeAlone",
                    "writeTogether");

    /** What one measured call did. */
    record Counts(
            int saves,
            Map<String, Integer> before,
            Map<String, Integer> writes,
            Map<String, Integer> after,
            Map<String, Integer> helpers,
            int locked,
            int analysis,
            long millis,
            Map<String, Integer> looks) {

        @Override
        public String toString() {
            return "saves "
                    + saves
                    + " | before "
                    + words(before)
                    + " | writes "
                    + words(writes)
                    + " | after "
                    + words(after)
                    + " | helpers "
                    + words(helpers)
                    + " | in lock "
                    + locked
                    + " | in analysis "
                    + analysis
                    + " | "
                    + millis
                    + " ms | looks "
                    + words(looks);
        }

        private static String words(final Map<String, Integer> counts) {
            return counts.isEmpty()
                    ? "-"
                    : String.join(
                            ", ",
                            counts.entrySet().stream()
                                    .map(each -> each.getKey() + " " + each.getValue())
                                    .toList());
        }
    }

    /** A call of a test. */
    @FunctionalInterface
    interface Call {
        void run() throws Exception;
    }

    final VirtualClock clock = new VirtualClock();

    /** Open once the reopening under way is done; none is at first. */
    private volatile java.util.concurrent.CountDownLatch opening =
            new java.util.concurrent.CountDownLatch(0);

    /** The project's work rules, read anew at each use; a path may give others first. */
    volatile Work rules = StandInBoard.rules();

    /**
     * The turns of the calls and of the project's worker on the one clock: calls take it shared,
     * the worker alone for each group, so the clock never moves for the worker's write while a
     * call's line is timed, nor for a call while the worker's line is.
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock turns =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    /**
     * Whether the calls leave the turns to the worker, so that a call and the worker's write run
     * beside each other, as they do in the planner.
     */
    private final boolean sideBySide;

    /** Run as each save whose caller waits for it is handed to the queue, before it is taken. */
    volatile Runnable atSubmit = () -> {};

    /** Runs once a batch of moves is judged, before it is queued. */
    volatile Runnable atQueue = () -> {};

    /** The workers of the projects opened before this rig's. */
    private final Set<Thread> otherWorkers = workers();

    private final HeldSavesService saveStates;
    final WorkRecord records;
    final Projects projects;
    final StandInTracker tracker;
    final MockMvc mvc;
    final List<String> helpers = new ArrayList<>();

    /** What the project's opening and first read asked the tracker, in order. */
    final List<StandInTracker.Request> started;

    private final ChangesRegistry changes;

    /** The project's analyses, over a Porelo of the rig's own; no run or draft asks for one. */
    private final AnalysisService analyses;

    /**
     * The labels' reads a first board's answer or a reload began, run by the rig at one point:
     * after the call answered, among what it left running, so where they are counted never depends
     * on a thread's timing.
     */
    private final java.util.Queue<Runnable> labelReads =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private final java.util.concurrent.atomic.AtomicInteger saves =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     */
    WritePathRig(final Path state) {
        this(Map.of("XDG_STATE_HOME", state.toString()), false);
    }

    /**
     * Opens the project as {@link #WritePathRig(Path)} does, its calls and its worker beside each
     * other and the tracker answering one request at a time, as an adapter's one line does. The
     * times on its clock tell nothing, since whoever asks moves it.
     *
     * @param state the folder the work record and the outbox lie in
     * @return the rig
     */
    static WritePathRig sideBySide(final Path state) {
        final WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()), true);
        rig.tracker.answersOneAtATime();
        return rig;
    }

    /**
     * Opens the project and reads its board, the work record and the outbox under the account's
     * folders an environment names.
     *
     * @param environment the planner's environment, which names the account's folders
     */
    WritePathRig(final Map<String, String> environment) {
        this(environment, false);
    }

    /** The queues given, each telling {@link #atSubmit} before it takes a save. */
    private ProjectQueues submitting(final ProjectQueues queues) {
        return (place, store, saved) -> {
            final ProjectQueue queue = queues.queue(place, store, saved);
            return (ProjectQueue)
                    java.lang.reflect.Proxy.newProxyInstance(
                            ProjectQueue.class.getClassLoader(),
                            new Class<?>[] {ProjectQueue.class},
                            (proxy, method, given) -> {
                                if (method.getName().equals("submit")) {
                                    atSubmit.run();
                                } else if (method.getName().equals("queue")) {
                                    atQueue.run();
                                }
                                try {
                                    return method.invoke(queue, given);
                                } catch (final java.lang.reflect.InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
        };
    }

    private WritePathRig(final Map<String, String> environment, final boolean sideBySide) {
        filed = folder();
        this.sideBySide = sideBySide;
        records = new WorkRecord(environment, clock::nanos);
        tracker = new StandInTracker(clock, StandInBoard.WORKFLOW.states(), this::lockedAsAsked);
        StandInBoard.fill(tracker);
        projects =
                TestProjects.of(
                        Openers.ruled(() -> open(), () -> rules),
                        records,
                        submitting(
                                new RunnerQueues(clock, LimitFactors.DEFAULT, this::later)
                                        .timedBy(clock::nanos)
                                        .takingTurns(
                                                // Beside each other, the queued saves too; only
                                                // a test that holds the worker keeps them out.
                                                sideBySide
                                                        ? turns.readLock()
                                                        : turns.writeLock())));
        projects.tools(TestProjects.RELEASED);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects.tracker()::held);
        saveStates = new HeldSavesService(projects.tracker(), changes, projects.tracker()::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, clock::nanos);
        final BoardService service =
                BoardService.of(projects.tracker(), changes, queues, Problems.ITEMS, budget);
        analyses = new AnalysisService(projects, changes, service, analysisPorts());
        tracker.analysisHeld = () -> analysisHeld(analyses);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new AnalysisController(analyses),
                                new BoardController(projects.tracker(), changes, queues),
                                RunOperations.over(projects, changes, queues, HOLDING),
                                new EditsController(service),
                                new AttachmentsController(
                                        new AttachmentsService(projects.tracker(), service),
                                        transfers(filed)),
                                new FieldsOfManyController(projects.tracker(), changes, queues),
                                new BoardChangeController(
                                        new BoardChangeService(
                                                projects.tracker(),
                                                changes,
                                                service,
                                                Problems.ITEMS,
                                                budget)),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held),
                                new EventsController(
                                        projects, changes, Duration.ofHours(1), new TaskHelds()),
                                new AgentReadsController(projects.tracker()),
                                new TrackerQueryController(new BoardReads(projects.tracker())),
                                new PlanQueryController(
                                        new PlanQueries(projects::work, new TaskHelds())),
                                new PlanController(new PlanService(projects, changes)),
                                new PlanAnswersController(
                                        new PlanService(projects, changes),
                                        new PlanWorkService(
                                                projects,
                                                new PlanCallers((project, task) -> null),
                                                new TaskHelds(),
                                                project -> null),
                                        needsYou(
                                                new PlanCallers((project, task) -> null),
                                                project -> null)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new CallLog(clock::nanos), new SaveHolds(clock::nanos))
                        .build();
        final IssueCreation creation = new IssueCreation(projects.tracker(), changes, queues);
        projects.splitSaves(
                project ->
                        new SplitIssues(
                                project, projects.tracker(), creation, queues, Problems.ITEMS));
        projects.put(PROJECT, StandInBoard.CLONE, null);
        // Waits for the work rules: until they are read, a task's move is refused.
        projects.work(PROJECT);
        projects.store(PROJECT).refresh();
        labelsRead();
        started = tracker.take();
        forget();
    }

    /** The workflow the project is opened with. */
    private volatile org.fuin.porelo.planner.store.Workflow workflow = StandInBoard.WORKFLOW;

    /** Gives the project with a workflow that names its backlog, which a plan's release needs. */
    void givePlannable() throws Exception {
        workflow = StandInBoard.PLANNABLE;
        giveUnread();
        resumed();
    }

    /**
     * Gives the project with a workflow that has a pre-analysis, and stories without issues.
     *
     * @param stories how many
     * @return their ids
     */
    List<String> givePreAnalyzed(final int stories) throws Exception {
        final List<String> made = new ArrayList<>();
        for (int at = 0; at < stories; at++) {
            made.add(
                    tracker.add(
                                    StandInBoard.OWN,
                                    org.fuin.porelo.planner.store.issues.IssueMapping.STORY_TYPE,
                                    "Backlog")
                            .id());
        }
        workflow = StandInBoard.PRE_ANALYZED;
        giveUnread();
        resumed();
        return made;
    }

    /** Settles the pre-analyses whose assistants all ended, as the planner does at a task's end. */
    void preAnalysesEnded() {
        try (PreAnalysisSettling settling =
                new PreAnalysisSettling(
                        projects,
                        new WorkService(projects, changes),
                        new PreAnalysisMoves(
                                BoardService.of(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker()),
                                        Problems.ITEMS,
                                        new CallBudget(LimitFactors.DEFAULT, clock::nanos))),
                        (project, offer) ->
                                new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                        "talk",
                                        org.fuin.porelo.planner.core.porelo.TaskLookup.State.ENDED),
                        project -> {},
                        java.time.Clock.systemUTC(),
                        PreAnalysisSettling.SAID,
                        Duration.ofMinutes(3))) {
            settling.pass(PROJECT);
        }
    }

    private PlanningStore open() {
        final TrackedProject project = StandInBoard.project(workflow);
        // As the bean's hold, on the test's clock; no refresh runs, so the counts are the calls'.
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> helper("token", 400, () -> "github_pat_stand_in_0123456789"),
                        HOLD,
                        clock::nanos);
        final PlanningStore store =
                StoreConfiguration.adapters(
                                tokens,
                                adapter -> (access, board) -> tracker,
                                Duration.ofMinutes(2),
                                opener ->
                                        opener.timed(clock::nanos)
                                                .clocked(clock::instant)
                                                // A held save's refresh asks the token and the
                                                // files on a thread and a clock of its own, which
                                                // would make the rows differ from run to run.
                                                .refreshing(refresh -> {})
                                                .labelling(labelReads::add))
                        .open(PROJECT, project, () -> helper("files", 350, () -> project));
        return counted(store);
    }

    /**
     * Runs as each save handed to the store begins, with the name of the store's method: before the
     * store takes a lock of its own and before the save asks the tracker anything.
     */
    volatile Consumer<String> atSave = method -> {};

    /** Runs before each method the store is called by, with its name. */
    volatile Consumer<String> atCall = method -> {};

    /** Counts the saves handed to the store. */
    private PlanningStore counted(final PlanningStore store) {
        return (PlanningStore)
                java.lang.reflect.Proxy.newProxyInstance(
                        PlanningStore.class.getClassLoader(),
                        new Class<?>[] {PlanningStore.class},
                        (proxy, method, arguments) -> {
                            atCall.accept(method.getName());
                            if (SAVES.contains(method.getName())) {
                                saves.incrementAndGet();
                                atSave.accept(method.getName());
                                tracker.begins();
                            }
                            try {
                                return method.invoke(store, arguments);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    private <T> T helper(final String kind, final long millis, final Supplier<T> answer) {
        synchronized (helpers) {
            helpers.add(kind);
        }
        clock.pass(Duration.ofMillis(millis));
        return answer.get();
    }

    static String story(final int at) {
        return StandInBoard.story(at);
    }

    /** An issue in no story. */
    static String free(final int at) {
        return StandInBoard.free(at);
    }

    /** The issues of a story, in its order. */
    List<String> issuesOf(final int story) {
        return tracker.childrenOf(story(story));
    }

    /** An issue of the tracker the board does not list. */
    String unlisted(final int at) {
        return "example-app#" + tracker.unlisted("example-app").get(at);
    }

    Board board() {
        return projects.store(PROJECT).board();
    }

    /** The versions of the items named, as a window that saw them sends them. */
    String seen(final Collection<String> ids) {
        final ObjectNode seen = JSON.createObjectNode();
        final var all = Basis.of(board()).items();
        ids.forEach(id -> seen.put(id, Objects.requireNonNull(all.get(id), id).value()));
        return JSON.writeValueAsString(seen);
    }

    WorkRun work() {
        return projects.work(PROJECT);
    }

    /** The answers to what a plan's issues ask, judged by the callers and the placements given. */
    NeedsYouAnswers needsYou(
            final PlanCallers callers,
            final java.util.function.Function<
                            String,
                            org.fuin.porelo.planner.core.porelo.PlacedOffers.@org.jspecify
                                    .annotations.Nullable
                            Decision>
                    placed) {
        return new NeedsYouAnswers(projects, changes, callers, placed);
    }

    /** The operations of what a plan's issues ask, as served, over the same projects. */
    MockMvc planAnswers(
            final PlanCallers callers,
            final java.util.function.Function<
                            String,
                            org.fuin.porelo.planner.core.porelo.PlacedOffers.@org.jspecify
                                    .annotations.Nullable
                            Decision>
                    placed) {
        return MockMvcBuilders.standaloneSetup(
                        new PlanAnswersController(
                                new PlanService(projects, changes),
                                new PlanWorkService(projects, callers, new TaskHelds(), placed),
                                needsYou(callers, placed)))
                .setMessageConverters(AnswerMvc.converters())
                .setControllerAdvice(new Problems(projects.tracker()))
                .addFilters(new CallLog(clock::nanos), new SaveHolds(clock::nanos))
                .build();
    }

    /** Sends the person's answer to what an issue of a plan asks, which has to be taken. */
    void answered(
            final MockMvc served,
            final String plan,
            final String issue,
            final org.fuin.porelo.planner.core.DeputyAnswers.Asked asked)
            throws Exception {
        final MockHttpServletResponse answer =
                served.perform(
                                MockMvcRequestBuilders.post(
                                                "/projects/{project}/plans/{plan}/issues/{issue}/needs-you",
                                                PROJECT,
                                                plan,
                                                issue)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .requestAttr(Caller.ATTRIBUTE, Caller.WINDOW)
                                        .content(needAnswer(asked).toString()))
                        .andReturn()
                        .getResponse();
        if (answer.getStatus() != 200) {
            throw new AssertionError("The answer was not taken: " + answer.getContentAsString());
        }
    }

    /** The body of an answer to what an issue of a plan asks. */
    static ObjectNode needAnswer(final org.fuin.porelo.planner.core.DeputyAnswers.Asked asked) {
        final ObjectNode body = JSON.createObjectNode();
        body.put("answer", asked.answer().name()).put("reason", asked.reason());
        body.putObject("seen").put("issue", asked.seenIssue()).put("item", asked.seenItem());
        return body;
    }

    /** The ids of the saves held for the person, the newest last. */
    List<String> heldSaves() {
        final List<String> ids = new ArrayList<>();
        projects.tracker().held(PROJECT).groups().forEach(group -> ids.add(group.id()));
        return ids;
    }

    /**
     * Gives the project anew and reads its board, with every group the open resumes. What the
     * resume asks waits until the open is done: the open holds the record's lock for moments beside
     * it, which would count as a call inside the lock by chance.
     */
    void reopen() throws Exception {
        final java.util.concurrent.CountDownLatch opened =
                new java.util.concurrent.CountDownLatch(1);
        opening = opened;
        try {
            projects.tracker().reopen(PROJECT, () -> {});
        } finally {
            opened.countDown();
        }
        resumed();
    }

    /** Whether the record is locked as a request is made; a resume's waits for the open's end. */
    private boolean lockedAsAsked() {
        if (Thread.currentThread().getName().equals("planner-command-resume")) {
            try {
                if (!opening.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The open did not end within 30 s");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return records.held(PROJECT);
    }

    /** The branch the project was given from last, which a start gives it from again. */
    private @Nullable String branch;

    /** Gives the project from another branch, so it is opened anew with no board read yet. */
    void giveUnread() throws Exception {
        branch = "another";
        projects.put(PROJECT, StandInBoard.CLONE, branch);
    }

    /** Gives the project from another branch, so it is opened anew, and reads its board. */
    void giveAnew() throws Exception {
        branch = "another";
        projects.put(PROJECT, StandInBoard.CLONE, branch);
        resumed();
    }

    /** A run the queue set for later on the test's clock. */
    private record Due(java.time.Instant at, Runnable run) {}

    private final java.util.Set<Due> dues = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private Runnable later(final Duration delay, final Runnable task) {
        final java.util.concurrent.atomic.AtomicBoolean claimed =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Due due =
                new Due(
                        clock.instant().plus(delay),
                        () -> {
                            if (claimed.compareAndSet(false, true)) {
                                task.run();
                            }
                        });
        dues.add(due);
        final Runnable cancel = RunnerQueues.later(delay, due.run());
        return () -> {
            dues.remove(due);
            claimed.set(true);
            cancel.run();
        };
    }

    /**
     * Lets the time pass after which the tracker surely shows what a try wrote whose answer was
     * lost, and runs what the queue set for a time until then.
     */
    void untoldWaitPasses() throws InterruptedException {
        clock.pass(UnknownOutcomes.WAIT.plusSeconds(1));
        for (final Due due : java.util.List.copyOf(dues)) {
            if (!due.at().isAfter(clock.instant()) && dues.remove(due)) {
                final Thread thread = Thread.ofPlatform().start(due.run());
                if (!thread.join(Duration.ofSeconds(30))) {
                    throw new IllegalStateException("A run set for later did not end within 30 s");
                }
            }
        }
    }

    /** Forgets the project as a planner that ends does, and lets its files go. */
    void end() {
        projects.forgetAll();
    }

    /** Gives the project as a planner that starts does, with every group the open resumes. */
    void start() throws Exception {
        projects.put(PROJECT, StandInBoard.CLONE, branch);
        resumed();
    }

    private void resumed() throws InterruptedException {
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("planner-command-resume")) {
                if (!thread.join(java.time.Duration.ofSeconds(30))) {
                    throw new IllegalStateException("thread did not end within 30 s");
                }
            }
        }
        sentOn();
        board();
    }

    /** Waits until the worker has nothing to send now, the runs' saves released at the open too. */
    private void sentOn() throws InterruptedException {
        final Thread worker = worker();
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        // It waits for a time where a save is tried again later.
        while (worker.getState() != Thread.State.WAITING
                        && worker.getState() != Thread.State.TIMED_WAITING
                || Thread.getAllStackTraces().keySet().stream()
                        .anyMatch(
                                thread -> thread.getName().startsWith(CommandRunner.SAVE_THREAD))) {
            if (System.nanoTime() - until > 0) {
                throw new AssertionError("The queue still sends: " + worker.getState());
            }
            Thread.sleep(1);
        }
    }

    /** The thread that writes the queued save a call waits for in {@link #ended}, or null. */
    @Nullable Thread saving() {
        final String name = CommandRunner.SAVE_THREAD + waitedFor;
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().equals(name))
                .findFirst()
                .orElse(null);
    }

    /** The thread that hands out this project's queued saves, once it started. */
    Thread worker() throws InterruptedException {
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            final Set<Thread> own = workers();
            own.removeAll(otherWorkers);
            if (own.size() == 1) {
                return own.iterator().next();
            }
            if (System.nanoTime() - until > 0) {
                throw new AssertionError("The project has not one worker: " + own);
            }
            Thread.sleep(1);
        }
    }

    private static Set<Thread> workers() {
        final Set<Thread> workers = new java.util.HashSet<>();
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("planner-command-worker")) {
                workers.add(thread);
            }
        }
        return workers;
    }

    /** Keeps the worker from beginning a queued save, which waits in the queue, until released. */
    void holdWorker() {
        (sideBySide ? turns.writeLock() : turns.readLock()).lock();
    }

    /** Lets the worker begin; called by the thread that held it. */
    void releaseWorker() {
        (sideBySide ? turns.writeLock() : turns.readLock()).unlock();
    }

    // ---- the calls ----

    /** Takes the result a task handed back, as the planner does at the task's end. */
    void takeResult(final String task, final String offer, final byte[] bytes) {
        new WorkService(projects, changes, new TaskHelds(), HOLDING)
                .takeStageResult(PROJECT, task, offer, AgentTexts.resultFromBytes(bytes));
    }

    JsonNode call(final String method, final String path, final List<String> ids, final String body)
            throws Exception {
        final MockHttpServletResponse answer = send(method, path, ids, body, null);
        if (answer.getStatus() >= 300) {
            throw new AssertionError(
                    method
                            + " "
                            + path
                            + " answered "
                            + answer.getStatus()
                            + ": "
                            + answer.getContentAsString());
        }
        return JSON.readTree(
                answer.getContentAsString().isEmpty() ? "{}" : answer.getContentAsString());
    }

    /**
     * Attaches a file as the access check hands it on, once it is on disk.
     *
     * @param id the item's id
     * @param name the file's name
     * @return the call's answer
     */
    JsonNode attach(final String id, final String name) throws Exception {
        tracker.begins();
        turns.readLock().lock();
        final Path file = java.nio.file.Files.createTempFile("attached", "");
        try {
            java.nio.file.Files.write(file, new byte[] {1});
            final MockHttpServletResponse answer =
                    mvc.perform(
                                    MockMvcRequestBuilders.post(
                                                    "/projects/{project}/items/{item}/attachments",
                                                    PROJECT,
                                                    id)
                                            .queryParam("name", name)
                                            .queryParam("version", version(id))
                                            .requestAttr(Caller.ATTRIBUTE, Caller.WINDOW)
                                            .requestAttr(
                                                    AttachedFile.ATTRIBUTE,
                                                    new AttachedFile(file, "image/png")))
                            .andReturn()
                            .getResponse();
            if (answer.getStatus() >= 300) {
                throw new AssertionError(
                        "The file was not attached: " + answer.getContentAsString());
            }
            return JSON.readTree(answer.getContentAsString());
        } finally {
            java.nio.file.Files.delete(file);
            turns.readLock().unlock();
        }
    }

    /** The version of an item as the board holds it. */
    String version(final String id) throws Exception {
        return JSON.readTree(seen(List.of(id))).path(id).asString();
    }

    /** The folder the files fetched are written into. */
    private final Path filed;

    private volatile String waitedFor = "";

    /** The state of a save as a window is told it, refused when the outbox knows none of it. */
    String saveState(final String save) {
        return saveStates.state(PROJECT, save).state();
    }

    /** Whether the save a call waits for in {@link #ended} still stands in the queue. */
    boolean queuedStill() {
        return org.fuin.porelo.contracts.planner.SaveState.StateWords.QUEUED.equals(
                saveStates.state(PROJECT, waitedFor).state());
    }

    /**
     * Waits, through getSave, for the save a 202 answer of saveMoves or moveIssues names to end, so
     * its writes on the worker are counted with the call.
     *
     * @param answer the call's answer
     * @return the state the save ended in
     */
    JsonNode ended(final JsonNode answer) throws Exception {
        final String save = answer.path("save").asString("");
        if (save.isEmpty()) {
            throw new AssertionError("The answer names no save: " + answer);
        }
        waitedFor = save;
        // Read beside the calls, so no call's line and no request of its own is counted.
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (true) {
            final org.fuin.porelo.contracts.planner.SaveState state =
                    saveStates.state(PROJECT, save);
            final boolean ended =
                    org.fuin.porelo.contracts.planner.SaveState.StateWords.SAVED.equals(
                                    state.state())
                            || org.fuin.porelo.contracts.planner.SaveState.StateWords.HELD.equals(
                                    state.state());
            // Its thread writes the save's line last, once the save ended and left it.
            if (ended
                    && projects.tracker().held(PROJECT).working(save).isEmpty()
                    && saving() == null) {
                return JSON.valueToTree(state);
            }
            if (System.nanoTime() - until > 0) {
                throw new AssertionError("Save " + save + " did not end: " + state);
            }
            Thread.sleep(5);
        }
    }

    MockHttpServletResponse send(
            final String method,
            final String path,
            final List<String> ids,
            final String body,
            final @Nullable Caller caller)
            throws Exception {
        tracker.begins();
        final RequestAttributes before = RequestContextHolder.getRequestAttributes();
        if (!sideBySide) {
            turns.readLock().lock();
        }
        try {
            return mvc.perform(
                            MockMvcRequestBuilders.request(
                                            HttpMethod.valueOf(method),
                                            "/projects/" + PROJECT + path,
                                            ids.toArray())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .requestAttr(
                                            Caller.ATTRIBUTE,
                                            caller == null ? Caller.WINDOW : caller)
                                    .content(body))
                    .andReturn()
                    .getResponse();
        } finally {
            if (!sideBySide) {
                turns.readLock().unlock();
            }
            // A call that throws leaves its request, and so its caller, on this thread.
            RequestContextHolder.setRequestAttributes(before);
        }
    }

    /**
     * Takes an offer's issues on the board as the planner does before Porelo's Start, then ends the
     * offer unstarted: each issue moved to the offer's working state, and the take kept on the
     * offer, owed back.
     *
     * @param story the offer's story
     * @param offer the offer's id
     */
    void takenAndOwed(final String story, final String offer) {
        final Board board = board();
        final org.fuin.porelo.planner.core.work.Offer known =
                Objects.requireNonNull(work().work(story)).offers().stream()
                        .filter(o -> o.id().equals(offer))
                        .findFirst()
                        .orElseThrow();
        final Map<String, String> from = new java.util.LinkedHashMap<>();
        final Map<String, String> to = new java.util.LinkedHashMap<>();
        for (final String id : known.binding().issues()) {
            from.put(id, board.issue(id).orElseThrow().state());
            to.put(id, known.binding().state());
        }
        // The take's own write is not this path's; the tracker holds it as that write leaves it.
        to.forEach(tracker::moves);
        projects.store(PROJECT).refresh();
        for (final String id : to.keySet()) {
            if (!board().issue(id).orElseThrow().state().equals(to.get(id))) {
                throw new AssertionError("The take was not written: " + id);
            }
        }
        final org.fuin.porelo.planner.core.work.Claim owed =
                new org.fuin.porelo.planner.core.work.Claim(from, true, true);
        records.open(PROJECT, StandInBoard.CLONE, null)
                .locked(
                        session -> {
                            final org.fuin.porelo.planner.core.work.Snapshot read = session.read();
                            final org.fuin.porelo.planner.core.work.Run run =
                                    Objects.requireNonNull(read.runs().get(story));
                            final Map<String, org.fuin.porelo.planner.core.work.Run> runs =
                                    new java.util.LinkedHashMap<>(read.runs());
                            runs.put(
                                    story,
                                    new org.fuin.porelo.planner.core.work.Run(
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
                                            run.offers().stream()
                                                    .map(
                                                            o ->
                                                                    o.id().equals(offer)
                                                                            ? o.withClaim(owed)
                                                                            : o)
                                                    .toList(),
                                            run.issues(),
                                            run.stopped(),
                                            run.halted(),
                                            run.pending(),
                                            run.places(),
                                            run.placeOffers(),
                                            run.heldBack()));
                            session.write(read.withRuns(read.generation() + 1, runs));
                            return null;
                        });
        final org.fuin.porelo.planner.core.work.Claim kept =
                Objects.requireNonNull(work().work(story)).offers().stream()
                        .filter(o -> o.id().equals(offer))
                        .findFirst()
                        .orElseThrow()
                        .claim();
        if (kept == null || !kept.owedBack()) {
            throw new AssertionError("The take is not owed on the offer: " + work().work(story));
        }
    }

    // ---- the analyses ----

    /** Porelo's part in the project's analyses, which every call answers at once. */
    private AnalysisPorts analysisPorts() {
        final FakePorelo porelo = new FakePorelo();
        final java.util.concurrent.atomic.AtomicInteger containers =
                new java.util.concurrent.atomic.AtomicInteger();
        porelo.answers(
                call ->
                        switch (call.method()) {
                            case "StockLeft" ->
                                    Map.of("left", java.util.Collections.nCopies(9, Map.of()));
                            case "Start" ->
                                    Map.of("container", "task-" + containers.incrementAndGet());
                            case "Stop" -> Map.of("outcome", "STOPPED");
                            default -> Map.of();
                        });
        final org.fuin.porelo.planner.analysis.Journal journal = new EventsInMemory();
        final java.util.function.Function<
                        String, org.fuin.porelo.planner.core.porelo.RepositoryKeys>
                keys = name -> org.fuin.porelo.planner.core.porelo.RepositoryKeys.of(board());
        final var stocks =
                new org.fuin.porelo.planner.core.porelo.StockEnds(
                        new org.fuin.porelo.planner.app.porelo.PoreloKeyStocks(porelo, keys));
        return new AnalysisPorts() {
            @Override
            public boolean mock() {
                return false;
            }

            @Override
            public org.fuin.porelo.planner.analysis.Journal journal(final String project) {
                return journal;
            }

            @Override
            public org.fuin.porelo.planner.analysis.AgentTasks tasks(
                    final String project,
                    final java.util.function.Function<
                                    String, org.fuin.porelo.planner.core.@Nullable Role>
                            roles,
                    final Supplier<org.fuin.porelo.planner.core.porelo.RepositoryKeys> repositories,
                    final java.util.function.UnaryOperator<String> numbers) {
                return new org.fuin.porelo.planner.app.porelo.AnalysisTasks(
                        porelo,
                        project,
                        "machine-a",
                        roles,
                        java.util.Set::of,
                        (name, since) -> List.of(),
                        repositories,
                        numbers);
            }

            @Override
            public org.fuin.porelo.planner.core.porelo.StockEnds stocks() {
                return stocks;
            }
        };
    }

    /** Keeps the analyses' events in memory. */
    private static final class EventsInMemory implements org.fuin.porelo.planner.analysis.Journal {
        private final Map<String, List<org.fuin.porelo.planner.analysis.Event>> events =
                new java.util.LinkedHashMap<>();

        @Override
        public synchronized void append(
                final String analysis, final org.fuin.porelo.planner.analysis.Event event) {
            events.computeIfAbsent(analysis, any -> new ArrayList<>()).add(event);
        }

        @Override
        public synchronized List<String> analyses() {
            return List.copyOf(events.keySet());
        }

        @Override
        public synchronized List<org.fuin.porelo.planner.analysis.Event> events(
                final String analysis) {
            return List.copyOf(events.getOrDefault(analysis, List.of()));
        }

        @Override
        public String text(final org.fuin.porelo.planner.analysis.Result.Point point) {
            return AnalysisCodec.text(point);
        }

        @Override
        public String text(final org.fuin.porelo.planner.analysis.Result.Question question) {
            return AnalysisCodec.text(question);
        }
    }

    /**
     * Whether an analysis of the project is held now, as any other call would find it: the write
     * asked about may run on another thread than the one that holds it, so a thread of its own asks
     * for the analyses' ids, which are answered at once unless one is held.
     */
    private static boolean analysisHeld(final AnalysisService analyses) {
        final org.fuin.porelo.planner.analysis.Analyses opened = analyses.opened(PROJECT);
        if (opened == null) {
            return false;
        }
        try {
            return !Thread.ofPlatform().daemon().start(opened::ids).join(ANALYSIS_LIMIT);
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    /**
     * An analysis of one story that can be accepted: its agents run, each gave its result, and the
     * person accepted the analysis of every issue of the story.
     *
     * @param story the story
     * @return the analysis's id
     */
    String answeredAnalysis(final int story) throws Exception {
        final String id = plannedAnalysis(story, "1. Build it.");
        call("POST", "/analyses/{id}/accept-all", List.of(id), "");
        return id;
    }

    /** An analysis of a story whose agents plan each of its issues with the plan given. */
    String plannedAnalysis(final int story, final String plan) throws Exception {
        return analyzed(story, planned(story, plan));
    }

    /** An analysis of a story whose agents plan each of its issues and propose new ones in it. */
    String splittingAnalysis(final int story, final String... titles) throws Exception {
        final ObjectNode result = planned(story, "1. Build it.");
        for (final String title : titles) {
            result.withArray("proposals")
                    .addObject()
                    .put("id", "n" + result.withArray("proposals").size())
                    .put("kind", "NEW_ISSUE")
                    .put("story", story(story))
                    .put("repository", "example-app")
                    .put("title", title)
                    .put("text", "It works.")
                    .put("size", "S")
                    .put("estimate", 30);
        }
        return analyzed(story, result);
    }

    /** A result that plans each issue of a story. */
    private ObjectNode planned(final int story, final String plan) {
        final ObjectNode result = result();
        for (final String issue : issuesOf(story)) {
            result.withArray("issues")
                    .addObject()
                    .put("id", "i" + result.withArray("issues").size())
                    .put("issue", issue)
                    .put("plan", plan)
                    .put("size", "M")
                    .put("estimate", 90)
                    .putArray("toCheck");
        }
        return result;
    }

    /** The estimation of a story whose agents propose another size of each of its issues. */
    String proposedAnalysis(final int story) throws Exception {
        final ObjectNode result = result();
        for (final String issue : issuesOf(story)) {
            result.withArray("proposals")
                    .addObject()
                    .put("id", "s" + result.withArray("proposals").size())
                    .put("kind", "SIZE")
                    .put("issue", issue)
                    .put("size", "XL")
                    .put("text", "It is bigger.");
        }
        final String id =
                analyses.checkedOfRun(PROJECT, story(story), List.copyOf(issuesOf(story)), null);
        analyses.makeOfRun(PROJECT, id, story(story), List.copyOf(issuesOf(story)), null, "", true);
        return handedIn(id, result);
    }

    private static ObjectNode result() {
        final ObjectNode result = JSON.createObjectNode();
        result.put("format", "porelo-analysis-result-1").put("revision", 1).put("state", "DONE");
        return result;
    }

    /** An analysis of a story whose every agent handed in the result. */
    private String analyzed(final int story, final ObjectNode result) throws Exception {
        final ObjectNode asked = JSON.createObjectNode();
        asked.putArray("stories").add(story(story));
        asked.putObject("seen");
        final String id =
                call("POST", "/analyses", List.of(), asked.toString()).path("analysis").asString();
        return handedIn(id, result);
    }

    /** Starts an analysis and hands in the result of every agent of it; answers its id. */
    private String handedIn(final String id, final ObjectNode result) throws Exception {
        call("POST", "/analyses/{id}/start", List.of(id), "");
        final org.fuin.porelo.planner.analysis.Analyses opened =
                Objects.requireNonNull(analyses.opened(PROJECT));
        for (final var agent : opened.view(id).agents()) {
            opened.resultGiven(id, agent.agent().name(), result.toString());
        }
        return id;
    }

    // ---- what is measured ----

    /** Follows the project as a window's stream does. */
    org.fuin.porelo.planner.core.Changes.Subscription subscribe() {
        return changes.subscribe(PROJECT);
    }

    /** Forgets what was counted so far, and lets the hold's time run out. */
    void forget() {
        labelsRead();
        clock.pass(Duration.ofMinutes(10));
        tracker.take();
        saves.set(0);
        synchronized (helpers) {
            helpers.clear();
        }
    }

    /** Counts what the calls do. */
    Counts measure(final Call calls) throws Exception {
        forget();
        final long started = clock.nanos();
        calls.run();
        final long millis = Duration.ofNanos(clock.nanos() - started).toMillis();
        final List<StandInTracker.Request> made = tracker.take();
        final Map<String, Integer> asked = new TreeMap<>();
        synchronized (helpers) {
            helpers.forEach(kind -> asked.merge(kind, 1, Integer::sum));
            helpers.clear();
        }
        // What the calls left running asks after they answered, the labels' read among it.
        labelsRead();
        final Map<String, Integer> looked = new TreeMap<>();
        tracker.take().stream()
                .filter(request -> request != StandInTracker.BEGIN)
                .forEach(request -> looked.merge(request.kind(), 1, Integer::sum));
        synchronized (helpers) {
            helpers.forEach(kind -> looked.merge(kind, 1, Integer::sum));
            helpers.clear();
        }
        final Map<String, Integer> before = new TreeMap<>();
        final Map<String, Integer> writes = new TreeMap<>();
        final Map<String, Integer> after = new TreeMap<>();
        int locked = 0;
        int analysis = 0;
        boolean wrote = false;
        for (final StandInTracker.Request request : made) {
            if (request == StandInTracker.BEGIN) {
                wrote = false;
                continue;
            }
            wrote = wrote || request.write();
            (request.write() ? writes : wrote ? after : before)
                    .merge(request.kind(), 1, Integer::sum);
            if (request.write()) {
                // An execute's cost lies in its batches as much as in the call.
                writes.merge("batches", request.batches().size(), Integer::sum);
            }
            locked += request.locked() ? 1 : 0;
            analysis += request.analysis() ? 1 : 0;
        }
        return new Counts(
                saves.get(), before, writes, after, asked, locked, analysis, millis, looked);
    }

    /** Runs the labels' reads begun so far, in the order begun. */
    private void labelsRead() {
        for (Runnable read = labelReads.poll(); read != null; read = labelReads.poll()) {
            read.run();
        }
    }

    private static TransferFolder transfers(final Path folder) {
        try {
            return TransferFolder.open(folder, PrivateFiles.ofSystem());
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Path folder() {
        try {
            return java.nio.file.Files.createTempDirectory("rig-files");
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        org.springframework.util.FileSystemUtils.deleteRecursively(filed.toFile());
        tracker.gate(null);
        changes.close();
        // Closes the store, whose hold refresh would keep the board and the stand-in alive.
        projects.forgetAll();
        records.close();
    }

    /** The key of the deputy a plan is given by {@link #joinedByItsDeputy}. */
    static final String DEPUTY = "00000000-0000-4000-8000-0000000000da";

    /** Has the first offer of a plan's run at work as "build", the plan's deputy beside it. */
    void atWorkBesideItsDeputy(final String plan) {
        joinedByItsDeputy(plan, true);
    }

    /** Has the deputy of a plan run beside the plan's work, which stays as it stands. */
    void joinedByItsDeputy(final String plan) {
        joinedByItsDeputy(plan, false);
    }

    /** Releases a plan of a story and has its deputy watch the plan's first task at work. */
    String watchedPlan(final int story) throws Exception {
        issuesOf(story).forEach(id -> tracker.estimated(id, 30));
        givePlannable();
        final org.fuin.porelo.planner.core.plan.Plan draft =
                work().releases()
                        .create(
                                new org.fuin.porelo.planner.core.plan.Scope(
                                        issuesOf(story).stream()
                                                .map(
                                                        id ->
                                                                new org.fuin.porelo.planner.core
                                                                        .plan.Scope.Entry(
                                                                        id, story(story)))
                                                .toList()),
                                PROJECT)
                        .plan();
        call(
                "POST",
                "/plans/{plan}/release",
                List.of(draft.id()),
                "{\"seen\":{\"revision\":"
                        + draft.revision()
                        + "},\"end\":\""
                        + PlanEnds.END
                        + "\",\"tokens\":600000000,\"deputy\":false}");
        atWorkBesideItsDeputy(draft.id());
        return draft.id();
    }

    /** The key of the first offer of a plan's own work. */
    String firstOffer(final String plan) {
        return planned(plan).offers().getFirst().id();
    }

    /** Has a task that holds the right {@code plan} run beside the plan's work in its place. */
    void joinedByItsAssistant(final String plan) {
        joinedBy(plan, false, "assistant", org.fuin.porelo.planner.core.Role.Right.PLAN);
    }

    private void joinedByItsDeputy(final String plan, final boolean atWork) {
        joinedBy(plan, atWork, "deputy", org.fuin.porelo.planner.core.Role.Right.DECIDE);
    }

    private void joinedBy(
            final String plan,
            final boolean atWork,
            final String name,
            final org.fuin.porelo.planner.core.Role.Right right) {
        final var role =
                new org.fuin.porelo.planner.core.Role(
                        name,
                        org.fuin.porelo.planner.core.Role.End.HANDS_BACK_RESULT,
                        org.fuin.porelo.planner.core.Role.Workspace.NONE,
                        false,
                        true,
                        List.of(org.fuin.porelo.planner.core.Role.Right.REPORT, right));
        // The branch the project is given from once it can release a plan.
        records.open(PROJECT, StandInBoard.CLONE, "another")
                .locked(
                        session -> {
                            final var read = session.read();
                            final var runs = new java.util.LinkedHashMap<>(read.runs());
                            if (atWork) {
                                final var run = atWork(planned(plan));
                                runs.put(org.fuin.porelo.planner.core.work.RunKeys.of(run), run);
                            }
                            final var now = java.time.Instant.now();
                            final var task =
                                    Map.of(
                                            plan,
                                            org.fuin.porelo.planner.core.work.PlanDeputy.NONE
                                                    .switched(true, java.time.Instant.EPOCH)
                                                    .ordered(
                                                            new org.fuin.porelo.planner.core.work
                                                                    .PlanDeputy.Current(
                                                                    DEPUTY, role, now))
                                                    .running("deputy-box", now)
                                                    .called(now));
                            final var after = read.withRuns(read.generation() + 1, runs);
                            session.write(
                                    right == org.fuin.porelo.planner.core.Role.Right.PLAN
                                            ? after.withDeputies(Map.of()).withAssistants(task)
                                            : after.withDeputies(task));
                            return null;
                        });
    }

    /** A run with its first offer alone, at work in the task "build". */
    private static org.fuin.porelo.planner.core.work.Run atWork(
            final org.fuin.porelo.planner.core.work.Run run) {
        final var first = run.offers().getFirst();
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
                List.of(
                        new org.fuin.porelo.planner.core.work.Offer(
                                first.id(),
                                first.arguments(),
                                first.binding(),
                                "STARTED",
                                "build",
                                "build-box",
                                "workstation",
                                java.time.Instant.now().toString(),
                                null,
                                "",
                                List.of(),
                                List.of(),
                                null)),
                run.issues(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    private org.fuin.porelo.planner.core.work.Run planned(final String plan) {
        return work().snapshot().runs().values().stream()
                .filter(run -> plan.equals(run.plan()))
                .findFirst()
                .orElseThrow();
    }

    /** The person's operations on plans, each plan's deputy as the service given keeps it. */
    MockMvc plansKeptBy(final PlanDeputyService deputies) {
        final PlanService plans = new PlanService(projects, changes);
        plans.deputies(deputies);
        return MockMvcBuilders.standaloneSetup(new PlanController(plans))
                .setMessageConverters(AnswerMvc.converters())
                .setControllerAdvice(new Problems(projects.tracker()))
                .addFilters(new CallLog(clock::nanos), new SaveHolds(clock::nanos))
                .build();
    }

    /** The operations of a plan's deputy, with a Porelo that stops each task it is asked to. */
    MockMvc reports() {
        return deputyOperations(new PlanCallers((project, task) -> DEPUTY));
    }

    /** As {@link #reports}, with what the plan's issues ask, the calling task read as given. */
    MockMvc deputyOperations(final PlanCallers callers) {
        final var system = java.time.Clock.systemUTC();
        final java.util.function.Function<
                        String, org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision>
                placed =
                        project ->
                                new org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision(
                                        List.of(),
                                        List.of(),
                                        List.of(),
                                        new org.fuin.porelo.planner.core.porelo.PlanHolds.Reasons(
                                                List.of(), false),
                                        null,
                                        false,
                                        java.util.Set.of(),
                                        Map.of(),
                                        java.util.Set.of());
        final PlanWatchService watch =
                new PlanWatchService(
                        projects,
                        callers,
                        new org.fuin.porelo.planner.core.watch.LastSigns(
                                new org.fuin.porelo.planner.core.watch.TaskSigns(system),
                                new org.fuin.porelo.planner.core.watch.ObservedTime(system),
                                (container, after) ->
                                        new org.fuin.porelo.planner.core.TaskReports.Page(
                                                List.of(), 0, false),
                                why -> {}),
                        system);
        final PlanDeputyController served =
                new PlanDeputyController(
                        new PlanService(projects, changes),
                        watch,
                        new TaskReports(
                                projects,
                                changes,
                                callers,
                                watch,
                                new org.fuin.porelo.planner.core.deputy.LiveDeputy(
                                        new org.fuin.porelo.planner.core.watch.ObservedTime(system),
                                        system),
                                () -> {},
                                new org.fuin.porelo.planner.core.RunStops(
                                        (project, key) ->
                                                new org.fuin.porelo.planner.core.porelo.TaskLookup
                                                        .Found.Task(
                                                        "build-box",
                                                        org.fuin.porelo.planner.core.porelo
                                                                .TaskLookup.State.RUNNING),
                                        (project, container) ->
                                                new org.fuin.porelo.planner.core.porelo.TaskStops
                                                        .Outcome.Stopped()),
                                placed,
                                project -> {}));
        return MockMvcBuilders.standaloneSetup(
                        served,
                        new PlanAnswersController(
                                new PlanService(projects, changes),
                                new PlanWorkService(
                                        projects, callers, new TaskHelds(), placed::apply),
                                needsYou(callers, placed::apply)),
                        new PlanAssistantController(
                                new PlanService(projects, changes),
                                new AssistantInputs(projects, changes, callers, placed::apply)))
                .setMessageConverters(AnswerMvc.converters())
                .setControllerAdvice(new Problems(projects.tracker()))
                .addFilters(new CallLog(clock::nanos), new SaveHolds(clock::nanos))
                .build();
    }

    /** Has a plan's assistant say that ten minutes are left of an issue, which has to be taken. */
    void remaining(final MockMvc assistant, final String plan, final String issue)
            throws Exception {
        final long seen =
                java.util.Objects.requireNonNull(
                                java.util.Objects.requireNonNull(work().plans(plan)).plan())
                        .revision();
        final MockHttpServletResponse answer =
                assistant
                        .perform(
                                MockMvcRequestBuilders.post(
                                                "/projects/{project}/plans/{plan}/inputs",
                                                PROJECT,
                                                plan)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .requestAttr(
                                                Caller.ATTRIBUTE,
                                                new Caller("task:" + PROJECT + ":assistant"))
                                        .requestAttr(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS)
                                        .content(
                                                "{\"change\":{\"remainingEstimate\":{\"issue\":\""
                                                        + issue
                                                        + "\",\"minutes\":10}},\"reason\":"
                                                        + "\"echo marker\",\"seen\":{\"revision\":"
                                                        + seen
                                                        + "}}"))
                        .andReturn()
                        .getResponse();
        if (answer.getStatus() != 200) {
            throw new AssertionError("The change was refused: " + answer.getContentAsString());
        }
    }

    /** Has the person allow a plan's assistant so much of a story. */
    void allowed(final String plan, final int story, final int issues, final int minutes)
            throws Exception {
        call(
                "PATCH",
                "/plans/{plan}/inputs",
                List.of(plan),
                "{\"storyBounds\":{\"%s\":{\"issues\":%d,\"minutes\":%d}},\"seen\":{\"revision\":%d}}"
                        .formatted(story(story), issues, minutes, revision(plan)));
    }

    /** The revision of a plan as it stands. */
    long revision(final String plan) {
        return java.util.Objects.requireNonNull(
                        java.util.Objects.requireNonNull(work().plans(plan)).plan())
                .revision();
    }

    /** The body of a split into an issue of 30 minutes for each title. */
    static String split(final long seen, final String... titles) {
        final List<String> issues = new ArrayList<>();
        for (final String title : titles) {
            issues.add(
                    "{\"title\":\"%s\",\"mustBeTrue\":\"It is so.\",\"estimateMinutes\":30,\"repository\":\"example-app\"}"
                            .formatted(title));
        }
        return "{\"issues\":[%s],\"reason\":\"Too big.\",\"seen\":{\"revision\":%d}}"
                .formatted(String.join(",", issues), seen);
    }

    /** Sends a split of a story as a plan's assistant does. */
    static MockHttpServletResponse splitting(
            final MockMvc assistant,
            final String plan,
            final String story,
            final String body,
            final PlannerSocket socket)
            throws Exception {
        return assistant
                .perform(
                        MockMvcRequestBuilders.post(
                                        "/projects/{project}/plans/{plan}/stories/{story}/split",
                                        PROJECT,
                                        plan,
                                        story)
                                .contentType(MediaType.APPLICATION_JSON)
                                .requestAttr(
                                        Caller.ATTRIBUTE,
                                        new Caller("task:" + PROJECT + ":assistant"))
                                .requestAttr(PlannerSocket.ATTRIBUTE, socket)
                                .content(body))
                .andReturn()
                .getResponse();
    }

    /** Has a plan's assistant split one issue off a story, which has to be made. */
    void splitOff(final MockMvc assistant, final String plan, final int story, final String title)
            throws Exception {
        tracker.begins();
        final RequestAttributes before = RequestContextHolder.getRequestAttributes();
        if (!sideBySide) {
            turns.readLock().lock();
        }
        final MockHttpServletResponse answer;
        try {
            answer =
                    splitting(
                            assistant,
                            plan,
                            story(story),
                            split(revision(plan), title),
                            PlannerSocket.TASKS);
        } finally {
            if (!sideBySide) {
                turns.readLock().unlock();
            }
            RequestContextHolder.setRequestAttributes(before);
        }
        // The comments that name the task on the new issue are written by the worker.
        sentOn();
        if (JSON.readTree(answer.getContentAsString()).findValues("issue").size() != 1) {
            throw new AssertionError("The split was not made: " + answer.getContentAsString());
        }
    }

    /** What a plan's deputy is answered that says the task "build" of the plan broke a rule. */
    String brokenRule(final MockMvc reports, final String plan) throws Exception {
        return reports.perform(
                        MockMvcRequestBuilders.post(
                                        "/projects/{project}/plans/{plan}/tasks/{task}/report",
                                        PROJECT,
                                        plan,
                                        "build")
                                .contentType(MediaType.APPLICATION_JSON)
                                .requestAttr(
                                        Caller.ATTRIBUTE, new Caller("task:" + PROJECT + ":deputy"))
                                .requestAttr(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS)
                                .content(
                                        "{\"finding\":\"RULE_BROKEN\",\"rule\":\"Building\","
                                                + "\"reason\":\"echo marker\",\"seen\":\""
                                                + planned(plan).offers().getFirst().id()
                                                + ".0.0\"}"))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }
}
