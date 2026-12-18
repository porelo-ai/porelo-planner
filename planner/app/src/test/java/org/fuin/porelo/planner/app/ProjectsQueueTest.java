package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A GitHub project's saves handed to one queue per project, kept in an outbox beside its durable
 * work record: opened under the record's file guard, reconciled with the runs' pending marks,
 * resumed once the project is given, and drained before the project is given anew.
 */
class ProjectsQueueTest {

    private static final String A = "git@example.org:a/porelo-store.git";

    private static final String B = "git@example.org:b/porelo-store.git";

    private static final String GROUP_NONE = "00000000-0000-0000-0000-0000000000a1";

    private static final String GROUP_DONE = "00000000-0000-0000-0000-0000000000a2";

    private static final String GROUP_AGAIN = "00000000-0000-0000-0000-0000000000a3";

    private static final String GROUP_WINDOW = "00000000-0000-0000-0000-0000000000a4";

    @TempDir Path directory;

    /** What every queue and the registry did, in order. */
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());

    private final List<Fake> made = Collections.synchronizedList(new ArrayList<>());

    private final List<WorkRecord> opened = new ArrayList<>();

    private final List<Store> stores = new ArrayList<>();

    private Tracker tracker = Tracker.GITHUB;

    /** The groups a command of which was begun before, settled back to wait at open. */
    private java.util.Set<String> begunBefore = java.util.Set.of();

    /** Null makes the outbox fail to open. */
    private @Nullable List<CommandOutbox.Group> pending = List.of();

    @AfterEach
    void close() {
        opened.forEach(WorkRecord::close);
    }

    private WorkRecord durable() {
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        opened.add(records);
        return records;
    }

    /** Holds each store's write until counted down; null lets it write at once. */
    private volatile @Nullable CountDownLatch release;

    /** Counted down when a store's write began. */
    private final CountDownLatch atStore = new CountDownLatch(1);

    /** The board each store opens with. */
    private Board opening = boardAt("r1");

    /** A registry over real command runners and outboxes, its stores those of this test. */
    private Projects real(final WorkRecord records) {
        return new Projects(
                (project, repository, branch) -> {
                    final Store store = new Store(tracker);
                    store.board = opening;
                    store.release = release;
                    store.atStore = atStore;
                    stores.add(store);
                    return store;
                },
                records,
                new RunnerQueues());
    }

    private WorkRecord durable(final Duration drain) {
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false, drain);
        opened.add(records);
        return records;
    }

    /** The bean's destroy method as the planner's configuration names it. */
    private static String destroyOf(final String bean) {
        for (final java.lang.reflect.Method method :
                StoreConfiguration.class.getDeclaredMethods()) {
            if (method.getName().equals(bean)) {
                return method.getAnnotation(org.springframework.context.annotation.Bean.class)
                        .destroyMethod();
            }
        }
        throw new IllegalArgumentException(bean);
    }

    /** A context holding the record and the registry as the planner's configuration makes them. */
    private org.springframework.context.support.GenericApplicationContext context(
            final WorkRecord records) {
        final org.springframework.context.support.GenericApplicationContext context =
                new org.springframework.context.support.GenericApplicationContext();
        context.registerBean(
                "workRecord",
                WorkRecord.class,
                () -> records,
                bean -> bean.setDestroyMethodName(destroyOf("workRecord")));
        context.registerBean(
                "projects",
                Projects.class,
                () -> real(context.getBean(WorkRecord.class)),
                bean -> {
                    bean.setDestroyMethodName(destroyOf("projects"));
                    // As the configuration's parameter makes it: the registry is closed first.
                    bean.setDependsOn("workRecord");
                });
        context.refresh();
        return context;
    }

    /** Whether a second planner on the same state directory is refused its record now. */
    private boolean guardHeld() {
        return catchThrowable(() -> durable().open("alpha", A, null)) instanceof WorkRefusal;
    }

    private CompletableFuture<CommandOutcome> windowSave(final Projects projects) {
        final String group = java.util.UUID.randomUUID().toString();
        return CompletableFuture.supplyAsync(
                () ->
                        projects.queue("alpha", projects.store("alpha"))
                                .submit(
                                        new CommandGroup(
                                                group,
                                                List.of(
                                                        new Command.Comment(
                                                                group + "/0", "AA1", "x")))));
    }

    @Test
    void theShutdownDrainsEveryQueueBeforeTheRecordReleasesItsGuard() throws Exception {
        // Harm: a second planner opening the outbox while this one still writes a command of it.
        release = new CountDownLatch(1);
        final var context = context(durable(Duration.ofSeconds(10)));
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        final CompletableFuture<CommandOutcome> saving = windowSave(projects);
        assertThat(atStore.await(5, TimeUnit.SECONDS)).as("the group is at the store").isTrue();

        final CompletableFuture<Void> closing = CompletableFuture.runAsync(context::close);

        assertThat(catchThrowable(() -> closing.get(500, TimeUnit.MILLISECONDS)))
                .as("the shutdown waits for the group at the store")
                .isInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(guardHeld()).as("the guard held while the group writes").isTrue();
        release.countDown();
        closing.get(5, TimeUnit.SECONDS);
        assertThat(saving.get(5, TimeUnit.SECONDS)).isInstanceOf(CommandOutcome.Done.class);
        assertThat(guardHeld()).as("released once the group ended").isFalse();
    }

    @Test
    void aQueueNotDrainedAtShutdownKeepsItsRecordsGuardUntilThePlannerEnds() throws Exception {
        // Harm: the guard released early, so a second planner sends again what this one writes.
        release = new CountDownLatch(1);
        final var context = context(durable(Duration.ofMillis(200)));
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        final CompletableFuture<CommandOutcome> saving = windowSave(projects);
        assertThat(atStore.await(5, TimeUnit.SECONDS)).as("the group is at the store").isTrue();

        CompletableFuture.runAsync(context::close).get(5, TimeUnit.SECONDS);

        assertThat(guardHeld()).as("the guard stays held").isTrue();
        release.countDown();
        saving.get(5, TimeUnit.SECONDS);
    }

    @Test
    void theShutdownWaitsForTheSaveBeingWrittenAndLeavesTheQueuedOneForTheNextStart()
            throws Exception {
        // Harm: a save cut in the middle by a stop, or a stop that lasts until the whole queue is
        // written, or a queued save lost with it.
        release = new CountDownLatch(1);
        final WorkRecord records = durable(Duration.ofSeconds(10));
        final var context = context(records);
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        final ProjectQueues.Place place = records.place("alpha");
        queued(projects, "alpha", GROUP_DONE, GROUP_WINDOW);
        assertThat(atStore.await(5, TimeUnit.SECONDS)).as("the first is at the store").isTrue();

        final CompletableFuture<Void> closing = CompletableFuture.runAsync(context::close);
        assertThat(catchThrowable(() -> closing.get(500, TimeUnit.MILLISECONDS)))
                .as("the shutdown waits for the save being written")
                .isInstanceOf(java.util.concurrent.TimeoutException.class);
        release.countDown();
        closing.get(5, TimeUnit.SECONDS);

        assertThat(stores.getLast().writes).as("the first alone written").isEqualTo(1);
        assertLeftWaiting(place, GROUP_WINDOW);
    }

    @Test
    void aSaveLongerThanTheShutdownsBoundIsLeftBegunForTheNextStartToSettle() throws Exception {
        // Harm: a save cut by the stop taken for one never sent, and written twice.
        release = new CountDownLatch(1);
        final WorkRecord records = durable(Duration.ofMillis(200));
        final var context = context(records);
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        final ProjectQueues.Place place = records.place("alpha");
        queued(projects, "alpha", GROUP_DONE);
        assertThat(atStore.await(5, TimeUnit.SECONDS)).as("the save is at the store").isTrue();

        try {
            CompletableFuture.runAsync(context::close).get(5, TimeUnit.SECONDS);

            final CommandOutbox next = outboxAt(place);
            assertThat(next.open(ids -> opening))
                    .as("begun, so settled against the tracker before anything is sent")
                    .containsOnlyKeys(GROUP_DONE + "/0");
            next.close();
        } finally {
            release.countDown();
        }
    }

    @Test
    void theShutdownsTimeIsOneForAllProjects() throws Exception {
        // Harm: each project waits its own bound, so two that hang outlast systemd's and the
        // planner is killed before the last one closed its files.
        release = new CountDownLatch(1);
        final WorkRecord records = durable(Duration.ofSeconds(8));
        final var context = context(records);
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        projects.put("beta", B, null);
        queued(projects, "alpha", GROUP_DONE);
        queued(projects, "beta", GROUP_WINDOW);
        untilEachStoreWrites();

        records.ending(Duration.ofMillis(300));
        final CompletableFuture<Void> closing = CompletableFuture.runAsync(context::close);

        try {
            assertThat(closing)
                    .as("both projects closed within the stop's one time")
                    .succeedsWithin(Duration.ofSeconds(5));
        } finally {
            release.countDown();
            closing.get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void aStopBeginsNoQueuedSaveOfOneProjectWhileAnotherStillEndsItsOwn() throws Exception {
        // Harm: a project whose turn to close has not come goes on writing its queue, so a save
        // begun late in the stop is cut when its time is over.
        final WorkRecord records = durable(Duration.ofSeconds(10));
        final var context = context(records);
        final Projects projects = context.getBean(Projects.class);
        projects.put("alpha", A, null);
        projects.put("beta", B, null);
        final ProjectQueues.Place first = records.place("alpha");
        final ProjectQueues.Place second = records.place("beta");
        final CountDownLatch slow = new CountDownLatch(1);
        final CountDownLatch quick = new CountDownLatch(1);
        stores.get(0).release = slow;
        stores.get(1).release = quick;
        queued(projects, "alpha", GROUP_DONE, GROUP_WINDOW);
        queued(projects, "beta", GROUP_NONE, GROUP_AGAIN);
        untilEachStoreWrites();

        projects.stopping();
        quick.countDown();
        final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (stores.get(1).writes == 1 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(stores.get(1).writes)
                .as("the second project's queued save is not begun")
                .isEqualTo(1);
        slow.countDown();
        CompletableFuture.runAsync(context::close).get(10, TimeUnit.SECONDS);

        assertLeftWaiting(first, GROUP_WINDOW);
        assertLeftWaiting(second, GROUP_AGAIN);
    }

    /** Waits until each store holds its first write. */
    private void untilEachStoreWrites() throws InterruptedException {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stores.stream().anyMatch(store -> store.writes == 0)) {
            assertThat(System.nanoTime()).as("each is at its store").isLessThan(until);
            Thread.sleep(5);
        }
    }

    private static void queued(
            final Projects projects, final String project, final String... groups) {
        for (final String group : groups) {
            projects.queue(project, projects.store(project))
                    .queue(
                            new CommandGroup(
                                    group, List.of(new Command.Comment(group + "/0", "AA1", "x"))));
        }
    }

    private void assertLeftWaiting(final ProjectQueues.Place place, final String group) {
        final CommandOutbox next = outboxAt(place);
        assertThat(next.open(ids -> opening)).as("no save was cut").isEmpty();
        assertThat(next.pending())
                .as("the queued one waits for the next start")
                .extracting(CommandOutbox.Group::id)
                .containsExactly(group);
        next.close();
    }

    private static CommandOutbox outboxAt(final ProjectQueues.Place place) {
        return new CommandOutbox(
                place.environment(),
                place.directory(),
                place.project(),
                place.repository(),
                place.branch(),
                place.files());
    }

    @Test
    void aRestartSettlesTheRunsGroupsBeforeRepairAndWritesNothingTwice() throws Exception {
        // Harm: a run's command written twice after a restart, or a run's waiting group sent
        // behind its halt.
        final String flight = "00000000-0000-0000-0000-0000000000b1";
        final String waiting = "00000000-0000-0000-0000-0000000000b2";
        opening = finished("r1");
        final WorkRecord before = durable();
        before.open("alpha", A, null)
                .locked(
                        session -> {
                            session.write(
                                    new Snapshot(
                                            1,
                                            Map.of(
                                                    "ST1", marked("ST1", "1", flight),
                                                    "ST2", marked("ST2", "2", waiting))));
                            return true;
                        });
        final ProjectQueues.Place place = before.place("alpha");
        final CommandOutbox outbox =
                new CommandOutbox(
                        place.environment(),
                        place.directory(),
                        place.project(),
                        place.repository(),
                        place.branch(),
                        place.files());
        outbox.open(ids -> opening);
        final Command.Write written = finish(flight);
        outbox.enqueue(new CommandGroup(flight, List.of(written)));
        outbox.begin(written.id());
        outbox.enqueue(new CommandGroup(waiting, List.of(finish(waiting))));
        outbox.close();
        before.close();

        final WorkRecord records = durable();
        final Projects projects = real(records);
        final CountDownLatch resumed = new CountDownLatch(1);
        projects.onSaved(project -> resumed.countDown());
        projects.put("alpha", A, null);
        assertThat(resumed.await(5, TimeUnit.SECONDS)).as("the resume ended").isTrue();

        assertThat(stores.getLast().writes).as("nothing written again").isZero();
        assertThat(projects.held("alpha").groups())
                .as("neither run's group waits to be sent")
                .allSatisfy(
                        group ->
                                assertThat(group.commands())
                                        .allSatisfy(
                                                told ->
                                                        assertThat(told.state())
                                                                .isNotEqualTo(
                                                                        CommandOutbox.State
                                                                                .QUEUED)));
        final Snapshot after = records.open("alpha", A, null).locked(WorkRun.Session::read);
        assertThat(after.runs().values())
                .allSatisfy(
                        run -> {
                            assertThat(run.halted()).as("halted").isTrue();
                            assertThat(run.pending()).as("mark cleared").isNull();
                        });
    }

    @Test
    void aGroupResumedAtOpenIsNeverWrittenBetweenTheStagesOfAMoveOnItsIssue() throws Exception {
        // Harm: a save queued before a restart written between two stages of a move that holds
        // the work record's lock, so the move is saved other than it was judged.
        final String resumed = "00000000-0000-0000-0000-0000000000c1";
        final String first = "00000000-0000-0000-0000-0000000000c2";
        final String second = "00000000-0000-0000-0000-0000000000c3";
        opening = staging();
        // An issue the move does not name: unlocked, nothing keeps its write from the move's.
        queuedBefore(new CommandGroup(resumed, List.of(stage(resumed, "AB2", "Finished"))));

        // The resume begins only once the move holds the work record's lock.
        final CountDownLatch moving = new CountDownLatch(1);
        final Projects projects = resumedAfter(durable(), moving);
        final CountDownLatch told = new CountDownLatch(1);
        projects.onSaved(project -> told.countDown());
        projects.put("alpha", A, null);
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch firstWritten = new CountDownLatch(1);
        final CountDownLatch resumedWritten = new CountDownLatch(1);
        stores.getLast().onWrite =
                command -> {
                    try {
                        if (command.id().startsWith(resumed)) {
                            // Gated so that, unlocked, it lands right after the first stage.
                            firstWritten.await(10, TimeUnit.SECONDS);
                            order.add("resumed");
                            resumedWritten.countDown();
                        } else if (command.id().startsWith(first)) {
                            order.add("stage 1");
                            firstWritten.countDown();
                            resumedWritten.await(1, TimeUnit.SECONDS);
                        } else {
                            order.add("stage 2");
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                };
        final WorkRun work = projects.work("alpha");
        final org.fuin.porelo.planner.store.CommandQueue queue =
                projects.queue("alpha", projects.store("alpha"));

        work.gate()
                .movingIssues(
                        board -> java.util.Set.of("AA1"),
                        (running, runs) -> {
                            moving.countDown();
                            queue.submit(
                                    new CommandGroup(first, List.of(stage(first, "AA1", "Ready"))));
                            queue.submit(
                                    new CommandGroup(
                                            second, List.of(stage(second, "AA1", "Building"))));
                            return true;
                        });

        assertThat(told.await(10, TimeUnit.SECONDS)).as("the resume ended").isTrue();
        assertThat(order)
                .as("the resumed group written after the move's stages, never between them")
                .containsExactly("stage 1", "stage 2", "resumed");
    }

    @Test
    void aGroupResumedAtOpenIsWrittenOnlyAfterTheOutcomeOfASaveInFlightOnItsIssue()
            throws Exception {
        // Harm: a save queued before a restart written while a run's save or a stage result's save
        // of the same issue is in flight, so that save is settled against a board it never judged.
        final String resumed = "00000000-0000-0000-0000-0000000000c4";
        final String save = "00000000-0000-0000-0000-0000000000d1";
        opening = staging();
        queuedBefore(new CommandGroup(resumed, List.of(stage(resumed, "AA1", "Finished"))));
        final WorkRecord records = durable(Duration.ofSeconds(10));
        final CountDownLatch begin = new CountDownLatch(1);
        final Projects projects = resumedAfter(records, begin);
        final CountDownLatch told = new CountDownLatch(1);
        projects.onSaved(project -> told.countDown());
        projects.put("alpha", A, null);
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch written = new CountDownLatch(1);
        stores.getLast().onWrite =
                command -> {
                    order.add("resumed");
                    written.countDown();
                };
        // A save of AA1 marked in flight, as a run's save or a stage result's save marks it.
        final WorkRun.Record record = records.open("alpha", A, null);
        final WorkRun.Mark mark =
                record.mark(
                        save,
                        now ->
                                now.withRuns(
                                        now.generation(), Map.of("ST1", marked("ST1", "1", save))));

        try {
            begin.countDown();

            assertThat(written.await(1, TimeUnit.SECONDS))
                    .as("nothing written while the save flies")
                    .isFalse();
            order.add("outcome");
            record.outcome(
                    mark,
                    now -> now.withRuns(now.generation(), Map.of("ST1", run("ST1", "1", null))));
            assertThat(told.await(10, TimeUnit.SECONDS)).as("the resume ended").isTrue();
            assertThat(order)
                    .as("the resumed group written after the save's outcome")
                    .containsExactly("outcome", "resumed");
        } finally {
            // A mark already ended keeps the record as it is; a standing one would hold the close.
            record.abandon(mark);
        }
    }

    @Test
    void aStorysListResumedAtOpenIsWrittenOnlyAfterASaveInFlightOnAnIssueItTakesIn()
            throws Exception {
        // Harm: a queued change of a story's list written while a run of another story saves an
        // issue that list takes in, since only the story was waited for.
        final String resumed = "00000000-0000-0000-0000-0000000000c7";
        final String save = "00000000-0000-0000-0000-0000000000d3";
        final Board stages = staging();
        opening =
                new Board(
                        stages.revision(),
                        stages.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                        "ST1", "A story", "Idea", "High", null, List.of(), "",
                                        null)),
                        stages.issues(),
                        stages.repositories());
        queuedBefore(
                new CommandGroup(
                        resumed,
                        List.of(
                                new Command.SetStoryIssues(
                                        resumed + "/0",
                                        "ST1",
                                        List.of("AA1"),
                                        org.fuin.porelo.planner.store.Basis.of(opening),
                                        org.fuin.porelo.planner.store.Recheck.none()))));
        final WorkRecord records = durable(Duration.ofSeconds(10));
        final CountDownLatch begin = new CountDownLatch(1);
        final Projects projects = resumedAfter(records, begin);
        final CountDownLatch told = new CountDownLatch(1);
        projects.onSaved(project -> told.countDown());
        projects.put("alpha", A, null);
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch written = new CountDownLatch(1);
        stores.getLast().onWrite =
                command -> {
                    order.add("resumed");
                    written.countDown();
                };
        final WorkRun.Record record = records.open("alpha", A, null);
        final WorkRun.Mark mark =
                record.mark(
                        save,
                        now ->
                                now.withRuns(
                                        now.generation(), Map.of("ST2", marked("ST2", "1", save))));

        try {
            begin.countDown();

            assertThat(written.await(1, TimeUnit.SECONDS))
                    .as("nothing written while the issue's save flies")
                    .isFalse();
            order.add("outcome");
            record.outcome(
                    mark,
                    now -> now.withRuns(now.generation(), Map.of("ST2", run("ST2", "1", null))));
            assertThat(told.await(10, TimeUnit.SECONDS)).as("the resume ended").isTrue();
            assertThat(order)
                    .as("the list written after the save's outcome")
                    .containsExactly("outcome", "resumed");
        } finally {
            record.abandon(mark);
        }
    }

    @Test
    void aGroupResumedAtOpenBesideASaveThatOutlivesTheWaitStaysQueuedAndTheNextStillRuns()
            throws Exception {
        // Harm: a save queued before a restart written beside a save in flight on its issue that
        // did not end in time; or one such group keeping every later one from its run.
        final String held = "00000000-0000-0000-0000-0000000000c5";
        final String next = "00000000-0000-0000-0000-0000000000c6";
        final String save = "00000000-0000-0000-0000-0000000000d2";
        opening = staging();
        queuedBefore(
                new CommandGroup(held, List.of(stage(held, "AA1", "Finished"))),
                new CommandGroup(next, List.of(stage(next, "AB2", "Finished"))));
        final WorkRecord records = durable(Duration.ofMillis(300));
        final CountDownLatch begin = new CountDownLatch(1);
        final Projects projects = resumedAfter(records, begin);
        final CountDownLatch told = new CountDownLatch(1);
        projects.onSaved(project -> told.countDown());
        projects.put("alpha", A, null);
        final List<String> written = Collections.synchronizedList(new ArrayList<>());
        stores.getLast().onWrite = command -> written.add(command.id());
        final WorkRun.Record record = records.open("alpha", A, null);
        final WorkRun.Mark mark =
                record.mark(
                        save,
                        now ->
                                now.withRuns(
                                        now.generation(), Map.of("ST1", marked("ST1", "1", save))));
        try {
            begin.countDown();

            assertThat(told.await(10, TimeUnit.SECONDS)).as("the resume ended").isTrue();
            assertThat(written).as("only the next group written").containsExactly(next + "/0");
            assertThat(projects.held("alpha").groups())
                    .filteredOn(group -> group.id().equals(held))
                    .singleElement()
                    .satisfies(
                            group ->
                                    assertThat(group.commands())
                                            .as("the group still waits for the next open")
                                            .allSatisfy(
                                                    command ->
                                                            assertThat(command.state())
                                                                    .isEqualTo(
                                                                            CommandOutbox.State
                                                                                    .QUEUED)));
        } finally {
            record.abandon(mark);
        }
    }

    /**
     * Leaves the groups waiting in the project's outbox, as a stop before their run leaves them.
     */
    private void queuedBefore(final CommandGroup... groups) {
        final WorkRecord before = durable();
        before.open("alpha", A, null);
        final ProjectQueues.Place place = before.place("alpha");
        final CommandOutbox outbox =
                new CommandOutbox(
                        place.environment(),
                        place.directory(),
                        place.project(),
                        place.repository(),
                        place.branch(),
                        place.files());
        outbox.open(ids -> opening);
        for (final CommandGroup group : groups) {
            outbox.enqueue(group);
        }
        outbox.close();
        before.close();
    }

    /** A registry over real queues whose resume begins only once {@code begin} is counted down. */
    private Projects resumedAfter(final WorkRecord records, final CountDownLatch begin) {
        return new Projects(
                (project, repository, branch) -> {
                    final Store store = new Store(tracker);
                    store.board = opening;
                    stores.add(store);
                    return store;
                },
                records,
                (at, store, saved) ->
                        new ResumedAfter(new RunnerQueues().queue(at, store, saved), begin));
    }

    /** A board of two issues, AA1 and AB2, in the first state of a workflow of stages. */
    private static Board staging() {
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Idea", "Ready", "Building", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), null),
                List.of(),
                List.of(
                        new org.fuin.porelo.planner.store.Issue(
                                "AA1",
                                "porelo-store",
                                "Issue AA1",
                                "Idea",
                                null,
                                List.of(),
                                null,
                                null,
                                ""),
                        new org.fuin.porelo.planner.store.Issue(
                                "AB2",
                                "porelo-store",
                                "Issue AB2",
                                "Idea",
                                null,
                                List.of(),
                                null,
                                null,
                                "")),
                ProjectRepository.named(List.of("porelo-store")));
    }

    /** A group's one command, moving the issue into the state on the board it opens with. */
    private Command.Write stage(final String group, final String issue, final String state) {
        return new Command.Write(
                group + "/0",
                issue,
                new org.fuin.porelo.planner.store.Writes(Map.of(issue, state), Map.of()),
                org.fuin.porelo.planner.store.Basis.of(opening),
                org.fuin.porelo.planner.store.Recheck.none());
    }

    /** A real queue whose resume begins only once the latch is counted down. */
    private static final class ResumedAfter implements ProjectQueue {

        private final ProjectQueue queue;

        private final CountDownLatch begin;

        ResumedAfter(final ProjectQueue queue, final CountDownLatch begin) {
            this.queue = queue;
            this.begin = begin;
        }

        @Override
        public CommandOutcome submit(final CommandGroup group) {
            return queue.submit(group);
        }

        @Override
        public @Nullable CommandOutcome queue(final CommandGroup group) {
            return queue.queue(group);
        }

        @Override
        public void forget(final String group) {
            queue.forget(group);
        }

        @Override
        public Map<String, CommandOutbox.State> open(final Function<Set<String>, Board> board) {
            return queue.open(board);
        }

        @Override
        public List<CommandOutbox.Group> pending() {
            return queue.pending();
        }

        @Override
        public boolean fresh(final String group) {
            return queue.fresh(group);
        }

        @Override
        public void unqueue(final String group) {
            queue.unqueue(group);
        }

        @Override
        public void hold(final String group, final Throwable why) {
            queue.hold(group, why);
        }

        @Override
        public Thread resumeAside(final WorkRun work) {
            return Thread.ofPlatform()
                    .start(
                            () -> {
                                try {
                                    begin.await(10, TimeUnit.SECONDS);
                                    if (!queue.resumeAside(work)
                                            .join(java.time.Duration.ofSeconds(30))) {
                                        throw new IllegalStateException(
                                                "the work set aside did not end within 30 s");
                                    }
                                } catch (final InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
        }

        @Override
        public void takeNoMore() {
            queue.takeNoMore();
        }

        @Override
        public boolean drain(final Duration within) {
            return queue.drain(within);
        }

        @Override
        public HeldSaves held(final org.fuin.porelo.planner.core.RefusedEventResave runs) {
            return queue.held(runs);
        }
    }

    /** A run's command finishing ST1, as the store already shows it. */
    private Command.Write finish(final String group) {
        return new Command.Write(
                group + "/0",
                "ST1",
                new org.fuin.porelo.planner.store.Writes(Map.of(), Map.of("ST1", "Finished")),
                org.fuin.porelo.planner.store.Basis.of(opening),
                org.fuin.porelo.planner.store.Recheck.none());
    }

    private static Board finished(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1", "Story", "Finished", "High", null, List.of(), "", null)),
                List.of(),
                ProjectRepository.named(List.of("porelo-store")));
    }

    /** The registry the last queue was made for. */
    private @Nullable Projects current;

    private Projects projects(final WorkRecord records) {
        final Projects projects =
                new Projects(
                        (project, repository, branch) -> {
                            final Store store = new Store(tracker);
                            stores.add(store);
                            return store;
                        },
                        records,
                        (place, store, saved) -> {
                            final Fake fake = new Fake(place.repository(), store, saved);
                            made.add(fake);
                            return fake;
                        });
        current = projects;
        return projects;
    }

    @Test
    void aGitHubProjectsWindowAndRunsWriteThroughItsOneQueueResumedOnceGiven() throws Exception {
        // Harm: a run and a window save of one issue on two queues, racing; or groups resumed for
        // a project nobody can read yet.
        final Projects projects = projects(durable());

        projects.put("alpha", A, null);

        assertThat(made).hasSize(1);
        final Fake queue = made.getFirst();
        assertThat(projects.queue("alpha", projects.store("alpha"))).isSameAs(queue);
        final Object named = org.fuin.porelo.planner.core.WorkRunQueue.of(projects.work("alpha"));
        assertThat(named).as("the run's queue names a task's call").isInstanceOf(CallerQueue.class);
        final java.lang.reflect.Field wrapped = CallerQueue.class.getDeclaredField("queue");
        wrapped.setAccessible(true);
        assertThat(wrapped.get(named)).as("the run's queue").isSameAs(queue);
        assertThat(events).containsExactly("open " + A, "resume " + A);
        assertThat(queue.resumedGiven).as("resumed once the project is given").isTrue();
    }

    @Test
    void aLocalOrMemoryProjectKeepsTheDirectQueueAndNoOutbox() {
        // Harm: a local store's move split across queued writes, or the mock mode writing a file.
        tracker = Tracker.LOCAL_REFUSED;
        final Projects local = projects(durable());
        local.put("alpha", A, null);
        tracker = Tracker.GITHUB;
        final Projects memory = projects(new WorkRecord(Map.of(), true));
        memory.put("alpha", A, null);

        assertThat(made).isEmpty();
        assertThat(local.queue("alpha", local.store("alpha"))).isInstanceOf(DirectSaves.class);
        assertThat(memory.queue("alpha", memory.store("alpha"))).isInstanceOf(DirectSaves.class);
    }

    @Test
    void givenAnewTheOldQueueEndsItsGroupBeforeTheNewOutboxOpens() throws Exception {
        // Harm: an old runner still writing a command while a new outbox opens and runs it again,
        // so it is written twice.
        final Projects projects = projects(durable());
        projects.put("alpha", A, null);
        final Fake old = made.getFirst();
        old.hold = new CountDownLatch(1);
        final CompletableFuture<CommandOutcome> running =
                CompletableFuture.supplyAsync(
                        () ->
                                old.submit(
                                        new CommandGroup(
                                                GROUP_WINDOW,
                                                List.of(
                                                        new Command.Comment(
                                                                GROUP_WINDOW + "/0",
                                                                "AA1",
                                                                "A note.")))));
        assertThat(old.inside.await(5, TimeUnit.SECONDS)).as("the group is writing").isTrue();

        final CompletableFuture<Void> anew =
                CompletableFuture.runAsync(() -> projects.put("alpha", B, null));
        Thread.sleep(200);
        assertThat(made).as("no new outbox while the old group writes").hasSize(1);
        old.hold.countDown();
        anew.get(5, TimeUnit.SECONDS);
        running.get(5, TimeUnit.SECONDS);

        assertThat(old.writes.get()).as("written once").isEqualTo(1);
        assertThat(events)
                .containsSubsequence("write " + A, "drained " + A, "open " + B, "resume " + B);
    }

    @Test
    void aQueueNotDrainedInTimeLeavesTheProjectUnknownAndIsDrainedFirstNextTime() {
        // Harm: a project given again beside a runner of before that still writes.
        final Projects projects = projects(durable());
        projects.put("alpha", A, null);
        final Fake old = made.getFirst();
        old.drainFails = 1;

        assertThat(catchThrowable(() -> projects.put("alpha", B, null)))
                .isInstanceOf(WorkRefusal.class);
        assertThat(catchThrowable(() -> projects.store("alpha")))
                .as("the project is unknown")
                .isInstanceOf(Refusal.class);
        assertThat(made).hasSize(1);

        projects.put("alpha", B, null);

        assertThat(events).containsSubsequence("not drained " + A, "drained " + A, "open " + B);
    }

    @Test
    void aSecondPlannerOnTheSameStateIsRefusedBeforeItsOutboxIsMade() {
        // Harm: two planners settling and running one outbox file, each writing its commands.
        final WorkRecord first = durable();
        projects(first).put("alpha", A, null);
        final List<Fake> before = List.copyOf(made);

        final Throwable refused = catchThrowable(() -> projects(durable()).put("alpha", A, null));

        assertThat(refused).isInstanceOf(WorkRefusal.class);
        assertThat(made).as("no queue made for the second planner").isEqualTo(before);
    }

    @Test
    void aRunsGroupIsHeldBeforeItsRunIsHaltedAndDroppedOnlyWhenNothingOfItBegan() {
        // Harm: a run's moves written behind its halt; or a group that may stand in part dropped
        // from the owner account's view.
        final WorkRecord records = durable();
        records.open("alpha", A, null)
                .locked(
                        session -> {
                            session.write(
                                    new Snapshot(
                                            1,
                                            Map.of(
                                                    "ST1", marked("ST1", "1", GROUP_NONE),
                                                    "ST2", marked("ST2", "2", GROUP_DONE),
                                                    "ST3", marked("ST3", "3", GROUP_AGAIN))));
                            return true;
                        });
        pending =
                List.of(
                        group(GROUP_NONE, CommandOutbox.State.QUEUED),
                        group(GROUP_DONE, CommandOutbox.State.DONE),
                        group(GROUP_AGAIN, CommandOutbox.State.QUEUED),
                        group(GROUP_WINDOW, CommandOutbox.State.QUEUED));
        begunBefore = java.util.Set.of(GROUP_AGAIN);
        final Projects projects = projects(records);

        projects.put("alpha", A, null);

        assertThat(events)
                .containsExactly(
                        "open " + A,
                        "unqueue " + GROUP_NONE,
                        "hold " + GROUP_DONE,
                        "hold " + GROUP_AGAIN,
                        "resume " + A);
        assertThat(made.getFirst().marksWhenHeld)
                .as("each group settled while its run's mark still stood")
                .containsExactly(3, 3, 3);
        final Snapshot after = records.open("alpha", A, null).locked(WorkRun.Session::read);
        assertThat(after.runs().values())
                .allSatisfy(
                        run -> {
                            assertThat(run.halted()).as("halted").isTrue();
                            assertThat(run.pending()).as("mark cleared").isNull();
                        });
    }

    @Test
    void aStageResultsGroupIsDroppedWhenNothingOfItBeganAndHeldElse() {
        // Harm: the queue writes a result after the restart beside the hand-in that makes it anew.
        durable();
        pending =
                List.of(
                        group(GROUP_NONE, CommandOutbox.State.QUEUED),
                        group(GROUP_AGAIN, CommandOutbox.State.QUEUED),
                        group(GROUP_WINDOW, CommandOutbox.State.QUEUED));
        begunBefore = java.util.Set.of(GROUP_AGAIN);

        Projects.reconciled(
                new Fake(A, new Store(tracker), () -> {}),
                new Snapshot(
                        1,
                        Map.of(),
                        Map.of(),
                        Map.of("offer-1", saving(GROUP_NONE), "offer-2", saving(GROUP_AGAIN))));

        assertThat(events)
                .as("a window's group alone is left to the queue")
                .containsExactly("unqueue " + GROUP_NONE, "hold " + GROUP_AGAIN);
    }

    /** A stage's result whose save was in flight. */
    private static org.fuin.porelo.planner.core.HandedResults.Handed saving(final String save) {
        return new org.fuin.porelo.planner.core.HandedResults.Handed(
                org.fuin.porelo.planner.core.HandedResults.PENDING,
                "task",
                List.of("AA1"),
                List.of(),
                "",
                0,
                save);
    }

    @Test
    void aSaveTheQueueEndsOutsideAWindowsCallIsToldToTheListeners() {
        // Harm: windows showing the board before a group the queue ran again after a restart.
        final Projects projects = projects(durable());
        final List<String> told = new ArrayList<>();
        projects.onSaved(told::add);
        projects.put("alpha", A, null);

        made.getFirst().saved.run();

        assertThat(told).containsExactly("alpha");
    }

    @Test
    void aSaveTheQueueEndsOutsideAWindowsCallReachesTheWindowsStream() throws Exception {
        // Harm: a window that follows the project never told a group the queue ran again.
        final Projects projects = projects(durable());
        projects.put("alpha", A, null);
        final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (ChangesRegistry changes =
                new ChangesRegistry(projects, Duration.ofHours(1), scheduler)) {
            final var window = changes.subscribe("alpha");

            // The board the window is given first, before anything is saved.
            window.next(Duration.ofSeconds(2));
            // The queue wrote a group it ran again, and tells nobody's call of it.
            stores.getLast().board = boardAt("r2");
            made.getFirst().saved.run();

            assertThat(window.next(Duration.ofSeconds(2)).map(told -> told.revision().value()))
                    .as("the board after the save, told")
                    .contains("r2");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void aCallerHoldingTheStoreOfBeforeIsNotGivenTheNewQueue() {
        // Harm: a judgment made on the old project's board written through the new one's queue.
        final Projects projects = projects(durable());
        projects.put("alpha", A, null);
        final PlanningStore before = projects.store("alpha");
        projects.put("alpha", B, null);

        assertThat(catchThrowable(() -> projects.queue("alpha", before)))
                .isInstanceOf(StoreException.Busy.class);
    }

    @Test
    void anOutboxThatCannotOpenLeavesTheProjectUnknownAndItsQueueClosed() {
        // Harm: a project served while its outbox was not settled, or a queue left open beside the
        // next one.
        pending = null;
        final Projects projects = projects(durable());

        assertThat(catchThrowable(() -> projects.put("alpha", A, null)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(catchThrowable(() -> projects.store("alpha"))).isInstanceOf(Refusal.class);
        assertThat(events).containsExactly("open " + A, "drained " + A);
    }

    @Test
    void anOpenThatFailsAfterTheRecordReleasesItsGuardAndKeepsItsOwnFailure() {
        // Harm: a project whose open failed holding its record's guard, so no planner can open it
        // until a restart; or the failure's cause hidden behind a later one.
        pending = null;
        final Projects projects = projects(durable());

        final Throwable failed = catchThrowable(() -> projects.put("alpha", A, null));

        assertThat(failed)
                .as("the outbox's own failure")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outbox");
        assertThat(guardHeld()).as("the record's guard released").isFalse();
        assertThat(stores.getLast().retired).as("the store retired").isTrue();
    }

    private static Run marked(final String story, final String id, final String group) {
        return run(story, id, new PendingSave(group, List.of("AA" + id)));
    }

    /** A run of the story on issue AA and the id's number, its save in flight or none. */
    private static Run run(
            final String story, final String id, final @Nullable PendingSave pending) {
        return new Run(
                "00000000-0000-0000-0000-00000000000" + id,
                "plan-1",
                story,
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                Instant.EPOCH.toString(),
                List.of(),
                Map.of(),
                false,
                false,
                pending,
                java.util.Map.of(),
                java.util.List.of(),
                java.util.List.of());
    }

    private static CommandOutbox.Group group(final String id, final CommandOutbox.State state) {
        return new CommandOutbox.Group(
                new CommandOutbox.Source(A, ""),
                id,
                List.of(new CommandOutbox.Told(id + "/0", "Write", "AA1", state, null, List.of())),
                false,
                "");
    }

    /** A project's queue that records what the registry asks of it. */
    private final class Fake implements ProjectQueue {

        private final String repository;

        private final Runnable saved;

        private final CountDownLatch inside = new CountDownLatch(1);

        private final AtomicInteger writes = new AtomicInteger();

        private final AtomicInteger running = new AtomicInteger();

        private final List<Integer> marksWhenHeld = new ArrayList<>();

        private volatile @Nullable CountDownLatch hold;

        private int drainFails;

        private boolean resumedGiven;

        @Override
        public @Nullable CommandOutcome queue(final CommandGroup group) {
            throw new UnsupportedOperationException("This fake runs each save on its caller.");
        }

        Fake(final String repository, final PlanningStore store, final Runnable saved) {
            this.repository = repository;
            this.saved = saved;
        }

        @Override
        public CommandOutcome submit(final CommandGroup group) {
            running.incrementAndGet();
            try {
                events.add("write " + repository);
                writes.incrementAndGet();
                inside.countDown();
                final CountDownLatch latch = hold;
                if (latch != null) {
                    latch.await(5, TimeUnit.SECONDS);
                }
                return new CommandOutcome.Done(null, Map.of());
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } finally {
                synchronized (this) {
                    running.decrementAndGet();
                    notifyAll();
                }
            }
        }

        @Override
        public Map<String, CommandOutbox.State> open(final Function<Set<String>, Board> board) {
            events.add("open " + repository);
            if (pending == null) {
                throw new IllegalStateException("The outbox cannot be read.");
            }
            return Map.of();
        }

        @Override
        public List<CommandOutbox.Group> pending() {
            final List<CommandOutbox.Group> groups = pending;
            return groups != null ? groups : List.of();
        }

        @Override
        public boolean fresh(final String group) {
            return !begunBefore.contains(group)
                    && pending().stream()
                            .filter(each -> each.id().equals(group))
                            .flatMap(each -> each.commands().stream())
                            .allMatch(told -> told.state() == CommandOutbox.State.QUEUED);
        }

        @Override
        public void unqueue(final String group) {
            events.add("unqueue " + group);
            marks();
        }

        @Override
        public void hold(final String group, final Throwable why) {
            events.add("hold " + group);
            marks();
        }

        /** The record as it stands while a group is settled: the repair has not run yet. */
        private void marks() {
            marksWhenHeld.add(
                    (int)
                            opened
                                    .getLast()
                                    .open("alpha", repository, null)
                                    .locked(WorkRun.Session::read)
                                    .runs()
                                    .values()
                                    .stream()
                                    .filter(run -> run.pending() != null)
                                    .count());
        }

        @Override
        public Thread resumeAside(final WorkRun work) {
            events.add("resume " + repository);
            final Projects given = current;
            resumedGiven = given != null && catchThrowable(() -> given.store("alpha")) == null;
            return Thread.ofPlatform().start(() -> {});
        }

        @Override
        public HeldSaves held(final org.fuin.porelo.planner.core.RefusedEventResave runs) {
            return HeldSaves.NONE;
        }

        @Override
        public void takeNoMore() {
            events.add("takes no more " + repository);
        }

        @Override
        public synchronized boolean drain(final Duration within) {
            if (drainFails > 0) {
                drainFails--;
                events.add("not drained " + repository);
                return false;
            }
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (running.get() > 0 && System.nanoTime() < until) {
                try {
                    wait(50);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            events.add("drained " + repository);
            return true;
        }
    }

    private static Board boardAt(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                List.of(),
                List.of(),
                ProjectRepository.named(List.of("porelo-store")));
    }

    @Test
    void aSaveTheTrackerLimitedIsSentAgainByTheProjectsQueueOnceItsWaitPassed() throws Exception {
        // Harm: a save the tracker held back for a minute never sent again until the next start.
        final VirtualClock clock = new VirtualClock();
        final List<Duration> delays = Collections.synchronizedList(new ArrayList<>());
        final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());
        final Projects projects =
                new Projects(
                        (project, repository, branch) -> {
                            final Store store = new Store(tracker);
                            store.board = opening;
                            final AtomicInteger tried = new AtomicInteger();
                            store.onWrite =
                                    command -> {
                                        if (tried.getAndIncrement() == 0) {
                                            throw new StoreException.RateLimited(
                                                    "porelo-store",
                                                    "Too many calls.",
                                                    Duration.ofMinutes(1));
                                        }
                                    };
                            stores.add(store);
                            return store;
                        },
                        durable(),
                        new RunnerQueues(
                                clock,
                                org.fuin.porelo.wire.LimitFactors.DEFAULT,
                                (delay, task) -> {
                                    delays.add(delay);
                                    tasks.add(task);
                                    return () -> {};
                                }));
        projects.put("alpha", A, null);

        final CommandOutcome outcome = windowSave(projects).get(5, TimeUnit.SECONDS);

        assertThat(outcome).as("told it waits").isInstanceOf(CommandOutcome.Held.class);
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (tasks.isEmpty() && System.nanoTime() < end) {
            Thread.onSpinWait();
        }
        assertThat(delays)
                .as("its run set at the tracker's wait")
                .containsExactly(Duration.ofMinutes(1));
        assertThat(stores.getFirst().writes).as("not sent again meanwhile").isEqualTo(1);

        clock.pass(Duration.ofMinutes(1));
        tasks.getFirst().run();

        assertThat(stores.getFirst().writes).as("sent again once its wait passed").isEqualTo(2);
        assertThat(delays).as("nothing waits after it").hasSize(1);
    }

    /** A store of one board, of the given tracker. */
    private static final class Store implements PlanningStore {

        private volatile Board board = boardAt("r1");

        private final Tracker tracker;

        private volatile @Nullable CountDownLatch release;

        private volatile @Nullable CountDownLatch atStore;

        private volatile int writes;

        private volatile boolean retired;

        @Override
        public void retire() {
            retired = true;
        }

        Store(final Tracker tracker) {
            this.tracker = tracker;
        }

        @Override
        public Board board() {
            return board;
        }

        @Override
        public Board refresh() {
            return board;
        }

        @Override
        public Tracker tracker() {
            return tracker;
        }

        /** Runs at each write, given the command written. */
        private volatile java.util.function.Consumer<Command> onWrite = command -> {};

        /** Counts each write, held at the store until released. */
        @Override
        public org.fuin.porelo.planner.store.Written writeAlone(final Command command) {
            writes++;
            onWrite.accept(command);
            final CountDownLatch began = atStore;
            if (began != null) {
                began.countDown();
            }
            final CountDownLatch held = release;
            if (held != null) {
                try {
                    if (!held.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("never released");
                    }
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            return new org.fuin.porelo.planner.store.Written.Done(null, null);
        }
    }
}
