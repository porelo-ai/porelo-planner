package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds the tracker's part of a project to work beside a planner part that hangs, fails or is
 * missing, wired as the planner wires both: each told on a thread of its own.
 */
@Timeout(60)
class WorkBesideTrackerTest {

    private static final String OWN = "git@example.org:a/engine.git";

    private static final String LEFT = "00000000-0000-0000-0000-0000000000a1";

    private static final Duration SOON = Duration.ofMillis(50);

    @TempDir private Path state;

    private final List<Store> stores = new CopyOnWriteArrayList<>();

    /** The commands the tracker refuses. */
    private final List<String> refused = new CopyOnWriteArrayList<>();

    private final List<Runnable> ends = new ArrayList<>();

    /** Counted down at the end, so nothing made to hang outlasts its test. */
    private final CountDownLatch over = new CountDownLatch(1);

    @AfterEach
    void end() {
        over.countDown();
        ends.reversed().forEach(Runnable::run);
    }

    private Map<String, String> environment() {
        return Map.of("XDG_STATE_HOME", state.toString());
    }

    private TrackerProjects tracker() {
        final TrackerProjects tracker =
                new TrackerProjects(
                        (project, repository, branch) -> {
                            final Store store = new Store(refused);
                            stores.add(store);
                            return new TrackerProjects.Opened(store);
                        },
                        new ProjectFiles(
                                environment(),
                                false,
                                PrivateFiles.ofSystem(),
                                Duration.ofSeconds(5),
                                ""),
                        new RunnerQueues(),
                        TrackerTells.aside());
        ends.add(tracker::close);
        return tracker;
    }

    private Projects work(final TrackerProjects tracker, final Projects.RulesOf rules) {
        return work(tracker, new WorkRecord(environment(), false, Duration.ofMillis(500)), rules);
    }

    private Projects work(
            final TrackerProjects tracker, final WorkRecord records, final Projects.RulesOf rules) {
        return work(tracker, records, rules, Duration.ofMillis(200));
    }

    private Projects work(
            final TrackerProjects tracker,
            final WorkRecord records,
            final Projects.RulesOf rules,
            final Duration wait) {
        final Projects work =
                new Projects(
                        tracker,
                        rules,
                        records,
                        PlanVelocities.NONE,
                        Installation.READY,
                        UUID.randomUUID().toString(),
                        FeatureHolder.none(),
                        SOON,
                        wait);
        ends.add(
                () -> {
                    work.stopping();
                    work.forgetAll();
                    records.close();
                });
        return work;
    }

    // Harm: a listener that hangs or throws holds up the person's save, the board or the close.
    @Test
    void aListenerThatHangsOrThrowsHoldsUpNoSaveNoBoardAndNoClose() throws Exception {
        final TrackerProjects tracker = tracker();
        final CountDownLatch hangs = new CountDownLatch(1);
        tracker.tells(
                new TrackerListener() {
                    @Override
                    public void openedOrLeft(final String project) {
                        throw new IllegalStateException("the listener fails");
                    }

                    @Override
                    public void savesEnded(final String project) {
                        hangs.countDown();
                        hang();
                    }

                    @Override
                    public void boardRead(final String project, final Board board) {
                        throw new AssertionError("the listener fails");
                    }

                    @Override
                    public void followed(final String project, final boolean by) {}
                });
        tracker.put("alpha", OWN, null);

        for (int at = 0; at < 3; at++) {
            save(tracker, "c" + at);
            tracker.savesEnded("alpha");
            tracker.boardRead("alpha", tracker.store("alpha").board());
        }
        assertThat(hangs.await(5, TimeUnit.SECONDS)).as("the listener hangs").isTrue();
        save(tracker, "after");

        assertThat(stores.getLast().written).contains("c0", "c1", "c2", "after");
        inTime(tracker::close);
    }

