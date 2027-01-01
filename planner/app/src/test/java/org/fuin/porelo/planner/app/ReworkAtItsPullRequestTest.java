package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.porelo.StandingTasks;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.Work;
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
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** An issue built, sent back and started again, over the calls the planner makes to Porelo. */
@Timeout(60)
class ReworkAtItsPullRequestTest {

    private static final String ADDRESS = "https://forge.example/shop/pulls/7";

    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    /** The Porelo of the test: the tasks it keeps, and what it says of their pull requests. */
    private static final class Porelo extends ScriptedPorelo {
        final List<Map<String, Object>> starts = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> asked = new CopyOnWriteArrayList<>();

        final StandingTasks tasks =
                new StandingTasks("build", () -> this.merged || this.closed ? null : ADDRESS);

        /** Whether the first task was removed. */
        volatile boolean gone;

        /** Whether the pull request of the build was merged. */
        volatile boolean merged;

        /** Whether it was closed unmerged. */
        volatile boolean closed;

        /** Whether it says nothing of a pull request. */
        volatile boolean silent;

        @Override
        public Map<String, Object> call(
                final String method, final Map<String, Object> parameters, final Duration limit) {
            return switch (method) {
                case "Limits" -> Map.of();
                case "Agents" -> Map.of("agents", List.of());
                case "List" -> listed();
                case "Records" -> tasks.records(parameters);
                case "ReviewOpen" -> {
                    asked.add(parameters);
                    if (silent) {
                        throw new TaskRecords.Unanswered("echo marker");
                    }
                    yield open(parameters);
                }
                default -> throw new TaskRecords.Unanswered("echo marker");
            };
        }

        private Map<String, Object> listed() {
            return Map.of(
                    "tasks",
                    gone ? List.of() : tasks.rows(),
                    "startsHeld",
                    List.of(),
                    "usageReached",
                    List.of(),
                    "deputy",
                    Map.of("state", "NONE"));
        }

        private Map<String, Object> open(final Map<String, Object> parameters) {
            final boolean own =
                    parameters.get("place") instanceof Map<?, ?> place
                            && Boolean.TRUE.equals(place.get("ownPullRequest"));
            if (own && merged) {
                throw ScriptedPorelo.refusal("ReviewOpen", "NoPullRequest", Map.of());
            }
            final Map<String, Object> answer = new TreeMap<>();
            answer.put("head", COMMIT);
            answer.put("decision", merged ? "MERGED" : closed ? "CLOSED" : "OPEN");
            answer.put("points", List.of());
            answer.put("findings", 0);
            answer.put("held", 0);
            answer.put("complete", true);
            answer.put("version", "v1");
            answer.put("pullRequest", ADDRESS);
            if (merged) {
                answer.put("decisionSince", "2026-11-20T10:15:30Z");
                answer.put("mergedCommit", "f".repeat(40));
                answer.put("mergedHead", "main");
            }
            if (closed) {
                answer.put("decisionSince", "2026-11-20T10:15:30Z");
            }
            return answer;
        }

        @Override
        public void follow(
                final String method,
                final Map<String, Object> parameters,
                final Predicate<Map<String, Object>> reply) {
            if (method.equals("Start")) {
                starts.add(parameters);
                reply.test(tasks.start(parameters));
                return;
            }
            reply.test(listed());
            throw new TaskRecords.Unanswered("echo marker");
        }
    }

