package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The projects windows follow, each polled only while followed, and only on its own store. */
class ChangesRegistryTest {

    private final AtomicInteger opened = new AtomicInteger();

    private volatile boolean unreadable;

    private volatile @Nullable RuntimeException refreshRefused;

    private volatile @Nullable RuntimeException boardRefused;

    private final CountDownLatch slowRead = new CountDownLatch(1);

    private final CountDownLatch lateHandled = new CountDownLatch(1);

    private final Map<String, String> remote = new ConcurrentHashMap<>();

    private final AtomicInteger refreshes = new AtomicInteger();

    /** What the store was given to run when its board changed outside every call. */
    private volatile @Nullable Runnable changedAside;

    /** The revision the store answers once its board changed aside, or null before. */
    private volatile @Nullable String asideRevision;

    private final Projects projects =
            TestProjects.of((project, repository, branch) -> store(repository));

    private final ChangesRegistry registry =
            new ChangesRegistry(
                    projects.tracker(),
                    Duration.ofHours(1),
                    Executors.newSingleThreadScheduledExecutor());

    @AfterEach
    void close() {
        registry.close();
    }

    @Test
    void aSaveNoCallAnswersReadsNoBoardTheStoreDoesNotHoldYet() {
        // Harm: a save the runner makes on its own thread, as at open, reads the project's board
        // whole beside a window's call, asking the tracker and the token on the call's time.
        final AtomicInteger read = new AtomicInteger();
        final PlanningStore unread =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        read.incrementAndGet();
                        return boardAt("read");
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public java.util.Optional<Revision> held() {
                        return java.util.Optional.empty();
                    }
                };
        final Projects opened = TestProjects.of((project, repository, branch) -> unread);
        opened.put("alpha", "git@example.org:a/porelo-store.git", null);
        try (ChangesRegistry saves =
                new ChangesRegistry(
                        opened.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            saves.saved("alpha");
        }

        assertThat(read).as("the board was read for the save").hasValue(0);
    }

    @Test
    void aHeldPollLeavesAnotherProjectPolledWithinItsInterval() throws Exception {
        // Harm: one project's slow read stops every other project's polls and board updates.
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch otherPolled = new CountDownLatch(1);
        final PlanningStore first =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return boardAt("kept");
                    }

                    @Override
                    public Board refresh() {
                        return poll();
                    }

