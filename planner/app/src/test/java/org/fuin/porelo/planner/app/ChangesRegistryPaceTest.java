package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** A followed project is polled at the wait its store names, and a person's reload still asks. */
class ChangesRegistryPaceTest {

    private final AtomicInteger polls = new AtomicInteger();

    private final AtomicInteger refreshes = new AtomicInteger();

    @Test
    void aProbedStoreIsPolledAtItsOwnWaitThroughItsPollAndAReloadStillRefreshes() throws Exception {
        // Harm: a GitHub project's changes reach the window only after the long Git interval, a
        // store holding off GitHub is asked at every poll anyway, or the person's reload is
        // answered from the board kept without asking.
        final Projects projects = TestProjects.of((project, repository, branch) -> probed());
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofMillis(20),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (polls.get() < 3 && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertThat(polls.get()).as("polls at the store's wait").isGreaterThanOrEqualTo(3);
            assertThat(refreshes.get()).as("refreshes on the schedule").isZero();

            registry.refresh("alpha");

            assertThat(refreshes.get()).as("refreshes of the person's reload").isEqualTo(1);
            one.close();
        }
    }

    @Test
    void aFetchedStoreKeepsTheUsualInterval() throws Exception {
        // Harm: every Git project fetched every few seconds, as often as a GitHub one is probed.
        final Projects projects = TestProjects.of((project, repository, branch) -> fetching());
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofMillis(20),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");
            Thread.sleep(300);

            assertThat(polls.get()).as("polls of a store that fetches, in 300 ms").isEqualTo(1);
            one.close();
        }
    }

    @Test
    void aStoreThatReadsAloneAnswersItsBoardAtOnceAndStillReadsWhole() throws Exception {
        // Harm: the window's reload of a large tracked project waits minutes and times out, or
        // the reload answered at once never reads the project whole.
        final java.util.concurrent.CountDownLatch reading =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final PlanningStore alone =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return boardAt("kept");
                    }

                    @Override
                    public Board refresh() {
                        refreshes.incrementAndGet();
                        reading.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return boardAt("read");
                    }

                    @Override
                    public Board poll() {
                        polls.incrementAndGet();
                        return boardAt("kept");
                    }

                    @Override
                    public boolean reloadsAlone() {
                        return true;
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> alone);
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");

            final String answered = registry.refresh("alpha");

            assertThat(answered)
                    .as("the reload's answer")
                    .isEqualTo(boardAt("kept").revision().value());
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("the whole read started").isTrue();
            release.countDown();
            assertThat(refreshes.get()).as("whole reads of the reload").isEqualTo(1);
            one.close();
        }
    }

    @Test
    void aStoreThatReadsAloneAnswersAReloadAtOnceBeforeItsFirstBoard() throws Exception {
        // Harm: a reload before the first board of a large tracked project waits for the whole
        // read, and the window reports the planner as not answering while the read goes on.
        final java.util.concurrent.CountDownLatch reading =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final PlanningStore first =
                new PlanningStore() {
                    /** Without a board held, a board is read whole. */
                    @Override
                    public Board board() {
                        return refresh();
                    }

                    @Override
                    public Board refresh() {
                        refreshes.incrementAndGet();
                        reading.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return boardAt("read");
                    }

                    @Override
                    public Board poll() {
                        return refresh();
                    }

                    @Override
                    public boolean reloadsAlone() {
                        return true;
                    }

                    @Override
                    public java.util.Optional<org.fuin.porelo.planner.store.Revision> held() {
                        return java.util.Optional.empty();
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> first);
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");

            final java.util.concurrent.CompletableFuture<String> answered =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> registry.refresh("alpha"));

            assertThat(answered.get(2, TimeUnit.SECONDS))
                    .as("the reload's answer before any board, while the read is held")
                    .isNull();
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("the whole read started").isTrue();
            release.countDown();
            one.close();
        }
    }

    private PlanningStore probed() {
        return new PlanningStore() {
            @Override
            public Board board() {
                return boardAt("one");
            }

            @Override
            public Board refresh() {
                refreshes.incrementAndGet();
                return boardAt("one");
            }

            @Override
            public Board poll() {
                polls.incrementAndGet();
                return boardAt("one");
            }

            @Override
            public Duration pollDelay(final Duration fetched, final Duration probedInterval) {
                return probedInterval;
            }
        };
    }

    /** A store that fetches, keeping the store's own wait. */
    private PlanningStore fetching() {
        return new PlanningStore() {
            @Override
            public Board board() {
                return boardAt("one");
            }

            @Override
            public Board refresh() {
                refreshes.incrementAndGet();
                return boardAt("one");
            }

            @Override
            public Board poll() {
                polls.incrementAndGet();
                return boardAt("one");
            }
        };
    }

    @Test
    void aPollThatThrowsWhatNoPollCatchesStillLeavesTheNextOneScheduled() throws Exception {
        // Harm: one failure the poll does not catch stops the project's polls for good while a
        // window still follows it, so the window never sees a change again.
        final AtomicInteger asked = new AtomicInteger();
        final PlanningStore failingOnce =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return boardAt("one");
                    }

                    @Override
                    public Board refresh() {
                        return boardAt("one");
                    }

                    @Override
                    public Board poll() {
                        if (asked.incrementAndGet() == 1) {
                            throw new AssertionError("a failure no poll catches");
                        }
                        return boardAt("one");
                    }

                    @Override
                    public Duration pollDelay(final Duration fetched, final Duration probed) {
                        return probed;
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> failingOnce);
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofMillis(20),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (asked.get() < 3 && System.nanoTime() < end) {
                Thread.sleep(10);
            }

            assertThat(asked.get()).as("polls after the one that threw").isGreaterThanOrEqualTo(3);
            one.close();
        }
    }

    @Test
    void theConfiguredIntervalsFollowThePollingFactor() throws Exception {
        // Harm: a person who set polling=2.0 to spare a slow machine still polled at the default
        // intervals.
        final java.util.concurrent.BlockingQueue<List<Duration>> asked =
                new java.util.concurrent.LinkedBlockingQueue<>();
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return boardAt("one");
                    }

                    @Override
                    public Board refresh() {
                        return boardAt("one");
                    }

                    @Override
                    public Duration pollDelay(final Duration fetched, final Duration probed) {
                        asked.add(List.of(fetched, probed));
                        return Duration.ofHours(1);
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry registry =
                new StoreConfiguration()
                        .changesRegistry(
                                projects.tracker(),
                                Duration.ofMinutes(3),
                                Duration.ofSeconds(30),
                                factors(LimitFactors.parse("polling=2.0")),
                                HeldSavesOf.NONE)) {
            projects.put("alpha", "one", null);
            final Changes.Subscription one = registry.subscribe("alpha");

            assertThat(asked.poll(5, TimeUnit.SECONDS))
                    .as("the intervals the store's wait is asked with")
                    .containsExactly(Duration.ofMinutes(6), Duration.ofMinutes(1));
            one.close();
        }
    }

    @Test
    void anIntervalOfZeroIsRefusedAtStart() {
        // Harm: a property of zero polling every project without a pause.
        final Projects projects = TestProjects.of((project, repository, branch) -> fetching());

        assertThatThrownBy(
                        () ->
                                new StoreConfiguration()
                                        .changesRegistry(
                                                projects.tracker(),
                                                Duration.ZERO,
                                                Duration.ofSeconds(30),
                                                factors(LimitFactors.DEFAULT),
                                                HeldSavesOf.NONE))
                .as("a poll interval of zero")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("planner.poll-interval");
    }

    private static org.springframework.beans.factory.ObjectProvider<LimitFactors> factors(
            final LimitFactors limits) {
        return new org.springframework.beans.factory.support.StaticListableBeanFactory(
                        Map.of("limitFactors", limits))
                .getBeanProvider(LimitFactors.class);
    }

    @Test
    void aWaitTooLongForMillisecondsIsClampedToADay() {
        // Harm: a store naming an endless wait overflows the scheduler's milliseconds, and its
        // project is never polled again.
        final Duration endless = Duration.ofSeconds(Long.MAX_VALUE);

        assertThat(ChangesRegistry.clamped(endless, ChangesRegistry.LONGEST_WAIT).toMillis())
                .as("the wait taken, in milliseconds")
                .isEqualTo(ChangesRegistry.LONGEST_WAIT.toMillis());
    }

    private static Board boardAt(final String revision) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Idea"), List.of(), List.of()),
                List.of(),
                List.of(),
                List.of());
    }
}
