package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

/** The opening of the kept projects at the planner's start, its retries and its end. */
class GivenProjectsStartTest {

    private static final GivenProjects.Project ALPHA =
            new GivenProjects.Project("alpha", "https://example.org/porelo/store.git", null);

    private static final Duration SOON = Duration.ofMillis(20);

    @TempDir Path dir;

    private Map<String, String> environment;

    private GivenProjects kept;

    /** The projects the opener was asked for, each try. */
    private final List<String> tried = new CopyOnWriteArrayList<>();

    private final List<String> retired = new CopyOnWriteArrayList<>();

    /** What the opener throws, or null to open a store. */
    private volatile @Nullable RuntimeException refused;

    /** An open waits on it. */
    private volatile CountDownLatch opening = new CountDownLatch(0);

    private final Projects projects = new Projects(this::open);

    private final ChangesRegistry changes =
            new ChangesRegistry(projects, Duration.ofHours(1), new NeverDue());

    /** A scheduler whose polls never come due, so no store is read. */
    private static final class NeverDue extends ScheduledThreadPoolExecutor {

        NeverDue() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(
                final Runnable command, final long delay, final TimeUnit unit) {
            return super.schedule(command, 1, TimeUnit.DAYS);
        }
    }

    private PlanningStore open(
            final String project, final String repository, final @Nullable String branch) {
        tried.add(project);
        final CountDownLatch gate = opening;
        boolean waiting = true;
        while (waiting) {
            try {
                gate.await(10, TimeUnit.SECONDS);
                waiting = false;
            } catch (final InterruptedException e) {
                // An open under way is not ended by the stop's interrupt.
            }
        }
        final RuntimeException failure = refused;
        if (failure != null) {
            throw failure;
        }
        return new PlanningStore() {
            @Override
            public Board board() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Board refresh() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void retire() {
                retired.add(project);
            }
        };
    }

