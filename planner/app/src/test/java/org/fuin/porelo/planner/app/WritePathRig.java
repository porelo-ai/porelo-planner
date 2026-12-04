package org.fuin.porelo.planner.app;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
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
 * The planner's calls from HTTP to GitHub as production wires them, over a board of real size: the
 * controllers, the durable work record, the command queue, the call's hold and the write pace, with
 * GitHub, the project's files and the token helper standing in on one clock.
 */
final class WritePathRig implements AutoCloseable {

    static final int ITEMS = 2230;
    static final int STORIES = 360;
    static final String PROJECT = "alpha";
    static final String OWN = "example-project";

    static final JsonMapper JSON = new JsonMapper();

    private static final String CLONE = "https://example.org/store.git";
    private static final List<String> CODE = List.of("example-app", "example-lib", "example-tool");

    /** How long the token and the project's files are held. */
    static final Duration HOLD = Duration.ofSeconds(30);

    /** The project's repositories. */
    static final List<String> REPOSITORIES = List.of(OWN, CODE.get(0), CODE.get(1), CODE.get(2));

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of(
                            "Idea",
                            "Backlog",
                            "In analysis",
                            "Analyzed",
                            "Building",
                            "Reading",
                            "Reworking",
                            "Review",
                            "Finished"),
                    List.of(),
                    List.of("Finished"));

    /** The store's methods that write to GitHub; naming a task's call is no save of its own. */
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
    final WorkRecord records;
    final Projects projects;
    final StandInGitHub github;
    final MockMvc mvc;
    final List<String> helpers = new ArrayList<>();
    private final List<Runnable> looks = new ArrayList<>();
    private final ChangesRegistry changes;
    private final UnaryOperator<StoreConfiguration.Forge> made;
    private volatile boolean lookingInside;
    private volatile boolean settling;
    private final java.util.concurrent.atomic.AtomicInteger saves =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     */
    WritePathRig(final Path state) {
        this(state, UnaryOperator.identity());
    }

    /**
     * Opens the project with some of the calls to GitHub made another way, and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     * @param made answers the calls from the stand-in's
     */
    WritePathRig(final Path state, final UnaryOperator<StoreConfiguration.Forge> made) {
        this.made = made;
        records = new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), clock::nanos);
        github = new StandInGitHub(clock, WORKFLOW.states(), () -> records.held(PROJECT));
        fill();
        projects =
                new Projects(
                        (name, repository, branch) -> open(), records, new RunnerQueues(clock));
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects);
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, clock::nanos);
        final BoardService service =
                new BoardService(projects, changes, queues, Problems.ITEMS, budget);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes, queues),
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
        projects.put(PROJECT, CLONE, null);
        projects.store(PROJECT).refresh();
        settle();
        forget();
    }

    private PlanningStore open() {
        final TrackedProject project = project();
        final Executor beside =
                task -> {
                    // A look hands its own parts on, which it waits for.
                    if (lookingInside || settling) {
                        task.run();
                    } else {
                        synchronized (looks) {
                            looks.add(task);
                        }
                    }
                };
        // As the bean's hold, on the test's clock; no refresh runs, so the counts are the calls'.
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> helper("token", 400, () -> "github_pat_stand_in_0123456789"),
                        HOLD,
                        clock::nanos);
        final PlanningStore store =
                StoreConfiguration.github(
                                made.apply(github.forge()),
                                tokens,
                                beside,
                                clock.storeTime(),
                                Duration.ofMinutes(1),
                                LimitFactors.DEFAULT,
                                null,
                                refresh -> {})
                        .open(PROJECT, project, () -> helper("files", 350, () -> project));
        return counted(store);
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
                                github.begins();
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

    private static TrackedProject project() {
        return new TrackedProject(
                URI.create("https://github.com"),
                StandInGitHub.OWNER,
                "github",
                "7",
                org.fuin.porelo.planner.store.ProjectRepository.named(REPOSITORIES),
                WORKFLOW,
                rules(),
                "c0ffee0",
                states -> {
                    for (final String state : WORKFLOW.states()) {
                        if (states.contains(state)) {
                            return state;
                        }
                    }
                    return null;
                });
    }

    private static Work rules() {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        rules.put(
                "In analysis",
                rule(List.of("Backlog"), "Analyzed", null, null, WorkRule.Result.ANALYSIS));
        rules.put("Building", rule(List.of("Backlog"), "Review", "Reading", null, null));
        rules.put(
                "Reading",
                rule(List.of("Building", "Reworking"), "Review", null, "Reworking", null));
        rules.put("Reworking", rule(List.of("Reading"), "Review", "Reading", null, null));
        final Map<String, Role> roles = new LinkedHashMap<>();
        rules.values().forEach(rule -> roles.put(rule.role().name(), rule.role()));
        return new Work(rules, List.of(), roles);
    }

    private static WorkRule rule(
            final List<String> from,
            final String done,
            final @Nullable String then,
            final @Nullable String blocked,
            final WorkRule.@Nullable Result result) {
        return new WorkRule(
                from,
                done,
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("AGENT"),
                "Work on {story}: {issues}",
                Map.of("codex", "model"),
                Map.of(),
                result,
                Roles.forRule(blocked, result));
    }

    /** Takes a topic label from a repository, as a person does on GitHub. */
    void dropLabel(final String repository) {
        github.labels(
                repository,
                org.fuin.porelo.planner.store.TopicLabels.NAMES.stream().skip(1).toList());
    }

    // ---- the board ----

    /**
     * Story 1 holds one issue, story 2 four, every other five; those beyond 300 are finished; the
     * rest stand in no story.
     */
    private void fill() {
        for (int at = 1; at <= STORIES; at++) {
            final StandInGitHub.Held story = github.add(OWN, "Story", "Backlog");
            github.describe(
                    story,
                    "Story " + at,
                    "**What must be true.** It gains " + at + ".\n\n## Acceptance\n\nTry it.\n",
                    null);
        }
        for (int at = 1; at <= STORIES; at++) {
            final int size = at == 1 ? 1 : at == 2 ? 4 : 5;
            for (int n = 0; n < size; n++) {
                github.under(github.held(story(at)), issue(CODE.get(at % CODE.size())));
            }
        }
        while (github.size() < ITEMS) {
            issue(OWN);
        }
        for (int at = 0; at < 4; at++) {
            github.describe(github.add("example-app", null, null), "Not listed", "A text.", null);
            github.withoutPriority(github.held(story(100 + at)));
            dropLabel(REPOSITORIES.get(at));
        }
    }

    private StandInGitHub.Held issue(final String repository) {
        final StandInGitHub.Held held = github.add(repository, null, "Backlog");
        github.describe(held, "Issue", "**What must be true.** It works.\n", "M");
        return held;
    }

    static String story(final int at) {
        return OWN + "#" + at;
    }

    /** The issues of a story, in its order. */
    List<String> issuesOf(final int story) {
        return github.childrenOf(story(story));
    }

    /** An issue in no story. */
    static String free(final int at) {
        return OWN + "#" + (STORIES + 1 + at);
    }

    /** An issue of GitHub the board does not list. */
    String unlisted(final int at) {
        return "example-app#" + github.unlisted("example-app").get(at);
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
        projects.put(PROJECT, CLONE, "another");
    }

    /** Gives the project from another branch, so it is opened anew, and reads its board. */
    void giveAnew() throws Exception {
        projects.put(PROJECT, CLONE, "another");
        resumed();
    }

    private void resumed() throws InterruptedException {
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("planner-command-resume")) {
                thread.join();
            }
        }
        board();
    }

    // ---- the calls ----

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

    MockHttpServletResponse send(
            final String method,
            final String path,
            final List<String> ids,
            final String body,
            final @Nullable Caller caller)
            throws Exception {
        github.begins();
        final RequestAttributes before = RequestContextHolder.getRequestAttributes();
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
            // A call that throws leaves its request, and so its caller, on this thread.
            RequestContextHolder.setRequestAttributes(before);
        }
    }

    // ---- what is measured ----

    /** Makes each look run where it is asked for, as a machine that is quick to start it does. */
    void lookInside() {
        lookingInside = true;
    }

    /** Runs the looks asked for, after the calls that asked. */
    void settle() {
        while (true) {
            final List<Runnable> due;
            synchronized (looks) {
                due = List.copyOf(looks);
                looks.clear();
            }
            if (due.isEmpty()) {
                return;
            }
            settling = true;
            try {
                due.forEach(Runnable::run);
            } finally {
                settling = false;
            }
        }
    }

    /** Forgets what was counted so far, and lets the pace's and the hold's time run out. */
    void forget() {
        clock.pass(Duration.ofMinutes(10));
        github.take();
        saves.set(0);
        synchronized (helpers) {
            helpers.clear();
        }
    }

    /** Counts what the calls do. */
    Counts measure(final Call calls) throws Exception {
        settle();
        forget();
        final long started = clock.nanos();
        calls.run();
        final long millis = Duration.ofNanos(clock.nanos() - started).toMillis();
        final List<StandInGitHub.Request> made = github.take();
        final Map<String, Integer> asked = new TreeMap<>();
        synchronized (helpers) {
            helpers.forEach(kind -> asked.merge(kind, 1, Integer::sum));
            helpers.clear();
        }
        settle();
        final Map<String, Integer> looked = new TreeMap<>();
        github.take().stream()
                .filter(request -> request != StandInGitHub.BEGIN)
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
        for (final StandInGitHub.Request request : made) {
            if (request == StandInGitHub.BEGIN) {
                wrote = false;
                continue;
            }
            wrote = wrote || request.write();
            (request.write() ? writes : wrote ? after : before)
                    .merge(request.kind(), 1, Integer::sum);
            locked += request.locked() ? 1 : 0;
        }
        return new Counts(saves.get(), before, writes, after, asked, locked, millis, looked);
    }

    @Override
    public void close() {
        github.gate(null);
        changes.close();
        records.close();
    }
}
