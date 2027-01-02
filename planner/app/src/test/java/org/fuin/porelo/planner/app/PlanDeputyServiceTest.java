package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.porelo.ListedDeputies;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.ToolCheck;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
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
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** The deputies of the plans the planner holds, over the planner's own record of them. */
class PlanDeputyServiceTest {

    private static final String REPOSITORY = "https://example.org/p/one.git";

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    /** Whether the work rules name an assistant's role. */
    private volatile boolean assistant;

    /** What the project's plans decided at the last pass, or null before one. */
    private volatile PlacedOffers.@Nullable Decision decision = decided(Map.of());

    /** Stocks with five keys each. */
    private static final KeyStocks STOCKS =
            new KeyStocks() {
                @Override
                public StockLeft left(final String project, final String purpose) {
                    return new StockLeft.Count(5);
                }

                @Override
                public EndStock end(final String project, final String purpose) {
                    throw new AssertionError("a deputy ends no stock");
                }
            };

    /** The deputy's role as the project's work rules name it. */
    private volatile Role role = DEPUTY;

    private static final WorkRule RULE =
            new WorkRule(
                    List.of("Backlog"),
                    "Review",
                    null,
                    null,
                    WorkRule.Per.STORY,
                    List.of("AGENT"),
                    "Build {story}: {issues}; {tasks}",
                    Map.of("codex", "model-a"),
                    Roles.forRule(null, null));

    private static final Board BOARD =
            new Board(
                    new Revision("board@1"),
                    new Workflow(
                                    List.of("Backlog", "Building", "Review"),
                                    List.of(),
                                    List.of(),
                                    List.of("Building", "Review"))
                            .marked(List.of("Building"), "Review"),
                    List.of(story("ST1", "AA1"), story("ST2", "AA2")),
                    List.of(issue("AA1", 20.0), issue("AA2", 20.0)),
                    ProjectRepository.named(List.of("project", "alpha")));

    /** The board the store holds. */
    private volatile Board board = BOARD;

    /** The stocks the wired deputy reads, over the porelod it starts at. */
    private Function<PoreloCalls, KeyStocks> stocks = calls -> STOCKS;

    @TempDir private Path state;