    @BeforeEach
    void make() throws Exception {
        final Path state =
                Files.createDirectory(
                        dir.resolve("state"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        environment = Map.of("XDG_STATE_HOME", state.toString(), "HOME", dir.toString());
        kept = sameFile();
        kept.keepEachGiven(projects);
        kept.keep(ALPHA);
    }

    @AfterEach
    void close() {
        opening.countDown();
        changes.close();
        projects.forgetAll();
    }

    /** The kept projects' file through an object of its own, as another call reads it. */
    private GivenProjects sameFile() {
        return GivenProjects.kept(PrivateFiles.ofSystem(), environment, "");
    }

    private GivenProjectsStart start(final Duration pause, final Duration stopWait) {
        return new GivenProjectsStart(kept, projects, changes, pause, stopWait);
    }

    private static void until(final BooleanSupplier done, final String what)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what + " did not come within 10 s");
            }
            Thread.sleep(5);
        }
    }

    private static void ended(final List<Thread> threads) throws InterruptedException {
        for (final Thread thread : threads) {
            thread.join(Duration.ofSeconds(10));
            assertThat(thread.isAlive()).as("the opening of a kept project still runs").isFalse();
        }
    }

    @Test
    void aKeptProjectRefusedForALockedVaultIsOpenedOnceTheVaultOpens() throws Exception {
        // A planner started before the vault was unlocked would poll no board until a window
        // gave the project again.
        refused = new StoreException.VaultLocked("https://example.org");
        final List<Thread> threads = start(SOON, SOON).start();
        until(() -> tried.size() >= 2, "a second try");
        assertThat(projects.known("alpha")).as("known while the vault is locked").isFalse();

        refused = null;
        ended(threads);
        assertThat(projects.known("alpha")).as("known once the vault opened").isTrue();
        assertThat(changes.followedNames())
                .as("the projects polled with no window")
                .containsExactly("alpha");
    }

    @Test
    void aRemovalEndsTheRetriesOfAProjectNotOpenedYet() throws Exception {
        // A project removed while its open was still refused would be opened, and polled, as
        // soon as the refusal clears.
        refused = new StoreException.VaultLocked("https://example.org");
        final List<Thread> threads = start(SOON, SOON).start();
        until(() -> !tried.isEmpty(), "a first try");

        final ResponseEntity<Void> removed =
                new ProjectsController(projects, changes, kept).deleteProject("alpha");
        assertThat(removed.getStatusCode().value())
                .as("the removal of a project kept but not open")
                .isEqualTo(204);
        ended(threads);
        refused = null;
        assertThat(projects.known("alpha")).as("known after its removal").isFalse();
        assertThat(kept.read().projects()).as("the projects kept").isEmpty();
    }

    @Test
    void aRemovalThatEndsBeforeTheRetryOpensLeavesTheProjectUnknown() throws Exception {
        // A removal answered 204 would be undone: the project opened, polled and written back
        // into the file, so it is there again after every restart.
        final GivenProjects removals = sameFile();
        final ProjectsController controller = new ProjectsController(projects, changes, removals);
        final GivenProjectsStart start = start(SOON, SOON);
        final ThreadPoints<ResponseEntity<Void>> removing;
        final ThreadPoints<Void> retrying;
        synchronized (removals) {
            // The removal holds the project's lock and waits here, the file not changed yet.
            removing = ThreadPoints.start(() -> controller.deleteProject("alpha"));
            removing.reaches("remove");
            // The retry finds the project still kept and waits for the project's lock.
            retrying = ThreadPoints.run(() -> start.opened(ALPHA));
            retrying.reaches("opened");
        }
        assertThat(removing.task().get(10, TimeUnit.SECONDS).getStatusCode().value())
                .as("the removal")
                .isEqualTo(204);
        retrying.task().get(10, TimeUnit.SECONDS);

        assertThat(projects.known("alpha")).as("known after its removal").isFalse();
        assertThat(tried).as("the opens after the removal").isEmpty();
        assertThat(kept.read().projects()).as("the projects kept").isEmpty();
        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
    }

    @Test
    void aStoppedStartEndsItsRetriesAndOpensNoProject() throws Exception {
        // A retry that wakes after the registry and the work record closed would open a store,
        // take the record's file guard and start a queue nothing closes any more.
        refused = new StoreException.VaultLocked("https://example.org");
        final GivenProjectsStart start = start(Duration.ofHours(1), Duration.ofSeconds(10));
        final List<Thread> threads = start.start();
        until(() -> !tried.isEmpty(), "a first try");

        start.stop();
        for (final Thread thread : threads) {
            assertThat(thread.isAlive()).as("a retry running after the stop").isFalse();
        }
        refused = null;
        start.opened(ALPHA);
        assertThat(tried).as("the opens, none after the stop").hasSize(1);
        assertThat(projects.known("alpha")).as("known after the stop").isFalse();
        assertThat(start.start()).as("the threads a stopped start starts").isEmpty();
    }

    @Test
    void anOpenThatTakesTheStopsInterruptLeavesNoRetryAsleep() throws Exception {
        // A stop would wait its whole time for a retry that sleeps on, the interrupt gone with the
        // open it reached, and leave it behind.
        refused = new StoreException.VaultLocked("https://example.org");
        opening = new CountDownLatch(1);
        final GivenProjectsStart start = start(Duration.ofHours(1), Duration.ofSeconds(10));
        final List<Thread> threads = start.start();
        until(() -> !tried.isEmpty(), "the open");

        final ThreadPoints<Void> stopping = ThreadPoints.run(start::stop);
        stopping.reaches("join");
        opening.countDown();

        ended(threads);
        stopping.task().get(10, TimeUnit.SECONDS);
        assertThat(tried).as("the opens, none after the stop").hasSize(1);
    }

    @Test
    void anOpenThatOutlastsTheStopLeavesItsProjectUnknown() throws Exception {
        // An open still at its remote when the planner stops would leave a store open that the
        // registry, already emptied, never retires.
        opening = new CountDownLatch(1);
        final GivenProjectsStart start = start(SOON, SOON);
        final List<Thread> threads = start.start();
        until(() -> !tried.isEmpty(), "the open");

        start.stop();
        opening.countDown();
        ended(threads);
        assertThat(projects.known("alpha")).as("known after the stop").isFalse();
        assertThat(retired).as("the stores retired").containsExactly("alpha");
        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
    }
}
