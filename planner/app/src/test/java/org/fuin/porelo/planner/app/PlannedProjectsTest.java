package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The opening of the projects the rule plans, their states, their retries and their end. */
class PlannedProjectsTest {

    private static final String REPOSITORY = "https://example.org/porelo/store.git";

    private static final Duration SOON = Duration.ofMillis(20);

    /** The projects the opener was asked for, each try. */
    private final List<String> tried = new CopyOnWriteArrayList<>();

    private final List<String> retired = new CopyOnWriteArrayList<>();

    /** What the opener throws, or null to open a store. */
    private volatile @Nullable RuntimeException refused;

    /** An open waits on it. */
    private volatile CountDownLatch opening = new CountDownLatch(0);

    private final Projects projects = TestProjects.of(this::open);

    private final ChangesRegistry changes =
            new ChangesRegistry(projects.tracker(), Duration.ofHours(1), new NeverDue());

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

    @AfterEach
    void close() {
        opening.countDown();
        changes.close();
        projects.forgetAll();
    }

    private PlannedProjects planned(final Duration pause, final Duration stopWait) {
        return new PlannedProjects(projects, changes, pause, stopWait);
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

    @Test
    void aPlannedProjectRefusedForALockedVaultIsOpenedOnceTheVaultOpens() throws Exception {
        // A planner started before the vault was unlocked would poll no board until the person
        // restarted it.
        refused = new StoreException.VaultLocked("https://example.org");
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> tried.size() >= 2, "a second try");
        assertThat(projects.known("alpha")).as("known while the vault is locked").isFalse();
        assertThat(planned.state("alpha"))
                .as("the state while the vault is locked")
                .contains(PlannedProjects.State.VAULT_LOCKED);

        refused = null;
        until(() -> projects.known("alpha"), "the open");
        until(() -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.OPEN)), "open");
        assertThat(changes.followedNames())
                .as("no project polled with no window and no run at work")
                .isEmpty();
    }

    @Test
    void anOpenedProjectWithNoRunAtWorkIsNeitherReadNorPolledWithoutAWindow() throws Exception {
        // Harm: the planner reads and polls every project it plans from its start, though no
        // window shows it and no run of its own works there, which costs a GitHub request per
        // project and poll.
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        planned.plan("beta", REPOSITORY + ".beta", false);
        until(
                () -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.OPEN)),
                "alpha");
        until(() -> planned.state("beta").equals(Optional.of(PlannedProjects.State.OPEN)), "beta");

        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
    }

    @Test
    void aProjectWhoseRepositoryCannotBeReadIsUnreadableAndTriedAgain() throws Exception {
        // A planner with no window cannot be told to try again, so a repository fixed later must
        // be read without one.
        refused = new IllegalArgumentException("no planner.yml");
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(
                () -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.UNREADABLE)),
                "the unreadable state");

        refused = null;
        until(() -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.OPEN)), "open");
        assertThat(projects.known("alpha")).as("known once readable").isTrue();
    }

    @Test
    void aBusyOrUnreachableStoreLeavesTheProjectOpening() throws Exception {
        refused = new StoreException.Unreachable("porelo-store", "no route");
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> tried.size() >= 2, "a second try");

        assertThat(planned.state("alpha"))
                .as("a failure that passes is opening, not unreadable")
                .contains(PlannedProjects.State.OPENING);
    }

    @Test
    void aDropEndsTheRetriesOfAProjectNotOpenedYet() throws Exception {
        // A project dropped while its open was still refused would be opened, and polled, as soon
        // as the refusal clears.
        refused = new StoreException.VaultLocked("https://example.org");
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "a first try");

        planned.drop("alpha");
        refused = null;
        final int after = tried.size();
        Thread.sleep(200);

        assertThat(tried).as("no try after the drop").hasSize(after);
        assertThat(projects.known("alpha")).as("known after its drop").isFalse();
        assertThat(planned.state("alpha")).as("no state of a project not planned").isEmpty();
    }

    @Test
    void aDropOfAnOpenProjectRetiresItAndStopsFollowingIt() throws Exception {
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.OPEN)), "open");

        planned.drop("alpha");

        assertThat(projects.known("alpha")).as("known after its drop").isFalse();
        assertThat(retired).as("the store retired").containsExactly("alpha");
        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
    }

    @Test
    void aStoppedOpeningEndsItsRetriesAndOpensNoProject() throws Exception {
        // A retry that wakes after the registry and the work record closed would open a store,
        // take the record's file guard and start a queue nothing closes any more.
        refused = new StoreException.VaultLocked("https://example.org");
        final PlannedProjects planned = planned(Duration.ofHours(1), Duration.ofSeconds(10));
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "a first try");

        planned.stop();
        refused = null;
        planned.plan("beta", REPOSITORY, false);
        Thread.sleep(100);

        assertThat(tried).as("the opens, none after the stop").hasSize(1);
        assertThat(projects.known("alpha")).as("known after the stop").isFalse();
        assertThat(planned.state("beta")).as("a project planned after the stop").isEmpty();
    }

    @Test
    void anOpenThatTakesTheStopsInterruptLeavesNoRetryAsleep() throws Exception {
        // A stop would wait its whole time for a retry that sleeps on, the interrupt gone with the
        // open it reached, and leave it behind.
        refused = new StoreException.VaultLocked("https://example.org");
        opening = new CountDownLatch(1);
        final PlannedProjects planned = planned(Duration.ofHours(1), Duration.ofSeconds(10));
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "the open");

        final Thread stopping = Thread.ofVirtual().start(planned::stop);
        Thread.sleep(100);
        opening.countDown();
        stopping.join(Duration.ofSeconds(10));

        assertThat(stopping.isAlive()).as("the stop is waiting still").isFalse();
        assertThat(tried).as("the opens, none after the stop").hasSize(1);
    }

    @Test
    void anOpenThatOutlastsTheStopLeavesItsProjectUnknown() throws Exception {
        // An open still at its remote when the planner stops would leave a store open that the
        // registry, already emptied, never retires.
        opening = new CountDownLatch(1);
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "the open");

        planned.stop();
        opening.countDown();
        until(() -> !retired.isEmpty(), "the retirement");

        assertThat(projects.known("alpha")).as("known after the stop").isFalse();
        assertThat(retired).as("the stores retired").containsExactly("alpha");
        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
    }

    @Test
    void theThreadOfAnOpenedProjectIsLetGoSoALongRunLeaksNone() throws Exception {
        // Harm: every project added or changed in a planner that runs for months keeps its ended
        // thread and what it captured.
        final PlannedProjects planned = planned(SOON, SOON);
        for (int round = 0; round < 3; round++) {
            planned.plan("alpha" + round, REPOSITORY, false);
        }
        until(
                () ->
                        projects.known("alpha0")
                                && projects.known("alpha1")
                                && projects.known("alpha2"),
                "the opens");

        until(() -> planned.threadsHeld() == 0, "the ended threads let go");
    }

    @Test
    void aDropWhileTheOpenIsUnderWayRetiresWhatItOpenedAndLeavesNoneFollowed() throws Exception {
        // Harm: a project dropped while its store was still opening stays open and polled after
        // the open ends.
        opening = new CountDownLatch(1);
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "the open");

        final Thread dropping = Thread.ofVirtual().start(() -> planned.drop("alpha"));
        Thread.sleep(100);
        opening.countDown();
        dropping.join(Duration.ofSeconds(10));
        until(() -> !retired.isEmpty(), "the retirement");

        assertThat(projects.known("alpha")).as("known after its drop").isFalse();
        assertThat(retired).as("the store retired").containsExactly("alpha");
        assertThat(changes.followedNames()).as("the projects polled").isEmpty();
        assertThat(planned.state("alpha")).as("no state of a project dropped").isEmpty();
    }

    @Test
    void aRepositoryChangeWhileTheOpenIsUnderWayEndsWithOnlyTheNewRepositoryOpenAndFollowed()
            throws Exception {
        // Harm: the old repository's store stays open beside the new one, or neither is opened.
        opening = new CountDownLatch(1);
        final PlannedProjects planned = planned(SOON, SOON);
        planned.plan("alpha", REPOSITORY, false);
        until(() -> !tried.isEmpty(), "the open");

        final Thread changing =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    planned.drop("alpha");
                                    planned.plan("alpha", REPOSITORY + ".other", false);
                                });
        Thread.sleep(100);
        opening.countDown();
        changing.join(Duration.ofSeconds(10));
        until(() -> planned.state("alpha").equals(Optional.of(PlannedProjects.State.OPEN)), "open");

        assertThat(retired).as("the old store retired once").hasSize(1);
        assertThat(projects.known("alpha")).as("the new one is known").isTrue();
        assertThat(changes.followedNames())
                .as("not followed with no window and no run at work")
                .isEmpty();
    }
}