                    @Override
                    public Board poll() {
                        reading.countDown();
                        try {
                            if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "release was not counted down within 30 s");
                            }
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return board();
                    }
                };
        final PlanningStore second =
                new PlanningStore() {
                    private volatile Board board = boardAt("kept");

                    @Override
                    public Board board() {
                        return board;
                    }

                    @Override
                    public Board refresh() {
                        return poll();
                    }

                    @Override
                    public Board poll() {
                        board = boardAt("polled");
                        otherPolled.countDown();
                        return board;
                    }
                };
        final Projects several =
                TestProjects.of(
                        (project, repository, branch) -> project.equals("alpha") ? first : second);
        final Duration interval = Duration.ofSeconds(1);
        try (ChangesRegistry polled =
                new ChangesRegistry(
                        several.tracker(),
                        interval,
                        Executors.newSingleThreadScheduledExecutor())) {
            several.put("alpha", "one", null);
            several.put("beta", "two", null);
            polled.subscribe("alpha");
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("the first poll held").isTrue();

            final Changes.Subscription other = polled.subscribe("beta");

            // Held for good before, on the one scheduler thread; a busy machine gets a few seconds.
            assertThat(otherPolled.await(5, TimeUnit.SECONDS))
                    .as("the second project polled while the first is held")
                    .isTrue();
            assertThat(other.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                    .as("the second window receives its polled board while the first is held")
                    .contains("polled");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aHeldPollSchedulesItsNextPollOnlyAfterItEnds() throws Exception {
        // Harm: a slow project's timed polls pile up behind its read and keep fetching afterward.
        final HeldPoll store = new HeldPoll();
        final Projects several = TestProjects.of((project, repository, branch) -> store);
        final PollTimers timers = new PollTimers();
        final Duration interval = Duration.ofMillis(50);
        try (ChangesRegistry polled = new ChangesRegistry(several.tracker(), interval, timers)) {
            several.put("alpha", "one", null);
            polled.subscribe("alpha");
            final DuePoll first = timers.take();
            assertThat(first.delay()).as("the first poll is due at once").isEqualTo(Duration.ZERO);
            first.dispatch();
            final Thread worker = store.started();

            assertThat(worker.isVirtual()).as("the poll has its own virtual thread").isTrue();
            assertThat(worker.getName()).as("the poll names its project").isEqualTo("poll-alpha");
            assertThat(timers.due).as("no further poll is timed while this poll is held").isEmpty();

            store.release.countDown();
            worker.join(5000);
            assertThat(worker.isAlive()).as("the first poll ended").isFalse();
            final DuePoll next = timers.take();
            assertThat(next.delay())
                    .as("the next poll waits the interval after completion")
                    .isEqualTo(interval);
            next.dispatch();
            final Thread following = store.started();
            following.join(5000);
            assertThat(following.isAlive()).as("the next poll ended").isFalse();
            assertThat(store.polls.get()).as("each due poll reads the project once").isEqualTo(2);
        } finally {
            store.release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCancelledTimerStartsNoPollEvenWhenItsCallbackIsDelivered(final boolean closeRegistry)
            throws Exception {
        // Harm: a due callback starts a read after the last window left or the planner stopped.
        final HeldPoll store = new HeldPoll();
        final Projects several = TestProjects.of((project, repository, branch) -> store);
        final PollTimers timers = new PollTimers();
        try (ChangesRegistry polled =
                new ChangesRegistry(several.tracker(), Duration.ofMillis(50), timers)) {
            several.put("alpha", "one", null);
            final Changes.Subscription subscription = polled.subscribe("alpha");
            final DuePoll due = timers.take();
            if (closeRegistry) {
                polled.close();
            } else {
                subscription.close();
            }

            store.release.countDown();
            due.dispatch();

            assertThat(due.future().isCancelled()).as("the pending timer is cancelled").isTrue();
            assertThat(store.polls.get()).as("no read starts after cancellation").isZero();
            assertThat(timers.due).as("no further poll is scheduled").isEmpty();
        } finally {
            store.release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aHeldPollCancelledMeanwhileSchedulesNothingAndOnlyTheRegistrysCloseInterruptsIt(
            final boolean closeRegistry) throws Exception {
        // Harm: a cancelled project polled again once the poll under way ends, or a planner that
        // stops while a read it no longer needs goes on.
        final HeldPoll store = new HeldPoll();
        final Projects several = TestProjects.of((project, repository, branch) -> store);
        final PollTimers timers = new PollTimers();
        try (ChangesRegistry polled =
                new ChangesRegistry(several.tracker(), Duration.ofMillis(50), timers)) {
            several.put("alpha", "one", null);
            final Changes.Subscription subscription = polled.subscribe("alpha");
            timers.take().dispatch();
            final Thread worker = store.started();
            if (closeRegistry) {
                polled.close();
            } else {
                subscription.close();
            }

            assertThat(store.interrupted.await(closeRegistry ? 5000 : 200, TimeUnit.MILLISECONDS))
                    .as("the poll under way interrupted, when the registry closed")
                    .isEqualTo(closeRegistry);
            store.release.countDown();
            worker.join(5000);

            assertThat(worker.isAlive()).as("the late poll ended").isFalse();
            assertThat(store.polls.get())
                    .as("only the poll begun before cancellation ran")
                    .isEqualTo(1);
            assertThat(timers.due).as("the late completion schedules no further poll").isEmpty();
        } finally {
            store.release.countDown();
        }
    }

    @Test
    void aProjectFollowedAgainWhileItsPollRunsWaitsForItBeforeItsFirstPoll() throws Exception {
        // Harm: two timed polls of one project at once, after its last window left and a new one
        // came while the old poll still read.
        final HeldPoll store = new HeldPoll();
        final Projects several = TestProjects.of((project, repository, branch) -> store);
        final PollTimers timers = new PollTimers();
        try (ChangesRegistry polled =
                new ChangesRegistry(several.tracker(), Duration.ofMillis(50), timers)) {
            several.put("alpha", "one", null);
            final Changes.Subscription window = polled.subscribe("alpha");
            timers.take().dispatch();
            final Thread first = store.started();
            // The last window leaves while the poll reads, and a new one comes.
            window.close();
            polled.subscribe("alpha");
            timers.take().dispatch();

            assertThat(store.workers.poll(300, TimeUnit.MILLISECONDS))
                    .as("a second poll while the first still reads")
                    .isNull();
            assertThat(store.polls.get()).as("reads of the project at once").isEqualTo(1);
            store.release.countDown();
            first.join(5000);
            final Thread second = store.started();
            second.join(5000);
            assertThat(store.polls.get())
                    .as("the new following's poll, after the first")
                    .isEqualTo(2);
        } finally {
            store.release.countDown();
        }
    }

    private record DuePoll(Runnable call, Duration delay, ScheduledFuture<?> future) {
        void dispatch() throws InterruptedException {
            final Thread timer = Thread.ofVirtual().name("poll-timer-test").start(call);
            timer.join(5000);
            assertThat(timer.isAlive()).as("the timer returns while the poll reads").isFalse();
        }
    }

    /** Delivers due callbacks explicitly, including one already handed out when cancelled. */
    private static final class PollTimers extends ScheduledThreadPoolExecutor {
        private final BlockingQueue<DuePoll> due = new LinkedBlockingQueue<>();

        PollTimers() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(
                final Runnable command, final long delay, final TimeUnit unit) {
            final ScheduledFuture<?> future = super.schedule(command, 1, TimeUnit.DAYS);
            due.add(new DuePoll(command, Duration.ofNanos(unit.toNanos(delay)), future));
            return future;
        }

        DuePoll take() throws InterruptedException {
            final DuePoll next = due.poll(5, TimeUnit.SECONDS);
            assertThat(next).as("the next scheduled poll").isNotNull();
            return java.util.Objects.requireNonNull(next);
        }
    }

    /** Holds its poll until released, so its late end can be observed. */
    private static final class HeldPoll implements PlanningStore {
        private final AtomicInteger polls = new AtomicInteger();
        private final BlockingQueue<Thread> workers = new LinkedBlockingQueue<>();
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);

        @Override
        public Board board() {
            return boardAt("kept");
        }

        @Override
        public Board refresh() {
            return board();
        }

        @Override
        public Board poll() {
            polls.incrementAndGet();
            workers.add(Thread.currentThread());
            boolean stopped = false;
            while (release.getCount() != 0) {
                try {
                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release was not counted down within 30 s");
                    }
                } catch (final InterruptedException e) {
                    interrupted.countDown();
                    stopped = true;
                }
            }
            if (stopped) {
                Thread.currentThread().interrupt();
            }
            return board();
        }

        Thread started() throws InterruptedException {
            final Thread worker = workers.poll(5, TimeUnit.SECONDS);
            assertThat(worker).as("the poll started").isNotNull();
            return java.util.Objects.requireNonNull(worker);
        }
    }

    @Test
    void aProjectGivenAnewEndsItsStreamsSoTheyReadItsNewStore() throws Exception {
        // A stream kept on the retired store would show a repository no longer given.
        projects.put("alpha", "one", null);
        final Changes.Subscription one = registry.subscribe("alpha");
        projects.put("alpha", "two", null);
        assertThat(one.open()).as("the stream on the old store").isFalse();
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
        final Changes.Subscription two = registry.subscribe("alpha");
        assertThat(two.first().revision().value()).as("the new store's board").isEqualTo("two");
        assertThat(registry.followedProjects()).as("followed anew").isEqualTo(1);
        one.close();
        assertThat(registry.followedProjects())
                .as("the old stream's end leaves the new one followed")
                .isEqualTo(1);
    }

    @Test
    void aListenerIsToldWhileAWindowFollowsAProject() throws Exception {
        // Harm: where work waits is read for a project no window follows any more, or never
        // read while one does.
        final java.util.List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        projects.onFollowed((project, by) -> told.add((by ? "followed " : "left ") + project));
        projects.put("alpha", "one", null);
        final Changes.Subscription one = registry.subscribe("alpha");
        untilTold(told, "followed alpha");
        final Changes.Subscription two = registry.subscribe("alpha");
        one.close();
        assertThat(told)
                .as("followed once, a second window changes nothing")
                .containsExactly("followed alpha");
        two.close();
        untilTold(told, "followed alpha", "left alpha");
        final Changes.Subscription three = registry.subscribe("alpha");
        untilTold(told, "followed alpha", "left alpha", "followed alpha");
        projects.forgetAll();
        untilTold(told, "followed alpha", "left alpha", "followed alpha", "left alpha");
        assertThat(three.open()).isFalse();
    }

    /** Waits for the listener: a thread telling the project something else tells this one too. */
    private static void untilTold(final List<String> told, final String... expected)
            throws InterruptedException {
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!told.equals(List.of(expected)) && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(told).as("what the listener was told").containsExactly(expected);
    }

    @Test
    void aForgottenProjectEndsItsStreams() throws Exception {
        projects.put("alpha", "one", null);
        final Changes.Subscription one = registry.subscribe("alpha");
        projects.forgetAll();
        assertThat(one.open()).as("the stream").isFalse();
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
    }

    @Test
    void aBoardThatCannotBeReadLeavesNothingPolled() throws Exception {
        // A project followed by no one would be fetched every few minutes forever.
        projects.put("alpha", "one", null);
        unreadable = true;
        assertThatThrownBy(() -> registry.subscribe("alpha"))
                .as("the first board")
                .isInstanceOf(StoreException.Unreadable.class);
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
    }

    @Test
    void aRefreshWithNoStreamFetchesButFollowsNothing() throws Exception {
        projects.put("alpha", "one", null);
        assertThat(registry.refresh("alpha")).as("the revision").isEqualTo("one");
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
    }

    @Test
    void aRefreshBeforeTheFirstBoardOfAStoreThatReadsAloneAnswersAtOnce() throws Exception {
        // Harm: a large project's first read outlasts the window's 30 s, so its Reload shows "the
        // planner did not answer" while the read goes on.
        projects.put("alpha", "alone", null);
        try {
            final CompletableFuture<@Nullable String> answered =
                    CompletableFuture.supplyAsync(() -> registry.refresh("alpha"));
            assertThat(answered.get(5, TimeUnit.SECONDS))
                    .as("the revision held, none before the first board")
                    .isNull();
        } finally {
            slowRead.countDown();
        }
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
    }

    @Test
    void closingTheRegistryEndsEveryStream() throws Exception {
        // Streams left waiting would hold the planner's stop.
        projects.put("alpha", "one", null);
        final Changes.Subscription one = registry.subscribe("alpha");
        registry.close();
        assertThat(one.open()).as("the stream").isFalse();
    }

    @Test
    void aSlowFirstReadOfOneProjectHoldsNoOtherProjectsStream() throws Exception {
        // A clone over a slow network would hang every window of every project.
        projects.put("alpha", "slow", null);
        projects.put("beta", "one", null);
        final Thread slow = Thread.ofVirtual().start(() -> registry.subscribe("alpha"));
        Thread.sleep(200);
        try {
            final CompletableFuture<Changes.Subscription> other =
                    CompletableFuture.supplyAsync(() -> registry.subscribe("beta"));
            assertThat(other.get(5, TimeUnit.SECONDS).first().revision().value())
                    .as("the other project's board while the first read hangs")
                    .isEqualTo("one");
        } finally {
            slowRead.countDown();
            if (!slow.join(java.time.Duration.ofSeconds(30))) {
                throw new IllegalStateException("slow did not end within 30 s");
            }
        }
    }

    @Test
    void aProjectIsFetchedAsSoonAsAWindowFollowsIt() throws Exception {
        // A planner just started answers its clones as an earlier run left them; waiting a whole
        // interval for the first fetch shows the person faults that are long fixed.
        projects.put("alpha", "one", null);
        remote.put("one", "two");
        final Changes.Subscription one = registry.subscribe("alpha");
        assertThat(one.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                .as("the remote's board, long before the hour's poll")
                .contains("two");
        one.close();
    }

    @Test
    void aFollowedProjectIsPolledUntilItsLastStreamEnds() throws Exception {
        // A push elsewhere would never show, or Git would be called for nobody forever.
        try (ChangesRegistry polled =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofMillis(50),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = polled.subscribe("alpha");
            final Changes.Subscription two = polled.subscribe("alpha");
            remote.put("one", "two");
            assertThat(one.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                    .as("the push, without a refresh")
                    .contains("two");
            one.close();
            assertThat(polled.followedProjects()).as("followed while one is left").isEqualTo(1);
            two.close();
            assertThat(polled.followedProjects()).as("nothing followed").isZero();
            Thread.sleep(200);
            final int after = refreshes.get();
            Thread.sleep(300);
            assertThat(refreshes.get()).as("no fetch once nobody follows").isEqualTo(after);
        }
    }

    @Test
    void aFetchRefusedForAMissingForgeAccessEndsTheStreamAndAnotherFailureDoesNot()
            throws Exception {
        // Harm: the window keeps showing a live board while the person's access is gone, never
        // told the refusal and never offered to hand a token on; or every passing failure ends
        // the stream.
        try (ChangesRegistry polled =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofMillis(20),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = polled.subscribe("alpha");
            refreshRefused = new StoreException.Unreachable("porelo-store", "timed out");
            final int before = refreshes.get();
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (refreshes.get() < before + 3 && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertThat(refreshes.get())
                    .as("fetches that failed")
                    .isGreaterThanOrEqualTo(before + 3);
            assertThat(one.open()).as("the stream after fetches that failed").isTrue();

            refreshRefused = new StoreException.NoForgeAccess("https://github.com", null);
            while (one.open() && System.nanoTime() < end + TimeUnit.SECONDS.toNanos(5)) {
                Thread.sleep(10);
            }
            assertThat(one.open()).as("the stream after the forge refused the access").isFalse();
            assertThat(polled.followedProjects()).as("nothing followed").isZero();
        }
    }

    @Test
    void aBoardItsStoreChangedAsideIsToldToTheWindowsWithoutAPoll() throws Exception {
        // Harm: the labels' warnings read after the first board reached a window only at its
        // next poll, minutes later.
        projects.put("alpha", "one", null);
        remote.put("one", "two");
        final Changes.Subscription one = registry.subscribe("alpha");
        final Runnable told = changedAside;
        assertThat(told).as("the store given what it tells").isNotNull();
        // The poll a new follower starts has told its board, so only the tell below tells another.
        assertThat(one.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                .as("the first poll's board")
                .contains("two");

        asideRevision = "labelled";
        java.util.Objects.requireNonNull(told).run();

        assertThat(one.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                .as("the board told to the window")
                .contains("labelled");
        assertThat(refreshes).as("no poll for it").hasValue(1);
        one.close();
    }

    @Test
    void aReadAfterASaveThatFailsNeverReplacesTheSavesAnswer() throws Exception {
        // Harm: a save answered with the read's failure instead of its own refusal or board, so
        // the window is offered no token, or told a written save failed and makes it again.
        projects.put("alpha", "one", null);
        remote.put("one", "two");
        final Changes.Subscription one = registry.subscribe("alpha");
        // The first poll has read, so only the save's own read meets the refusal below.
        assertThat(one.next(Duration.ofSeconds(5)).map(board -> board.revision().value()))
                .as("the first poll's board")
                .contains("two");
        boardRefused = new StoreException.Unreachable("porelo-store", "timed out");
        registry.saved("alpha");
        assertThat(one.open()).as("the stream after a read that failed").isTrue();

        boardRefused = new StoreException.NoForgeAccess("https://github.com", "Issues");
        registry.saved("alpha");
        assertThat(one.open()).as("the stream after the forge refused the read").isFalse();
        assertThat(registry.followedProjects()).as("nothing followed").isZero();
    }

    @Test
    void aReadOfARetiredStoreThatFailsLateLeavesNoFailureOnTheProjectGivenAnew() throws Exception {
        // Harm: the old store's late failure shown as the read problem of the project's new store,
        // whose own reads never failed.
        projects.put("alpha", "late", null);
        registry.refresh("alpha");
        projects.put("alpha", "two", null);
        slowRead.countDown();
        assertThat(lateHandled.await(10, TimeUnit.SECONDS)).as("the late read handled").isTrue();
        assertThat(registry.lastFailure("alpha")).as("a failure of the retired store").isEmpty();
    }

    @Test
    void aProjectGivenAnewHasNoReadFailureOfTheOneBefore() throws Exception {
        // Harm: the read problem of the old store shown on a project whose new store never failed.
        projects.put("alpha", "late", null);
        registry.refresh("alpha");
        slowRead.countDown();
        assertThat(lateHandled.await(10, TimeUnit.SECONDS)).as("the late read handled").isTrue();
        assertThat(registry.lastFailure("alpha")).as("the failure of the store given").isPresent();
        projects.put("alpha", "two", null);
        assertThat(registry.lastFailure("alpha")).as("after the project is given anew").isEmpty();
    }

    @Test
    void aLateFailureIsPutOnlyWhileItsStoreIsStillTheProjectsUnderTheRegistrysLock()
            throws Exception {
        // Harm: the store of a project is checked, the project is given anew and its failures are
        // cleared, and only then the old store's failure is put, so it shows on the new project.
        projects.put("alpha", "late", null);
        registry.refresh("alpha");
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch free = new CountDownLatch(1);
        final Thread holder =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    synchronized (registry) {
                                        held.countDown();
                                        try {
                                            free.await(10, TimeUnit.SECONDS);
                                        } catch (final InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                    }
                                });
        assertThat(held.await(10, TimeUnit.SECONDS)).as("the registry's lock held").isTrue();

        slowRead.countDown();

        assertThat(lateHandled.await(500, TimeUnit.MILLISECONDS))
                .as("the late failure waits for the registry's lock")
                .isFalse();
        assertThat(registry.lastFailure("alpha")).as("nothing put meanwhile").isEmpty();
        free.countDown();
        if (!holder.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("holder did not end within 30 s");
        }
        assertThat(lateHandled.await(10, TimeUnit.SECONDS)).as("the late read handled").isTrue();
        assertThat(registry.lastFailure("alpha")).as("the failure of the store given").isPresent();
    }

    private PlanningStore store(final String repository) {
        opened.incrementAndGet();
        return new PlanningStore() {
            private Board board = boardAt(repository);

            @Override
            public Board board() {
                if (unreadable) {
                    throw new StoreException.Unreadable("porelo-store", "no JSON head");
                }
                final RuntimeException refused = boardRefused;
                if (refused != null) {
                    throw refused;
                }
                if (repository.equals("slow")) {
                    awaitSlowRead();
                }
                final String aside = asideRevision;
                return aside != null ? boardAt(aside) : board;
            }

            @Override
            public void whenChanged(final Runnable told) {
                changedAside = told;
            }

            @Override
            public void reloadEnded() {
                if (repository.equals("late")) {
                    lateHandled.countDown();
                }
            }

            @Override
            public boolean reloadsAlone() {
                return repository.equals("alone") || repository.equals("late");
            }

            @Override
            public java.util.Optional<Revision> held() {
                return java.util.Optional.empty();
            }

            @Override
            public Board refresh() {
                refreshes.incrementAndGet();
                final RuntimeException refused = refreshRefused;
                if (refused != null) {
                    throw refused;
                }
                if (repository.equals("alone")) {
                    awaitSlowRead();
                }
                if (repository.equals("late")) {
                    awaitSlowRead();
                    throw new StoreException.Unreachable("porelo-store", "timed out");
                }
                board = boardAt(remote.getOrDefault(repository, repository));
                return board();
            }
        };
    }

    private void awaitSlowRead() {
        try {
            if (!slowRead.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("slowRead was not counted down within 30 s");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Board boardAt(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea"), List.of(), List.of()),
                List.of(),
                List.of());
    }
}
