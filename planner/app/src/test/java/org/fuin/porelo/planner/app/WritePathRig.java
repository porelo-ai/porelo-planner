package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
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

    /**
     * The turns of the calls and of the project's worker on the one clock: calls take it shared,
     * the worker alone for each group, so the clock never moves for the worker's write while a
     * call's line is timed, nor for a call while the worker's line is.
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock turns =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    private final HeldSavesService saveStates;
    final WorkRecord records;
    final Projects projects;
    final StandInTracker tracker;
    final MockMvc mvc;
    final List<String> helpers = new ArrayList<>();

    private final ChangesRegistry changes;
    private final java.util.concurrent.atomic.AtomicInteger saves =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     */
    WritePathRig(final Path state) {
        this(state, true);
    }

    /**
     * Opens the project, keeping its board's copy on disk or none, and reads its board.
     *
     * @param state the folder the work record, the outbox and the copies lie in
     * @param copies whether the board's copy is kept, as the planner keeps it
     */
    WritePathRig(final Path state, final boolean copies) {
        this.copies = copies;
        cache = Map.of("XDG_CACHE_HOME", privateDirectory(state.resolve("cache")).toString());
        records = new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), clock::nanos);
        tracker =
                new StandInTracker(
                        clock, StandInBoard.WORKFLOW.states(), () -> records.held(PROJECT));
        StandInBoard.fill(tracker);
        projects =
                new Projects(
                        (name, repository, branch) -> open(),
                        records,
                        new RunnerQueues(clock)
                                .timedBy(clock::nanos)
                                .takingTurns(turns.writeLock()));
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects::held);
        saveStates = new HeldSavesService(projects, changes, projects::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects);
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, clock::nanos);
        final BoardService service =
                BoardService.of(projects, changes, queues, Problems.ITEMS, budget);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects,
                                        changes,
                                        queues,
                                        ReportReading.idle(),
                                        new TaskHelds(),
                                        HOLDING),
                                new EditsController(service),
                                new FieldsOfManyController(projects, changes, queues),
                                new BoardChangeController(
                                        new BoardChangeService(
                                                projects,
                                                changes,
                                                service,
                                                Problems.ITEMS,
                                                budget)),
                                new HeldSavesController(projects, changes, projects::held),
                                new EventsController(changes, Duration.ofHours(1), new TaskHelds()),
                                new AgentReadsController(projects),
                                new QueryController(projects, new TaskHelds(), QueryRecords.none()))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new CallLog(clock::nanos), new SaveHolds(clock::nanos))
                        .build();
        projects.put(PROJECT, StandInBoard.CLONE, null);
        projects.store(PROJECT).refresh();
        forget();
    }

    private PlanningStore open() {
        final TrackedProject project = StandInBoard.project();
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
                                        (copies
                                                        ? opener.keepingCopies(
                                                                () ->
                                                                        StoreConfiguration
                                                                                .boardCopies(cache))
                                                        : opener)
                                                .timed(clock::nanos)
                                                // A held save's refresh asks the token and the
                                                // files on a thread and a clock of its own, which
                                                // would make the rows differ from run to run.
                                                .refreshing(refresh -> {}))
                        .open(PROJECT, project, () -> helper("files", 350, () -> project));
        return counted(store);
    }

    /** The environment whose cache the board's copies lie in, closed to others as the planner's. */
    private final Map<String, String> cache;

    private final boolean copies;

    private static Path privateDirectory(final Path directory) {
        try {
            return java.nio.file.Files.createDirectories(
                    directory,
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Runs as each save handed to the store begins. */
    volatile Runnable atSave = () -> {};

    /** Counts the saves handed to the store. */
    private PlanningStore counted(final PlanningStore store) {
        return (PlanningStore)
                java.lang.reflect.Proxy.newProxyInstance(
                        PlanningStore.class.getClassLoader(),
                        new Class<?>[] {PlanningStore.class},
                        (proxy, method, arguments) -> {
                            if (SAVES.contains(method.getName())) {
                                saves.incrementAndGet();
                                atSave.run();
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

    /** The ids of the saves held for the person, the newest last. */
    List<String> heldSaves() {
        final List<String> ids = new ArrayList<>();
        projects.held(PROJECT).groups().forEach(group -> ids.add(group.id()));
        return ids;
    }

    /** Gives the project anew and reads its board, with every group the open resumes. */
    void reopen() throws Exception {
        projects.reopen(PROJECT, () -> {});
        resumed();
    }

    /** Gives the project from another branch, so it is opened anew with no board read yet. */
    void giveUnread() throws Exception {
        projects.put(PROJECT, StandInBoard.CLONE, "another");
    }

    /** Gives the project from another branch, so it is opened anew, and reads its board. */
    void giveAnew() throws Exception {
        projects.put(PROJECT, StandInBoard.CLONE, "another");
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
        board();
    }

    // ---- the calls ----

    /** Takes the result a task handed back, as the planner does at the task's end. */
    void takeResult(final String task, final String offer, final byte[] bytes) {
        new WorkService(projects, changes, ReportReading.idle(), new TaskHelds(), HOLDING)
                .takeStageResult(PROJECT, task, offer, WorkRequests.resultFromBytes(bytes));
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
        // Read beside the calls, so no call's line and no request of its own is counted.
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (true) {
            final org.fuin.porelo.planner.app.answers.SaveState state =
                    saveStates.state(PROJECT, save);
            final boolean ended =
                    state.state() == org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED
                            || state.state()
                                    == org.fuin.porelo.planner.app.answers.SaveState.StateEnum.HELD;
            // The worker's line is written once the group left it.
            if (ended && projects.held(PROJECT).working(save).isEmpty()) {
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
        turns.readLock().lock();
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
            turns.readLock().unlock();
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

    // ---- what is measured ----

    /** Forgets what was counted so far, and lets the hold's time run out. */
    void forget() {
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
        // What the calls left running asks after they answered.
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
        }
        return new Counts(saves.get(), before, writes, after, asked, locked, millis, looked);
    }

    @Override
    public void close() {
        tracker.gate(null);
        changes.close();
        // Closes the store, whose hold refresh would keep the board and the stand-in alive.
        projects.forgetAll();
        records.close();
    }
}