    // Harm: two planners on one state directory send the same save twice.
    @Test
    void aSecondPlannerIsRefusedByTheTrackersOwnGuardWithNoPlannerPartAtAll() {
        tracker().put("alpha", OWN, null);

        assertThatThrownBy(() -> tracker().put("alpha", OWN, null))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.name())
                                        .as("the tracker's refusal")
                                        .isEqualTo("SavesUnavailable"));
        assertThat(state.resolve("porelo-planner/alpha/" + ProjectFiles.LOCK))
                .as("the guard's own file")
                .isRegularFile();
    }

    // Harm: a damaged or locked work record keeps a person from their board.
    @Test
    void aWorkRecordThatCannotBeReadOrLockedClosesNoBoard() throws Exception {
        final Path folder = folder();
        Files.writeString(folder.resolve("work.json"), "{\"version\":99999}");
        privately(folder.resolve("work.json"));
        final TrackerProjects tracker = tracker();
        final Projects work = work(tracker, (project, given) -> ProjectRules.NONE);

        work.put("alpha", OWN, null);
        save(tracker, "c1");

        assertThat(stores.getLast().written).containsExactly("c1");
        assertThatThrownBy(() -> work.work("alpha"))
                .as("a call of the plan says what is wrong")
                .isInstanceOf(WorkRefusal.class);

        Files.delete(folder.resolve("work.json"));
        until(() -> opens(work));
    }

    @Test
    void aWorkRecordAnotherProcessHoldsClosesNoBoardAndOpensOnceItIsLetGo() throws Exception {
        // Harm: the person's board waits for a lock of the planner.
        final Path folder = folder();
        final Path lock = Files.createFile(folder.resolve("work.lock"));
        privately(lock);
        final TrackerProjects tracker = tracker();
        final Projects work = work(tracker, (project, given) -> ProjectRules.NONE);
        try (FileChannel held = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            assertThat(held.tryLock()).isNotNull();

            work.put("alpha", OWN, null);
            save(tracker, "c1");

            assertThat(stores.getLast().written).containsExactly("c1");
            assertThatThrownBy(() -> work.work("alpha")).isInstanceOf(WorkRefusal.class);
        }
        until(() -> opens(work));
    }

    // Harm: work that hangs as it opens keeps every save and the planner's stop waiting.
    @Test
    void workThatHangsAsItOpensDelaysNoSaveNoOpenAnewAndNoStop() throws Exception {
        final TrackerProjects tracker = tracker();
        final CountDownLatch opening = new CountDownLatch(1);
        final Projects work =
                work(
                        tracker,
                        (project, given) -> {
                            opening.countDown();
                            hang();
                            return ProjectRules.NONE;
                        });
        work.put("alpha", OWN, null);
        assertThat(opening.await(5, TimeUnit.SECONDS)).as("the work opens").isTrue();

        inTime(() -> save(tracker, "c1"));
        inTime(() -> tracker.reopen("alpha", () -> {}));
        inTime(() -> save(tracker, "c2"));
        assertThatThrownBy(() -> work.work("alpha"))
                .as("a call of the plan is told to come back")
                .isInstanceOf(WorkRefusal.class);
        inTime(tracker::stopping);
        inTime(tracker::close);

        assertThat(stores.getFirst().written).containsExactly("c1");
        assertThat(stores.getLast().written).containsExactly("c2");
    }

    // Harm: a run's save left by a stop, whose planner part fails, blocks the person's save of the
    // same issue for ever, or is sent though nobody settles it.
    @Test
    void aRunsSaveLeftByAStopHoldsUpNobodyWhileTheWorkFailsAndGoesOnOnceItOpens() throws Exception {
        leftWaiting();
        final TrackerProjects tracker = tracker();
        final java.util.concurrent.atomic.AtomicBoolean fails =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final Projects work =
                work(
                        tracker,
                        (project, given) -> {
                            if (fails.get()) {
                                throw new IllegalStateException("the rules fail");
                            }
                            return ProjectRules.NONE;
                        });
        work.put("alpha", OWN, null);

        inTime(() -> save(tracker, "person"));
        Thread.sleep(200);
        assertThat(stores.getLast().written)
                .as("the person's alone; the run's waits for its run")
                .containsExactly("person");

        fails.set(false);
        until(() -> stores.getLast().written.contains(LEFT + "/0"));
        until(() -> settled(work));
        assertThat(runs(work)).as("the run whose save was written").noneMatch(Run::halted);
        assertThat(stores.getLast().written).containsExactly("person", LEFT + "/0");
    }

    // Harm: a run's save kept from another source closes the project's board for good.
    @Test
    void aRunsSaveKeptFromAnotherSourceLeavesTheProjectOpenAndIsNeverSent() throws Exception {
        leftWaiting();
        final TrackerProjects tracker = tracker();

        tracker.put("alpha", "git@example.org:a/other.git", null);
        save(tracker, "person");

        assertThat(stores.getLast().written).containsExactly("person");
        assertThat(tracker.held("alpha").groups())
                .as("kept aside for the person")
                .singleElement()
                .matches(CommandOutbox.Group::earlier);
    }

    // Harm: the window's board stands still while the work is being opened.
    @Test
    void aWindowsStreamIsToldThatTheWorkOpensWithoutWaitingForIt() throws Exception {
        final TrackerProjects tracker = tracker();
        final CountDownLatch opening = new CountDownLatch(1);
        final Projects work =
                work(
                        tracker,
                        new WorkRecord(environment(), false, Duration.ofMillis(500)),
                        (project, given) -> {
                            opening.countDown();
                            hang();
                            return ProjectRules.NONE;
                        },
                        Duration.ofSeconds(10));
        work.put("alpha", OWN, null);
        assertThat(opening.await(5, TimeUnit.SECONDS)).as("the work opens").isTrue();
        final java.util.concurrent.ScheduledExecutorService polls =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        ends.add(polls::shutdownNow);
        final ChangesRegistry changes = new ChangesRegistry(tracker, Duration.ofHours(1), polls);
        ends.add(changes::close);
        final WorkService.Follow follow =
                new WorkService(work, changes, new TaskHelds()).follow("alpha");

        final CompletableFuture<WorkFrames.Read> read =
                CompletableFuture.supplyAsync(() -> follow.work(board(), java.util.Set.of()));

        assertThat(read)
                .succeedsWithin(Duration.ofSeconds(1))
                .satisfies(
                        told ->
                                assertThat(told.unavailable())
                                        .as("the work, not open yet")
                                        .isNotNull());
    }

    // Harm: a stop in that state sends, loses or doubles the run's save.
    @Test
    void aStopWhileTheWorkFailsLeavesTheRunsSaveForTheNextStart() throws Exception {
        leftWaiting();
        final TrackerProjects tracker = tracker();
        work(
                        tracker,
                        (project, given) -> {
                            throw new IllegalStateException("the rules fail");
                        })
                .put("alpha", OWN, null);
        save(tracker, "person");
        inTime(tracker::stopping);
        inTime(tracker::close);
        assertThat(stores.getLast().written).containsExactly("person");

        final TrackerProjects next = tracker();
        final Projects work = work(next, (project, given) -> ProjectRules.NONE);
        work.put("alpha", OWN, null);

        until(() -> stores.getLast().written.contains(LEFT + "/0"));
        until(() -> opens(work) && settled(work));
        assertThat(runs(work)).noneMatch(Run::halted);
        assertThat(stores.getLast().written).containsExactly(LEFT + "/0");
    }

    // Harm: a mark whose save was held, refused or dropped blocks the run for ever, or one whose
    // save still waits is settled as lost and its run halted though the save lands later.
    @Test
    void aMarkIsSettledByWhatTheQueueKnowsAndNeverWhileItsSaveWaits() throws Exception {
        marked(LEFT);
        final TrackerProjects tracker = tracker();
        final Projects work = work(tracker, (project, given) -> ProjectRules.NONE);

        work.put("alpha", OWN, null);
        until(() -> opens(work) && settled(work));
        assertThat(runs(work))
                .as("nobody knows the save: the person looks")
                .singleElement()
                .matches(Run::halted);
    }

    @Test
    void aRunWhoseSaveTheTrackerRefusedStopsWaiting() throws Exception {
        // Harm: a refused save leaves its run waiting for ever.
        leftWaiting();
        refused.add(LEFT + "/0");
        final TrackerProjects tracker = tracker();
        final Projects work = work(tracker, (project, given) -> ProjectRules.NONE);

        work.put("alpha", OWN, null);

        until(() -> opens(work) && settled(work));
        assertThat(stores.getLast().written).isEmpty();
    }

    @Test
    void aCallThatMaySaveWaitsForNothingOfTheWorkNeitherBeforeNorAfterIt() throws Exception {
        // Harm: the person's save stands behind the lock of the runs' record.
        final TrackerProjects tracker = tracker();
        final WorkRecord records = new WorkRecord(environment(), false, Duration.ofMillis(300));
        final Projects work = work(tracker, records, (project, given) -> ProjectRules.NONE);
        work.put("alpha", OWN, null);
        until(() -> opens(work));
        final CountDownLatch locked = new CountDownLatch(1);
        final CompletableFuture<Boolean> holder =
                CompletableFuture.supplyAsync(
                        () ->
                                records.open("alpha", OWN, null)
                                        .locked(
                                                session -> {
                                                    locked.countDown();
                                                    hang();
                                                    return true;
                                                }));
        assertThat(locked.await(5, TimeUnit.SECONDS)).as("the record is locked").isTrue();
        final List<String> called = new CopyOnWriteArrayList<>();

        inTime(
                () -> {
                    try {
                        new PlanNoteHolds(work)
                                .doFilter(
                                        new org.springframework.mock.web.MockHttpServletRequest(
                                                "POST", "/projects/alpha/moves"),
                                        new org.springframework.mock.web.MockHttpServletResponse(),
                                        (request, response) -> {
                                            save(tracker, "c1");
                                            called.add("saved");
                                        });
                    } catch (final java.io.IOException | jakarta.servlet.ServletException failed) {
                        throw new IllegalStateException(failed);
                    }
                });

        assertThat(called).containsExactly("saved");
        assertThat(stores.getLast().written).containsExactly("c1");
        over.countDown();
        assertThat(holder).succeedsWithin(Duration.ofSeconds(5));
    }

    // Harm: the person's project given anew waits for a save of its runs, or that save is cut off.
    @Test
    void aProjectGivenAnewWaitsForNoSaveOfItsWorkWhichEndsOnItsOwnRecord() throws Exception {
        final TrackerProjects tracker = tracker();
        final WorkRecord records = new WorkRecord(environment(), false, Duration.ofMillis(300));
        final Projects work = work(tracker, records, (project, given) -> ProjectRules.NONE);
        work.put("alpha", OWN, null);
        until(() -> opens(work));
        final CountDownLatch saving = new CountDownLatch(1);
        final CountDownLatch free = new CountDownLatch(1);
        final CompletableFuture<Boolean> save =
                CompletableFuture.supplyAsync(
                        () ->
                                records.open("alpha", OWN, null)
                                        .locked(
                                                session -> {
                                                    saving.countDown();
                                                    hang(free);
                                                    session.write(new Snapshot(7, Map.of()));
                                                    return true;
                                                }));
        assertThat(saving.await(5, TimeUnit.SECONDS)).as("a save of the work").isTrue();

        inTime(() -> work.put("alpha", "git@example.org:a/other.git", null));
        inTime(() -> save(tracker, "c1"));

        assertThat(stores.getLast().written).containsExactly("c1");
        free.countDown();
        assertThat(save.handle((done, refused) -> refused == null || done == null))
                .succeedsWithin(Duration.ofSeconds(5));
        until(() -> opens(work));
    }

    private static void hang(final CountDownLatch until) {
        try {
            until.await();
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void hang() {
        hang(over);
    }

    private static boolean opens(final Projects work) {
        try {
            work.work("alpha");
            return true;
        } catch (final WorkRefusal | IllegalStateException notYet) {
            return false;
        }
    }

    private static java.util.Collection<Run> runs(final Projects work) {
        return work.work("alpha").snapshot().runs().values();
    }

    /** Whether the run waits for its save no more; it is hidden as long as it does. */
    private static boolean settled(final Projects work) {
        return !runs(work).isEmpty() && runs(work).stream().allMatch(run -> run.pending() == null);
    }

    private static void save(final TrackerProjects tracker, final String id) {
        final CommandQueue queue = tracker.queue("alpha", tracker.store("alpha"));
        queue.submit(new CommandGroup("g-" + id, List.of(new Command.Comment(id, "AA1", "x"))));
    }

    /** Runs a step that must end in a second, whatever the planner's part does. */
    private static void inTime(final Runnable step) {
        assertThat(CompletableFuture.runAsync(step)).succeedsWithin(Duration.ofSeconds(1));
    }

    private static void until(final BooleanSupplier condition) throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("came about in time").isTrue();
    }

    private Path folder() throws Exception {
        final WorkRecord made = new WorkRecord(environment(), false);
        made.open("alpha", OWN, null);
        made.close();
        final Path folder = state.resolve("porelo-planner/alpha");
        Files.deleteIfExists(folder.resolve("work.json"));
        Files.deleteIfExists(folder.resolve("work.lock"));
        return folder;
    }

    private static void privately(final Path file) throws Exception {
        Files.setPosixFilePermissions(
                file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }

    /** Leaves a run marked by a save, as a planner stopped in the middle of it. */
    private void marked(final String save) {
        final WorkRecord before = new WorkRecord(environment(), false);
        before.open("alpha", OWN, null)
                .locked(
                        session -> {
                            session.write(new Snapshot(1, Map.of("ST1", running(save))));
                            return true;
                        });
        before.close();
    }

    /** Leaves a run's save waiting in the outbox beside its mark. */
    private void leftWaiting() {
        marked(LEFT);
        final ProjectFiles files =
                new ProjectFiles(environment(), false, PrivateFiles.ofSystem(), Duration.ZERO, "");
        final ProjectQueues.Place place = files.hold("alpha", OWN, null);
        final CommandOutbox outbox =
                new CommandOutbox(
                        place.environment(),
                        place.directory(),
                        place.project(),
                        place.repository(),
                        place.branch(),
                        place.files());
        outbox.open(ids -> board());
        outbox.enqueue(
                new CommandGroup(
                        LEFT, List.of(new Command.Comment(LEFT + "/0", "AA1", "run")), true));
        outbox.close();
        files.close();
    }

    private static Run running(final @Nullable String save) {
        return new Run(
                "00000000-0000-0000-0000-000000000001",
                "plan-1",
                "ST1",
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
                save == null ? null : new PendingSave(save, List.of("AA1")),
                Map.of(),
                List.of(),
                List.of());
    }

    private static Board board() {
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Idea", "Building", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), null),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST1",
                                "Story",
                                "Building",
                                "High",
                                null,
                                List.of("AA1"),
                                "",
                                null)),
                List.of(
                        new Issue(
                                "AA1",
                                "engine",
                                "Issue AA1",
                                "Building",
                                null,
                                List.of(),
                                null,
                                null,
                                "")),
                ProjectRepository.named(List.of("engine")));
    }

    /** A tracker whose writes are noted. */
    private static final class Store implements PlanningStore {

        private final List<String> written = new CopyOnWriteArrayList<>();

        private final List<String> refused;

        Store(final List<String> refused) {
            this.refused = refused;
        }

        @Override
        public Board board() {
            return WorkBesideTrackerTest.board();
        }

        @Override
        public Board refresh() {
            return WorkBesideTrackerTest.board();
        }

        @Override
        public Tracker tracker() {
            return Tracker.adapter("github", "GitHub");
        }

        @Override
        public Written writeAlone(final Command command) {
            if (refused.contains(command.id())) {
                throw new org.fuin.porelo.planner.store.StoreException.Changed(List.of("AA1"));
            }
            written.add(command.id());
            return new Written.Done(null, null);
        }
    }
}