    private final WorkRecord records = new WorkRecord(Map.of(), true);

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return board;
                }

                @Override
                public Optional<Revision> held() {
                    return Optional.of(BOARD.revision());
                }

                @Override
                public Board refresh() {
                    return board;
                }
            };

    private final Projects projects = projects(records);

    private Projects projects(final WorkRecord kept) {
        return TestProjects.of(
                Openers.ruled(
                        () -> store,
                        () -> new Work(Map.of("Building", RULE), List.of(), roles(), null)),
                kept);
    }

    private Map<String, Role> roles() {
        final Map<String, Role> named = new HashMap<>(Map.of(RULE.role().name(), RULE.role()));
        named.put(role.name(), role);
        if (assistant) {
            named.put(ASSISTANT.name(), ASSISTANT);
        }
        return named;
    }

    /** The keys Porelo was sent a Start with, in order; each task runs on. */
    private final List<String> sent = new CopyOnWriteArrayList<>();

    private final List<String> changed = new CopyOnWriteArrayList<>();

    /** The certified keys left in each plan's stock. */
    private volatile int keys = 5;

    /** How long after its release a plan's first keys are waited for. */
    private Duration keyWait = Duration.ZERO;

    /** How often the windows were told that a deputy stands otherwise. */
    private final java.util.concurrent.atomic.AtomicInteger shown =
            new java.util.concurrent.atomic.AtomicInteger();

    /** What Porelo answers a Start with. */
    private PoreloStarts.Outcome answer = new PoreloStarts.Outcome.Started("box");

    /** Happens while Porelo starts an assistant. */
    private Runnable starting = () -> {};

    private PlanDeputyService planner() {
        final Clock clock = Clock.systemUTC();
        return new PlanDeputyService(
                projects,
                () ->
                        new PlanDeputies.Porelo(
                                offer -> {
                                    sent.add(offer.callerKey());
                                    if (PlanTaskKeys.ASSISTANT.names(offer.callerKey())) {
                                        starting.run();
                                    }
                                    return answer;
                                },
                                this::find,
                                new RunStops(
                                        this::find,
                                        (project, container) -> new TaskStops.Outcome.NoAnswer()),
                                new KeyStocks() {
                                    @Override
                                    public StockLeft left(
                                            final String project, final String purpose) {
                                        return new StockLeft.Count(keys);
                                    }

                                    @Override
                                    public EndStock end(
                                            final String project, final String purpose) {
                                        throw new AssertionError("a deputy ends no stock");
                                    }
                                },
                                new StartsHolds() {
                                    @Override
                                    public Held read() {
                                        return new Held.None();
                                    }

                                    @Override
                                    public PlanHolds.Usage usage() {
                                        return PlanHolds.Usage.NONE;
                                    }
                                },
                                (project, key) -> null,
                                (project, role) -> null,
                                org.fuin.porelo.planner.core.porelo.SignInAsks.NONE),
                () -> Set.of("one"),
                changed::add,
                shown::incrementAndGet,
                project -> decision,
                new LiveDeputy(new ObservedTime(clock), clock),
                keyWait,
                clock);
    }

    private TaskLookup.Found find(final String project, final String key) {
        return sent.contains(key)
                ? new TaskLookup.Found.Task("box", TaskLookup.State.RUNNING)
                : new TaskLookup.Found.NotFound();
    }

    @Test
    void aPlanSwitchedOnGetsItsDeputyWhichLivesFromItsFirstCall() throws Exception {
        // Harm: a deputy the person switched on never starts, or the page never shows it running.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        try (PlanDeputyService service = planner()) {
            service.start();
            final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (sent.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(sent).hasSize(1);
            assertThat(service.state("one", "plan-a", true).kind())
                    .as("until its first call")
                    .isEqualTo(DeputyState.Kind.STARTING);

            service.called("one", sent.getFirst());

            assertThat(service.state("one", "plan-a", true).kind())
                    .isEqualTo(DeputyState.Kind.RUNNING);
            assertThat(shown).as("the windows are told").hasPositiveValue();
            assertThat(changed).as("its groups are judged at once").contains("one");
        }
    }

    @Test
    void oneReleasedJustNowStartsWhileItsKeysAreCertifiedAlsoAfterARestart() {
        // Harm: each release tells the person to certify more keys while those are certified.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        keys = 0;
        keyWait = Duration.ofHours(1);
        for (final String life : List.of("the first life", "after a restart")) {
            try (PlanDeputyService service = planner()) {
                looked(service);
                assertThat(service.state("one", "plan-a", true))
                        .as(life)
                        .isEqualTo(new DeputyState(DeputyState.Kind.STARTING, null));
            }
        }
        assertThat(sent).as("without a key").isEmpty();
    }

    @Test
    void aSwitchDuringThePlansEndStandsBeforeThatEndInItsLog() throws Exception {
        // Harm: the log of an ended plan goes on, and the person is told a deputy comes.
        projects.put("one", REPOSITORY, null);
        release(records, "plan-a", "ST1", "AA1");
        final Thread ending =
                new Thread(
                        () ->
                                commit(
                                        records,
                                        new PlanEvent(
                                                0,
                                                NOW,
                                                EventKind.PLAN_ENDED,
                                                Maker.PERSON,
                                                PlanReasons.ENDED_BY_PERSON,
                                                null,
                                                "plan-a",
                                                Map.of())));
        new org.fuin.porelo.planner.core.deputy.DeputyWrites(
                        records.open("one", REPOSITORY, null), new PlanFileCodec())
                .switched(
                        "plan-a",
                        true,
                        NOW,
                        work -> {
                            ending.start();
                            try {
                                ending.join(500);
                            } catch (final InterruptedException interrupted) {
                                throw new IllegalStateException(interrupted);
                            }
                        });
        ending.join();

        assertThat(
                        projects.work("one").allPlans().stream()
                                .flatMap(each -> each.kept().stream())
                                .map(PlanEvent::kind)
                                .toList())
                .as("the plan's log")
                .endsWith(EventKind.DEPUTY_SWITCHED_ON, EventKind.PLAN_ENDED);
    }

    @Test
    void oneWithoutAKeySaysSoStartsOnceThereIsOneAndIsNeverTwoOverOffAndOn() {
        // Harm: a deputy the person switched on never comes and nothing says why, or two decide.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        keys = 0;
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(sent).as("without a key").isEmpty();
            final DeputyState without = service.state("one", "plan-a", true);
            assertThat(without.kind()).isEqualTo(DeputyState.Kind.NOT_RUNNING);
            assertThat(without.why()).startsWith("The deputy").contains("no certified key");

            keys = 2;
            looked(service);
            assertThat(sent).as("the first look with a key").hasSize(1);
            service.called("one", sent.getFirst());
            switched("plan-a", false);
            assertThat(service.state("one", "plan-a", true)).isEqualTo(DeputyState.OFF);
            assertThat(
                            Objects.requireNonNull(
                                            projects.work("one")
                                                    .snapshot()
                                                    .deputies()
                                                    .get("plan-a")
                                                    .current())
                                    .is(sent.getFirst()))
                    .as("its rights, before any look")
                    .isFalse();
            switched("plan-a", true);
            looked(service);
            looked(service);
            assertThat(sent).as("while the old task runs").hasSize(1);
        }
    }

    @Test
    void theLogHoldsWhyPoreloRefusedADeputyWhole() {
        // Harm: the log's line ends before the reason, which stands at the end of Porelo's words.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other(
                                "StartFailed",
                                List.of(),
                                "Several agents are installed: "
                                        + "stub, ".repeat(100)
                                        + "\u202e\nso --agent is required"));
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(PlanDeputyService.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        log.addAppender(lines);
        try (PlanDeputyService service = planner()) {
            ((PlanDeputies) service.of("one")).look();
        } finally {
            log.detachAppender(lines);
        }
        assertThat(lines.list)
                .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .singleElement()
                .asString()
                .contains("In project one", "plan-a", "StartFailed", "stub, ".repeat(100))
                .doesNotContain("\n", "\u202e")
                .endsWith("so --agent is required");
    }

    @Test
    void aPlannerStartedAnewKeepsTheDeputyThatRuns() {
        // Harm: each restart of the planner starts one more deputy, which decides beside the first.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        try (PlanDeputyService before = planner()) {
            ((PlanDeputies) before.of("one")).look();
            before.called("one", sent.getFirst());
        }
        try (PlanDeputyService after = planner()) {
            ((PlanDeputies) after.of("one")).look();
            assertThat(sent).hasSize(1);
            assertThat(after.state("one", "plan-a", true).kind())
                    .as("it still lives")
                    .isEqualTo(DeputyState.Kind.RUNNING);
        }
    }

    @Test
    void theWiredDeputyStartsWithItsRolesToolsOnlyWhereTheProjectReleasesThem() throws Exception {
        // Harm: a deputy whose operations are not released starts and can never call, so its plan
        // waits for ever; or its start says nothing of tools and it gets all the project releases.
        final AtomicReference<ToolReleases.Answer> released =
                new AtomicReference<>(
                        new ToolReleases.Answer.NotReleased("planner", "answerNeedsYou"));
        projects.tools(new ToolCheck((project, tools) -> released.get()));
        final Wired porelo = new Wired("1.3");

        wired(
                porelo,
                deputies -> {
                    deputies.look();
                    assertThat(porelo.starts).as("not released").isEmpty();
                    assertThat(deputies.state("plan-a", true).why())
                            .startsWith("The deputy")
                            .contains("answerNeedsYou");

                    released.set(new ToolReleases.Answer.Released());
                    deputies.look();
                    assertThat(porelo.starts)
                            .singleElement()
                            .satisfies(
                                    start ->
                                            assertThat(start)
                                                    .containsEntry(
                                                            "toolGrants",
                                                            List.of(
                                                                    Map.of(
                                                                            "service", "planner",
                                                                            "access", "read"))));
                });
    }

    @Test
    void theWiredDeputyStartsWithAKeyReleasedForTheProjectWhoseOwnRepositoryTheForgeCallsOtherwise()
            throws Exception {
        // Harm: Porelo releases a key for the project's own repository by the project's name alone,
        // so a deputy that looks for the forge's name never starts and the whole plan waits.
        projects.tools(new ToolCheck((project, tools) -> new ToolReleases.Answer.Released()));
        board =
                new Board(
                        BOARD.revision(),
                        BOARD.workflow(),
                        BOARD.stories(),
                        BOARD.issues(),
                        List.of(
                                new ProjectRepository("one-project", "one"),
                                new ProjectRepository("alpha", "core")));
        stocks = calls -> new PoreloConfiguration().keyStocks(calls, projects);
        final Wired porelo = new Wired("1.3");

        porelo.released = "core";
        wired(
                porelo,
                deputies -> {
                    deputies.look();
                    assertThat(porelo.starts).as("released for another repository").isEmpty();

                    porelo.released = "one";
                    deputies.look();
                    assertThat(porelo.starts)
                            .singleElement()
                            .satisfies(start -> assertThat(start).doesNotContainKey("repository"));
                });
    }

    @Test
    void theWiredDeputyIsNotStartedByAPoreloThatWouldDropItsTools() throws Exception {
        // Harm: an older Porelo gives the deputy all the project releases.
        projects.tools(new ToolCheck((project, tools) -> new ToolReleases.Answer.Released()));
        final Wired porelo = new Wired("1.2");

        wired(
                porelo,
                deputies -> {
                    deputies.look();
                    assertThat(porelo.methods).contains("Info");
                    assertThat(porelo.starts).isEmpty();
                });
    }

    @Test
    void whatPorelosListSaysReachesTheDeputiesAndThePlansWatchAndACallIsLife() throws Exception {
        // Harm: no task is ever judged as stalled, no deputy's certificate end is seen, and no
        // deputy ever counts as alive, so its plan waits for ever.
        projects.tools(new ToolCheck((project, tools) -> new ToolReleases.Answer.Released()));
        final Wired porelo = new Wired("1.3");
        final TaskSigns signs = new TaskSigns(Clock.systemUTC());
        final ObservedTime observed = new ObservedTime(Clock.systemUTC());

        wired(
                porelo,
                (beans, deputies) -> {
                    beans.starter().pass("one");
                    deputies.look();
                    final String key = String.valueOf(porelo.starts.getFirst().get("callerKey"));
                    porelo.tasks =
                            List.of(
                                    Map.of(
                                            "name",
                                            "box-1",
                                            "task",
                                            "deputy-1",
                                            "project",
                                            "one",
                                            "callerKey",
                                            key,
                                            "certifiedUntil",
                                            "2026-12-24T06:00:00Z"));
                    final PoreloConfiguration wiring = new PoreloConfiguration();
                    try (PlaceWatch places =
                                    new PlaceWatch(
                                            project -> null,
                                            null,
                                            null,
                                            project -> {},
                                            new TaskHelds(),
                                            null,
                                            Duration.ofHours(1));
                            TaskFollower follower =
                                    wiring.taskFollower(
                                            porelo,
                                            projects,
                                            beans.work(),
                                            beans.factory().getBeanProvider(LimitFactors.class),
                                            new AccountedInMemory());
                            TaskWatch watch =
                                    wiring.taskWatch(
                                            porelo,
                                            projects,
                                            beans.changes(),
                                            places,
                                            follower,
                                            beans.starter(),
                                            FeatureHolder.none(),
                                            signs,
                                            beans.listed(),
                                            beans.service(),
                                            state.toString(),
                                            PrivateFiles.ofSystem(),
                                            beans.factory().getBeanProvider(LimitFactors.class))) {
                        watch.start();
                        eventually(() -> beans.listed().of("one", key) != null);
                        eventually(() -> signs.of(new Snapshot(1, Map.of()), offer(key)) != null);
                    }

                    assertThat(deputies.state("plan-a", true).kind())
                            .isEqualTo(DeputyState.Kind.STARTING);
                    wiring.planWatchService(porelo, projects, signs, observed, beans.service())
                            .watch("one", "plan-a", new Caller("task:one:deputy-1"));
                    assertThat(deputies.state("plan-a", true).kind())
                            .as("it called")
                            .isEqualTo(DeputyState.Kind.RUNNING);
                });
    }

    private static Offer offer(final String key) {
        return new Offer(
                key,
                new WorkOrder.Task(
                        "alpha", List.of("AA1"), DEPUTY, "agent", "model", null, "AGENT", "Watch"),
                new NextStep.Binding(
                        "ST1", "alpha", List.of("AA1"), false, "Building", "AGENT", RULE),
                "STARTED",
                "deputy-1",
                "box-1",
                "workstation",
                "2026-01-01T00:00:00Z",
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static void eventually(final BooleanSupplier seen) {
        final long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!seen.getAsBoolean() && System.nanoTime() < end) {
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        assertThat(seen.getAsBoolean()).as("seen within ten seconds").isTrue();
    }

    /** The planner's parts a wired deputy works with. */
    private record Beans(
            DefaultListableBeanFactory factory,
            ChangesRegistry changes,
            WorkService work,
            OfferStarter starter,
            ListedDeputies listed,
            PlanDeputyService service) {}

    /** A porelod that serves one version of the task control and takes every Start. */
    private static final class Wired extends ScriptedPorelo {

        private final String version;

        private final List<String> methods = new CopyOnWriteArrayList<>();

        private final List<Map<String, Object>> starts = new CopyOnWriteArrayList<>();

        /** The repository the one key of its stocks is released for. */
        private volatile String released = "one";

        /** The tasks its list and its watch name. */
        private volatile List<Map<String, Object>> tasks = List.of();

        Wired(final String version) {
            this.version = version;
        }

        @Override
        public Map<String, Object> call(
                final String method, final Map<String, Object> parameters, final Duration limit) {
            methods.add(method);
            return switch (method) {
                case "Info" ->
                        Map.of(
                                "contracts",
                                List.of(Map.of("contract", "TaskControl", "version", version)));
                case "List" -> listed();
                case "Limits" -> Map.of();
                case "StockLeft" ->
                        Map.of(
                                "left",
                                List.of(
                                        Map.of(
                                                "name",
                                                "a",
                                                "until",
                                                "2030-01-01T00:00:00Z",
                                                "release",
                                                Map.of(
                                                        "work",
                                                        "plan",
                                                        "repositories",
                                                        List.of(released),
                                                        "wholeProject",
                                                        false))));
                default -> throw new TaskRecords.Unanswered("echo marker");
            };
        }

        @Override
        public void follow(
                final String method,
                final Map<String, Object> parameters,
                final Predicate<Map<String, Object>> reply) {
            methods.add(method);
            if (method.equals("Start")) {
                starts.add(parameters);
                reply.test(Map.of("container", "box-1"));
            } else if (method.equals("Watch")) {
                reply.test(listed());
            }
            throw new TaskRecords.Unanswered("echo marker");
        }

        private Map<String, Object> listed() {
            return Map.of(
                    "tasks",
                    tasks,
                    "startsHeld",
                    List.of(),
                    "usageReached",
                    List.of(),
                    "deputy",
                    Map.of("state", "NONE"));
        }
    }

    /**
     * Runs a test over the deputies of project one as the planner wires them, its plan released.
     */
    private void wired(final Wired porelo, final Consumer<PlanDeputies> test) throws Exception {
        wired(
                porelo,
                (beans, deputies) -> {
                    // No deputy starts before the plan's usage was read.
                    beans.starter().pass("one");
                    test.accept(deputies);
                });
    }

    private void wired(final Wired porelo, final BiConsumer<Beans, PlanDeputies> test)
            throws Exception {
        role = Roles.withTools(DEPUTY, "planner");
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        final WorkService work = new WorkService(projects, changes);
        final ListedDeputies listed = new ListedDeputies(Clock.systemUTC());
        final PoreloConfiguration wiring = new PoreloConfiguration();
        final RunStops stops =
                new RunStops(this::find, (project, container) -> new TaskStops.Outcome.NoAnswer());
        try (OfferStarter starter =
                        wiring.offerStarter(
                                porelo,
                                projects,
                                work,
                                changes,
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(MockMode.class),
                                (project, since) -> taskRecords);
                PlanDeputyService service =
                        wiring.planDeputyService(
                                porelo,
                                projects,
                                changes,
                                new PlanChanges(),
                                starter,
                                stops,
                                stocks.apply(porelo),
                                listed,
                                new ObservedTime(Clock.systemUTC()),
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(LimitFactors.class),
                                beans.getBeanProvider(MockMode.class))) {
            test.accept(
                    new Beans(beans, changes, work, starter, listed, service),
                    (PlanDeputies) service.of("one"));
        } finally {
            changes.close();
        }
    }

    /** The records Porelo keeps of the project's tasks. */
    private volatile List<TaskRecord> taskRecords = List.of();

    @Test
    void theFirstDeputyOfAPlanStartsAsSoonAsThePlansUsageWasRead() throws Exception {
        // Harm: the plan waits for its deputy, and its deputy for a read nobody tells it of.
        projects.tools(new ToolCheck((project, tools) -> new ToolReleases.Answer.Released()));
        final Wired porelo = new Wired("1.3");

        wired(
                porelo,
                (beans, deputies) -> {
                    deputies.look();
                    assertThat(porelo.starts).as("before the read").isEmpty();

                    beans.starter().pass("one");

                    eventually(() -> porelo.starts.size() == 1);
                });
    }

    @Test
    void aPlanWhoseDeputiesAloneReachedItsBoundStartsNoDeputyAndSaysWhy() throws Exception {
        // Harm: a plan no run of which used a token goes on past the bound the person set, as
        // nobody counts its deputies.
        projects.tools(new ToolCheck((project, tools) -> new ToolReleases.Answer.Released()));
        final Wired porelo = new Wired("1.3");
        final Instant start = NOW.minus(Duration.ofHours(2));
        final PlanDeputy.Current gone =
                new PlanDeputy.Current(PlanTaskKeys.DEPUTY.next("plan-a"), DEPUTY, start);
        taskRecords =
                List.of(
                        new TaskRecord(
                                        "box",
                                        "deputy-1",
                                        "one",
                                        null,
                                        List.of(),
                                        NOW,
                                        null,
                                        null,
                                        List.of(),
                                        gone.key())
                                .withTokens(new TaskTokens(PlanRules.TOKENS, 1, 0)));

        wired(
                porelo,
                (beans, deputies) -> {
                    records.open("one", REPOSITORY, null)
                            .<Boolean>locked(
                                    session -> {
                                        final var before = session.read();
                                        session.write(
                                                before.withDeputies(
                                                                Map.of(
                                                                        "plan-a",
                                                                        PlanDeputy.NONE
                                                                                .switched(true, NOW)
                                                                                .ordered(gone)
                                                                                .running(
                                                                                        "box",
                                                                                        start)
                                                                                .ended(NOW)))
                                                        .withGeneration(before.generation() + 1));
                                        return true;
                                    });
                    beans.starter().pass("one");
                    deputies.look();

                    assertThat(porelo.starts).as("starts").isEmpty();
                    final PlacedOffers.Decision decided =
                            Objects.requireNonNull(beans.starter().placed("one"));
                    assertThat(decided.overBound()).as("the person is asked").containsKey("plan-a");
                    assertThat(deputies.state("plan-a", true).why())
                            .as("why no deputy starts")
                            .contains("usage bound");
                });
    }

    @Test
    void aPlanWithADeputyAloneStartsNothingWhilePoreloDoesNotAnswerForItsRecords()
            throws Exception {
        // Harm: a plan past its bound by its deputies goes on while nobody can tell what they used.
        final PlanDeputy.Current gone =
                new PlanDeputy.Current(PlanTaskKeys.DEPUTY.next("plan-a"), DEPUTY, NOW);
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        records.open("one", REPOSITORY, null)
                .<Boolean>locked(
                        session -> {
                            final var before = session.read();
                            session.write(
                                    before.withDeputies(
                                                    Map.of(
                                                            "plan-a",
                                                            PlanDeputy.NONE
                                                                    .switched(true, NOW)
                                                                    .ordered(gone)))
                                            .withGeneration(before.generation() + 1));
                            return true;
                        });

        assertThat(
                        PlanUsages.of(
                                "one",
                                projects.work("one"),
                                projects.work("one").allPlans().stream()
                                        .map(plans -> Objects.requireNonNull(plans.forStarts()))
                                        .toList(),
                                (project, since) -> {
                                    throw new TaskRecords.Unanswered("echo marker");
                                }))
                .as("the plan's usage")
                .singleElement()
                .satisfies(usage -> assertThat(usage.known()).as("known").isFalse());
    }

    @Test
    void aPlanWhoseTasksWereAllRefusedGoesOnOnceThePersonSetsItsUsageBoundAnew() throws Exception {
        // Harm: the provider answers again, and the plan starts nothing for good, whatever bound
        // the person sets, as a refused request never gets a count.
        deputyOfPlanA();
        final List<TaskRecord> refused = List.of(taskOfPlanA("deputy-1", NOW, 0, 3, 3));
        assertThat(usageOfPlanA(refused).known()).as("before").isFalse();

        inputs(NOW.plusSeconds(60), Map.of("wip", "2"));
        assertThat(usageOfPlanA(refused).known()).as("another input set").isFalse();

        inputs(NOW.plusSeconds(120), Map.of("tokens", "2000"));
        assertThat(usageOfPlanA(refused).total())
                .as("the bound set anew")
                .isEqualTo(new PlanUsage.Used(null, 2000, 0L));
        assertThat(
                        usageOfPlanA(
                                        List.of(
                                                refused.getFirst(),
                                                taskOfPlanA("deputy-2", NOW, 700, 1, 0)))
                                .total()
                                .tokens())
                .as("a counted task still counts, the refused requests not as its average")
                .isEqualTo(700L);
    }

    @Test
    void aTaskStartedAfterTheBoundWasSetStopsThePlanAgainWhileNoneOfItsRequestsIsCounted()
            throws Exception {
        // Harm: once the person set a bound, tasks whose usage nobody can read are started on and
        // on without any.
        deputyOfPlanA();
        inputs(NOW.plusSeconds(60), Map.of("tokens", "2000"));
        final TaskRecord refused = taskOfPlanA("deputy-1", NOW, 0, 3, 3);

        assertThat(
                        usageOfPlanA(
                                        List.of(
                                                refused,
                                                taskOfPlanA(
                                                        "deputy-2", NOW.plusSeconds(90), 0, 1, 1)))
                                .known())
                .as("a task started after it")
                .isFalse();

        commit(
                records,
                new PlanEvent(
                        0,
                        NOW.plusSeconds(120),
                        EventKind.TASK_STARTED,
                        Maker.PLANNER,
                        PlanReasons.INPUTS_SET,
                        null,
                        "11111111-2222-4333-8444-555555555555",
                        Map.of("again", "true", "task", "deputy-1")),
                "plan-a");
        assertThat(usageOfPlanA(List.of(refused)).known())
                .as("the old task run again after it")
                .isFalse();
    }

    /** The plan plan-a runs, and its deputy alone made tasks. */
    private void deputyOfPlanA() {
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        records.open("one", REPOSITORY, null)
                .<Boolean>locked(
                        session -> {
                            final var before = session.read();
                            session.write(
                                    before.withDeputies(
                                                    Map.of(
                                                            "plan-a",
                                                            PlanDeputy.NONE.switched(true, NOW)))
                                            .withGeneration(before.generation() + 1));
                            return true;
                        });
    }

    private PlanUsage usageOfPlanA(final List<TaskRecord> tasks) {
        final List<PlanUsage> usages =
                PlanUsages.of(
                        "one",
                        projects.work("one"),
                        projects.work("one").allPlans().stream()
                                .map(plans -> Objects.requireNonNull(plans.forStarts()))
                                .toList(),
                        (project, since) -> tasks);
        assertThat(usages).as("the plan's usage").hasSize(1);
        return usages.getFirst();
    }

    private static TaskRecord taskOfPlanA(
            final String name,
            final Instant started,
            final long tokens,
            final long requests,
            final long uncounted) {
        return new TaskRecord(
                        "box",
                        name,
                        "one",
                        null,
                        List.of(),
                        started,
                        null,
                        null,
                        List.of(),
                        PlanTaskKeys.DEPUTY.next("plan-a"))
                .withTokens(new TaskTokens(tokens, requests, uncounted));
    }

    /** The person sets inputs of plan-a. */
    private void inputs(final Instant at, final Map<String, String> change) {
        commit(
                records,
                new PlanEvent(
                        0,
                        at,
                        EventKind.INPUT_CHANGED,
                        Maker.PERSON,
                        PlanReasons.INPUTS_SET,
                        null,
                        "plan-a",
                        change));
    }

    private void release(final String plan, final String story, final String issue) {
        release(records, plan, story, issue);
        ordered(plan, story);
        switched(plan, true);
    }

    /** The person switches a plan's deputy. */
    private void switched(final String plan, final boolean on) {
        projects.work("one").deputySwitches().set("one", plan, on);
    }

    private void ordered(final String plan, final String story) {
        commit(
                records,
                new PlanEvent(
                        0,
                        NOW,
                        EventKind.RUN_ORDERED,
                        Maker.PLANNER,
                        PlanReasons.ORDER_REFUSED,
                        null,
                        story,
                        Map.of("refused", "NoIssues")),
                plan);
    }

    private static void release(
            final WorkRecord records, final String plan, final String story, final String issue) {
        final PlanEvent drafted = drafted(plan, story, issue);
        commit(records, drafted);
        commit(
                records,
                new PlanEvent(
                        0,
                        NOW,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.RELEASED,
                        null,
                        plan,
                        drafted.change()));
    }

    private static PlanEvent drafted(final String plan, final String story, final String issue) {
        return PlanDrafts.drafted(
                plan,
                new Scope(List.of(new Scope.Entry(issue, story))),
                PlanRules.DEFAULT,
                Maker.PERSON,
                null,
                NOW);
    }

    private static void commit(final WorkRecord records, final PlanEvent event) {
        commit(records, event, event.subject());
    }

    private static void commit(final WorkRecord records, final PlanEvent event, final String plan) {
        final PlanFileCodec codec = new PlanFileCodec();
        records.open("one", REPOSITORY, null)
                .commitPlan(plan, revision -> codec.line(event.withRevision(revision)));
    }

    private static Story story(final String id, final String issue) {
        return new Story(id, "Story", "Backlog", "High", null, List.of(issue), "Description", null);
    }

    private static Issue issue(final String id, final double estimate) {
        return new Issue(
                id,
                "alpha",
                "Issue",
                "Building",
                null,
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null);
    }

    /** A record on disk, which a planner begun anew reads again. */
    private WorkRecord onDisk() {
        return new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
    }

    private boolean followedWithoutAWindow(final WorkRecord kept) throws Exception {
        final Projects projects = projects(kept);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        final PlannedProjects planned =
                new PlannedProjects(
                        projects, changes, Duration.ofMillis(20), Duration.ofSeconds(5));
        final java.util.concurrent.CountDownLatch opened =
                new java.util.concurrent.CountDownLatch(1);
        // Told after the planned projects, which heard it first.
        projects.onOpened(name -> opened.countDown());
        try {
            planned.plan("one", REPOSITORY, false);
            assertThat(opened.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    .as("the project is open")
                    .isTrue();
            return changes.followedNames().contains("one");
        } finally {
            planned.stop();
            changes.close();
            projects.forgetAll();
        }
    }

    @Test
    void aRunningPlanKeepsItsProjectFollowedThoughNoRunIsAtWork() throws Exception {
        // Harm: after a restart nobody replaces the silent deputy of a plan whose runs all stand
        // stopped, until a person opens a window.
        final WorkRecord kept = onDisk();
        release(kept, "plan-a", "ST1", "AA1");
        assertThat(followedWithoutAWindow(kept)).isTrue();
    }

    @Test
    void aDeputyThatStillStandsKeepsItsProjectFollowedThoughItsPlanIsOver() throws Exception {
        // Harm: after a restart nobody stops the deputy of an ended plan.
        final WorkRecord kept = onDisk();
        kept.open("one", REPOSITORY, null)
                .<Boolean>locked(
                        session -> {
                            final var before = session.read();
                            session.write(
                                    before.withDeputies(
                                                    Map.of(
                                                            "plan-over",
                                                            PlanDeputy.NONE.ordered(
                                                                    new PlanDeputy.Current(
                                                                            "key", DEPUTY, NOW))))
                                            .withGeneration(before.generation() + 1));
                            return true;
                        });
        assertThat(followedWithoutAWindow(kept)).isTrue();
    }

    @Test
    void aProjectWithNothingAtWorkIsNotFollowedWithoutAWindow() throws Exception {
        // Harm: the planner polls every project it knows for nothing.
        assertThat(followedWithoutAWindow(onDisk())).isFalse();
    }

    private static PlacedOffers.Decision decided(final Map<String, PlanUsage> overBound) {
        return new PlacedOffers.Decision(
                List.of(),
                List.of(),
                List.of(),
                new PlanHolds.Reasons(List.of(), false),
                null,
                false,
                Set.of(),
                overBound,
                Set.of(),
                Set.of("plan-a", "plan-b"));
    }

    /** The keys of the assistants started, in order. */
    private List<String> assistants() {
        return sent.stream().filter(PlanTaskKeys.ASSISTANT::names).toList();
    }

    /** Looks after the project and waits until that look is over. */
    private static void looked(final PlanDeputyService service) {
        service.look("one");
    }

    @Test
    void aPlansAssistantStartsBesideItsDeputyAndLivesOnOverARestart() {
        // Harm: a plan gets no assistant, or a second one at each restart.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        assistant = true;
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(sent).as("the deputy and the assistant").hasSize(2);
            assertThat(assistants()).as("before the deputy called").hasSize(1);
            service.assistantCalled("one", assistants().getFirst());
            assertThat(kept().called()).as("its call is kept").isNotNull();
        }
        try (PlanDeputyService after = planner()) {
            looked(after);
            looked(after);
            assertThat(assistants()).as("after a restart").hasSize(1);
        }
    }

    private PlanDeputy.Current kept() {
        final PlanDeputy plans =
                Objects.requireNonNull(projects.work("one").snapshot().assistants().get("plan-a"));
        return Objects.requireNonNull(plans.current());
    }

    @Test
    void whereTheRulesNameNoDeputyTheAssistantStartsWithoutOne() {
        // Harm: a project that wants an assistant alone never gets it.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        role = RULE.role();
        assistant = true;
        decision = decided(Map.of());
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(assistants()).as("the assistant").hasSize(1);
            assertThat(sent).as("and nothing else").hasSize(1);
        }
    }

    @Test
    void aPlanAtItsUsageBoundStartsNoAssistant() {
        // Harm: a plan whose tokens are spent spends more on being watched.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        role = RULE.role();
        assistant = true;
        decision =
                decided(
                        Map.of(
                                "plan-a",
                                new PlanUsage(
                                        "plan-a",
                                        new PlanUsage.Used(null, 1_000L, 1_000L),
                                        List.of())));
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(sent).as("starts").isEmpty();
        }
    }

    @Test
    void anAssistantThatStillStandsKeepsItsProjectFollowedThoughItsPlanIsOver() throws Exception {
        // Harm: after a restart nobody stops the assistant of an ended plan.
        final WorkRecord kept = onDisk();
        kept.open("one", REPOSITORY, null)
                .<Boolean>locked(
                        session -> {
                            final var before = session.read();
                            session.write(
                                    before.withAssistants(
                                                    Map.of(
                                                            "plan-over",
                                                            PlanDeputy.NONE.ordered(
                                                                    new PlanDeputy.Current(
                                                                            "key", ASSISTANT,
                                                                            NOW))))
                                            .withGeneration(before.generation() + 1));
                            return true;
                        });
        assertThat(followedWithoutAWindow(kept)).as("followed").isTrue();
    }

    @Test
    void aPlanWhoseUsageWasNotReadYetStartsNoAssistant() {
        // Harm: after a restart a plan long past its bound spends more on being watched, as
        // another plan's usage was read and its own was not.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        role = RULE.role();
        assistant = true;
        decision = decided(Map.of()).measuring(Set.of("plan-b"));
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(sent).as("before its usage was read").isEmpty();
            decision = decided(Map.of());
            looked(service);
            assertThat(sent).as("once it was").hasSize(1);
        }
    }

    @Test
    void aPlanWithAStoryNotOrderedYetStartsNoAssistant() {
        // Harm: a plan cut off while its stories are ordered gives a key of theirs to its
        // assistant, as nothing names them as waiting yet.
        projects.put("one", REPOSITORY, null);
        release(records, "plan-a", "ST1", "AA1");
        role = RULE.role();
        assistant = true;
        decision = decided(Map.of());
        try (PlanDeputyService service = planner()) {
            looked(service);
            assertThat(sent).as("while a story waits for its order").isEmpty();
            ordered("plan-a", "ST1");
            looked(service);
            assertThat(sent).as("once each was ordered").hasSize(1);
        }
    }

    @Test
    void aDeputyStartsWhileAnAssistantsStartIsNotAnsweredYet() throws Exception {
        // Harm: a plan stands still without its deputy for as long as Porelo takes to start
        // another plan's assistant.
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        assistant = true;
        decision = decided(Map.of());
        final java.util.concurrent.CountDownLatch answered =
                new java.util.concurrent.CountDownLatch(1);
        starting =
                () -> {
                    try {
                        answered.await(20, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                };
        try (PlanDeputyService service = planner()) {
            ((PlanDeputies) service.of("one")).look();
            service.called("one", sent.getFirst());
            service.soon("one");
            await(() -> !assistants().isEmpty());
            release("plan-b", "ST2", "AA2");
            service.soon("one");
            await(() -> sent.size() == 3);
            assertThat(sent).as("two deputies and the assistant still starting").hasSize(3);
        } finally {
            answered.countDown();
        }
    }

    private static void await(final java.util.function.BooleanSupplier done)
            throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }
}
