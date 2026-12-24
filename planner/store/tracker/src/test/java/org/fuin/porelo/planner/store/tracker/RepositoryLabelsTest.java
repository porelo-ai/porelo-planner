package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.junit.jupiter.api.Test;

/** The labels kept of a project's repositories. */
class RepositoryLabelsTest {

    /** A tracker whose every read of a scope's labels answers what is given, as slow as it is. */
    private record SlowTracker(Supplier<List<Label>> answer) implements IssueTracker {

        @Override
        @SuppressWarnings("unchecked")
        public <R> R read(final View<R> view, final Progress progress) {
            if (!(view instanceof View.Labels)) {
                throw new IllegalArgumentException("only labels are read here");
            }
            return (R) answer.get();
        }

        @Override
        public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
            throw new IllegalArgumentException("nothing is written here");
        }
    }

    private static ScopeRef scope(final String repository) {
        return new ScopeRef("https://github.com/o/" + repository);
    }

    private static void await(final CountDownLatch release) {
        try {
            if (!release.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("release was not counted down within 30 s");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aBoardAnswerDoesNotWaitForALabelReadInFlight() throws Exception {
        // Harm: every board answer waits for the whole label read at the tracker, repository by
        // repository, so the board stops while the tracker is slow.
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new SlowTracker(
                                () -> {
                                    inside.countDown();
                                    await(release);
                                    throw new IllegalStateException("slow tracker");
                                }),
                        RepositoryLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);
        final CompletableFuture<?> read =
                CompletableFuture.runAsync(() -> labels.read(List.of("alpha"), () -> false));
        assertThat(inside.await(5, TimeUnit.SECONDS)).as("the read is at the tracker").isTrue();
        final CompletableFuture<?> served =
                CompletableFuture.runAsync(
                        () -> {
                            labels.everRead();
                            labels.faults(List.of("alpha"));
                            labels.warnings(List.of("alpha"));
                        });
        boolean answered = true;
        try {
            served.get(500, TimeUnit.MILLISECONDS);
        } catch (final TimeoutException waited) {
            answered = false;
        } finally {
            release.countDown();
            read.get(5, TimeUnit.SECONDS);
        }

        assertThat(answered).as("the answers while the label read waits on the tracker").isTrue();
        assertThat(labels.faults(List.of("alpha")))
                .as("the read's result is kept once it ends")
                .hasSize(1);
    }

    @Test
    void boardAnswersFindingTheLabelsUnreadAtOnceMakeOneRead() throws Exception {
        // Harm: each of several board answers that find the labels unread reads every repository
        // anew, one after the other, so the tracker is asked as many times as answers came.
        final AtomicInteger asked = new AtomicInteger();
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new SlowTracker(
                                () -> {
                                    asked.incrementAndGet();
                                    inside.countDown();
                                    await(release);
                                    return List.of();
                                }),
                        RepositoryLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);
        final List<CompletableFuture<?>> answers = new ArrayList<>();
        for (int answer = 0; answer < 4; answer++) {
            answers.add(
                    CompletableFuture.runAsync(
                            () -> {
                                if (!labels.everRead()) {
                                    labels.readFirst(List.of("alpha"), () -> false);
                                }
                            }));
        }
        assertThat(inside.await(5, TimeUnit.SECONDS)).as("a read is at the tracker").isTrue();
        Thread.sleep(200);
        release.countDown();
        for (final CompletableFuture<?> answer : answers) {
            answer.get(5, TimeUnit.SECONDS);
        }

        assertThat(asked.get()).as("the calls to the tracker for one repository").isEqualTo(1);
    }

    @Test
    void aRateLimitOnAReadSaysItsWaitAndAsksNoOtherRepository() {
        // Harm: the planner keeps asking a tracker that told it to wait, and the person never
        // learns when the labels can be read again.
        final AtomicInteger asked = new AtomicInteger();
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new SlowTracker(
                                () -> {
                                    asked.incrementAndGet();
                                    throw new org.fuin.porelo.issues.api.TrackerException(
                                            new org.fuin.porelo.issues.api.Failure.RateLimited(
                                                    java.time.Duration.ofSeconds(90), "limit"));
                                }),
                        RepositoryLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);

        labels.read(List.of("alpha", "beta"), () -> false);

        assertThat(asked).as("asked once, then no more").hasValue(1);
        assertThat(labels.faults(List.of("alpha", "beta")))
                .as("each repository's fault names the wait")
                .hasSize(2)
                .allSatisfy(fault -> assertThat(fault).contains("90 seconds"));
    }

    @Test
    void aCorrectionTheTrackerAnswersOutOfItsContractReadsTheLabelsAgain() {
        // Harm: a call the tracker may have made is shown as not made, and the labels kept stay
        // as they were before it.
        final AtomicInteger reads = new AtomicInteger();
        final IssueTracker tracker =
                new IssueTracker() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <R> R read(final View<R> view, final Progress progress) {
                        reads.incrementAndGet();
                        return (R) List.of(new Label("bug", "d73a4a", "A fault"));
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        return List.of();
                    }
                };
        final RepositoryLabels labels =
                new RepositoryLabels(
                        tracker,
                        RepositoryLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);
        labels.read(List.of("alpha"), () -> false);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                labels.correct(
                                        "alpha",
                                        List.of(
                                                new org.fuin.porelo.planner.store.RepositoryWarning
                                                        .Call(
                                                        org.fuin.porelo.planner.store
                                                                .RepositoryWarning.Call.Action
                                                                .DELETE,
                                                        "bug",
                                                        null,
                                                        null))))
                .as("its outcome is not known")
                .isInstanceOf(org.fuin.porelo.planner.store.StoreException.PartlySaved.class);
        assertThat(reads).as("the labels read again after it").hasValue(2);
    }
}