    // Harm: each part decides rightly alone, yet the planner as it is wired starts the rework as a
    // new task from main while the pull request is open, or asks for a merged one for ever.
    @Test
    void aReworkGoesOnInItsTaskWhileThePullRequestIsOpenAndStartsFromMainOnceItIsMerged()
            throws Exception {
        final Porelo porelo = new Porelo();
        final Store store = new Store();
        final Projects projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work));
        projects.put("project", "https://example.org/store.git", null);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final WorkService service = new WorkService(projects, changes);
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        final TaskWatch watch =
                new TaskWatch(
                        porelo,
                        (project, since) -> List.of(),
                        Set::of,
                        project -> true,
                        project -> {},
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        beans.registerSingleton("taskWatch", watch);
        watch.start();
        eventually(watch::answeredOnce);
        final OfferStarter starter =
                new PoreloConfiguration()
                        .offerStarter(
                                porelo,
                                projects,
                                service,
                                changes,
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                (project, since) -> List.of());
        try {
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 1);
            assertThat(porelo.starts.getFirst())
                    .as("the build is a new task")
                    .doesNotContainKey("task");
            end(porelo, service, projects);

            store.backTo("Backlog");
            assertThat(goesOnIn(service))
                    .as("the proposal names the task before the order")
                    .containsExactly("build");
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 2);
            assertThat(porelo.starts.get(1))
                    .as("the rework goes on in the task at its own pull request")
                    .containsEntry("task", "build")
                    .containsEntry("place", Map.of("ownPullRequest", true));
            end(porelo, service, projects);

            porelo.gone = true;
            store.backTo("Backlog");
            assertThat(goesOnIn(service)).as("no task, since it is gone").isNull();
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 3);
            assertThat(porelo.starts.get(2))
                    .as("the first task is gone, so a new one goes on in the pull request")
                    .containsEntry("goesOnIn", ADDRESS)
                    .doesNotContainKeys("task", "place");
            end(porelo, service, projects, "build-2");

            porelo.merged = true;
            store.backTo("Backlog");
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 4);
            assertThat(porelo.starts.get(3))
                    .as("the work is in main, so a new task starts from there")
                    .doesNotContainKeys("task", "place", "goesOnIn");
            assertThat(porelo.asked.getLast())
                    .as("the merged pull request was found by its kept address")
                    .containsEntry("place", Map.of("pullRequest", ADDRESS));
        } finally {
            starter.close();
            watch.close();
            changes.close();
        }
    }

    // Harm: Porelo keeps the key of a task's first start, so a rework found by its own key alone is
    // never seen to start or to end, and its issue waits for ever.
    @Test
    void aReworkInItsTaskIsFollowedFromRecordsThatKeepTheKeyOfItsFirstStart() throws Exception {
        final Porelo porelo = new Porelo();
        final Store store = new Store();
        final Projects projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work));
        projects.put("project", "https://example.org/store.git", null);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final WorkService service = new WorkService(projects, changes);
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        final TaskWatch watch =
                new TaskWatch(
                        porelo,
                        (project, since) -> List.of(),
                        Set::of,
                        project -> true,
                        project -> {},
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        beans.registerSingleton("taskWatch", watch);
        watch.start();
        eventually(watch::answeredOnce);
        final PoreloConfiguration wiring = new PoreloConfiguration();
        final OfferStarter starter =
                wiring.offerStarter(
                        porelo,
                        projects,
                        service,
                        changes,
                        Duration.ofMinutes(3),
                        beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                        beans.getBeanProvider(TaskWatch.class),
                        beans.getBeanProvider(org.fuin.porelo.planner.app.mock.MockMode.class),
                        (project, since) -> List.of());
        final TaskFollower follower =
                wiring.taskFollower(
                        porelo,
                        projects,
                        service,
                        beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                        new AccountedInMemory());
        try {
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 1);
            follows(follower, projects, "STARTED", "the build at work");
            porelo.tasks.ends("build", "Built");
            follows(follower, projects, "ENDED", "the build ended");
            porelo.tasks.lands("build", "feature/cart", COMMIT);
            follower.changed("project");
            eventually(() -> landed(projects));

            store.backTo("Backlog");
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 2);
            assertThat(porelo.tasks.runs("build")).as("Porelo runs the task again").isEqualTo(2);
            follows(follower, projects, "STARTED", "the rework at work under the first key");
            porelo.tasks.ends("build", "Reworked");
            follows(follower, projects, "ENDED", "the rework ended under the first key");
            assertThat(run(projects).offers().getLast().ended().answer())
                    .as("the answer of the rework, not that of the build")
                    .isEqualTo("Reworked");
        } finally {
            follower.close();
            starter.close();
            watch.close();
            changes.close();
        }
    }

    /** Waits until the last offer has the status the records show. */
    private static void follows(
            final TaskFollower follower,
            final Projects projects,
            final String status,
            final String what)
            throws Exception {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String seen = "";
        while (!seen.equals(status) && System.nanoTime() < end) {
            follower.changed("project");
            Thread.sleep(10);
            seen = run(projects).offers().getLast().status();
        }
        assertThat(seen).as(what).isEqualTo(status);
    }

    private static boolean landed(final Projects projects) {
        final Ended ended = run(projects).offers().getLast().ended();
        return ended != null && !ended.landed().isEmpty();
    }

    // Harm: the person is asked why nothing starts, and no open window shows it until something
    // else
    // is saved.
    @Test
    void theWindowsAreToldOfWhatThePullRequestMadeOfTheOffer() throws Exception {
        final Porelo porelo = new Porelo();
        final Store store = new Store();
        final Projects projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work));
        projects.put("project", "https://example.org/store.git", null);
        // Whether the offer's refusal stood in the record at each save the windows were told of.
        final List<Boolean> told = new CopyOnWriteArrayList<>();
        final ChangesRegistry changes =
                new ChangesRegistry(
                        telling(projects.tracker(), () -> told.add(refused(projects))),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final WorkService service = new WorkService(projects, changes);
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        final TaskWatch watch =
                new TaskWatch(
                        porelo,
                        (project, since) -> List.of(),
                        Set::of,
                        project -> true,
                        project -> {},
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        beans.registerSingleton("taskWatch", watch);
        watch.start();
        eventually(watch::answeredOnce);
        final OfferStarter starter =
                new PoreloConfiguration()
                        .offerStarter(
                                porelo,
                                projects,
                                service,
                                changes,
                                Duration.ofMillis(50),
                                beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                (project, since) -> List.of());
        try {
            order(service, projects, store);
            eventually(() -> porelo.starts.size() == 1);
            end(porelo, service, projects);

            porelo.silent = true;
            store.backTo("Backlog");
            // The order waits for the first pass and tells the windows itself.
            order(service, projects, store);
            assertThat(refused(projects)).as("nothing decided yet").isFalse();

            porelo.closed = true;
            porelo.silent = false;
            eventually(
                    () -> {
                        starter.changed("project");
                        return refused(projects);
                    });
            eventually(() -> told.contains(true));
            assertThat(porelo.starts).as("nothing started").hasSize(1);
        } finally {
            starter.close();
            watch.close();
            changes.close();
        }
    }

    private static @Nullable List<String> goesOnIn(final WorkService service) {
        return service.proposeStoryWork(
                        "project",
                        "ST1",
                        new org.fuin.porelo.contracts.planner.StoryWorkProposalRequest(
                                "Building", null))
                .repositories()
                .getFirst()
                .goesOnIn();
    }

    private static boolean refused(final Projects projects) {
        final Run run = run(projects);
        return run != null && run.offers().getLast().startRefusal() != null;
    }

    /** The projects given, with each save the windows are told of told to the test first. */
    private static BoardProjects telling(final BoardProjects projects, final Runnable saved) {
        return (BoardProjects)
                Proxy.newProxyInstance(
                        BoardProjects.class.getClassLoader(),
                        new Class<?>[] {BoardProjects.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("savesEnded")) {
                                saved.run();
                            }
                            try {
                                return method.invoke(projects, arguments);
                            } catch (final InvocationTargetException thrown) {
                                throw thrown.getCause();
                            }
                        });
    }

    private static Run run(final Projects projects) {
        return projects.work("project").snapshot().runs().get("ST1");
    }

    private static void order(
            final WorkService service, final Projects projects, final Store store) {
        final Run before = run(projects);
        service.orderStoryWork(
                "project",
                "ST1",
                () ->
                        new WorkService.StartBody(
                                new PlanRequests.Request(
                                        "project",
                                        "ST1",
                                        "Building",
                                        "UNATTENDED",
                                        Basis.of(store.board()),
                                        null,
                                        1,
                                        null,
                                        null,
                                        before == null ? null : before.id(),
                                        null,
                                        null),
                                null),
                WorkService.FindingsWrite.NONE);
    }

    /** The task of the build ran for the offer that waits, ended done and its work landed. */
    private static void end(
            final Porelo porelo, final WorkService service, final Projects projects) {
        end(porelo, service, projects, "build");
    }

    private static void end(
            final Porelo porelo,
            final WorkService service,
            final Projects projects,
            final String task) {
        porelo.tasks.ends(task, "Built");
        porelo.tasks.lands(task, "feature/cart", COMMIT);
        final Offer offer = run(projects).offers().getLast();
        final String box = "box-" + task;
        service.taskEvent(
                "project", task, new Report(offer.id(), Event.STARTED, box, "workstation", null));
        service.taskEvent(
                "project",
                task,
                new Report(
                        offer.id(),
                        Event.ENDED,
                        box,
                        "workstation",
                        new Ended(
                                Instant.EPOCH.toString(),
                                true,
                                "",
                                "Built",
                                0,
                                List.of(
                                        new NextStep.Landing(
                                                "feature/cart",
                                                "refs/landed/build/feature/cart",
                                                "origin/landed/build/feature/cart",
                                                COMMIT)))));
    }

    private static void eventually(final BooleanSupplier condition) throws Exception {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("the condition did not hold within 10 seconds");
            }
            Thread.sleep(10);
        }
    }

    /** One story with one issue, whose states the saves move. */
    private static final class Store implements PlanningStore {
        private final Work work =
                new Work(
                        Map.of(
                                "Building",
                                new WorkRule(
                                        List.of("Backlog"),
                                        "Review",
                                        null,
                                        null,
                                        WorkRule.Per.REPOSITORY,
                                        List.of("UNATTENDED"),
                                        "Build {story} {issues}",
                                        Map.of("codex", "model"),
                                        Roles.forRule(null, null))),
                        List.of());
        private volatile Board current = board("r1", "Backlog");
        private int saves = 1;

        private static Board board(final String revision, final String state) {
            return new Board(
                    new Revision(revision),
                    new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of())
                            .marked(List.of("Building"), "Review"),
                    List.of(
                            new Story(
                                    "ST1", "Story", state, "High", null, List.of("AA1"), "", null)),
                    List.of(
                            new Issue(
                                    "AA1", "alpha", "Issue", state, null, List.of(), null, null,
                                    "")),
                    ProjectRepository.named(List.of("alpha")));
        }

        /** The person moves the issue. */
        synchronized void backTo(final String state) {
            current = board("r" + ++saves, state);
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
        public synchronized Board save(final Revision revision, final Writes writes) {
            current =
                    board(
                            "r" + ++saves,
                            writes.issues()
                                    .getOrDefault("AA1", current.issues().getFirst().state()));
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
