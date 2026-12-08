package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The labels kept of a project's repositories. */
class RepositoryLabelsTest {

    @Test
    void aBoardAnswerDoesNotWaitForALabelReadInFlight() throws Exception {
        // Harm: every board answer waits for the whole label read at the tracker, repository by
        // repository and page by page, so the board stops while the tracker is slow.
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new RepositoryLabels.Forge() {
                            @Override
                            public RepositoryLabels.Page<RepositoryLabels.Label> labels(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final int page) {
                                inside.countDown();
                                try {
                                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "release was not counted down within 30 s");
                                    }
                                } catch (final InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                                throw new IllegalStateException("slow tracker");
                            }

                            @Override
                            public void delete(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name) {}

                            @Override
                            public void create(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name,
                                    final String color,
                                    final String description) {}

                            @Override
                            public void update(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name,
                                    final String color,
                                    final String description) {}
                        });
        final CompletableFuture<?> read =
                CompletableFuture.runAsync(() -> labels.read("t", "o", List.of("alpha")));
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
                        new RepositoryLabels.Forge() {
                            @Override
                            public RepositoryLabels.Page<RepositoryLabels.Label> labels(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final int page) {
                                asked.incrementAndGet();
                                inside.countDown();
                                try {
                                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "release was not counted down within 30 s");
                                    }
                                } catch (final InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                                return new RepositoryLabels.Page<>(List.of(), false);
                            }

                            @Override
                            public void delete(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name) {}

                            @Override
                            public void create(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name,
                                    final String color,
                                    final String description) {}

                            @Override
                            public void update(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name,
                                    final String color,
                                    final String description) {}
                        });
        final List<CompletableFuture<?>> answers = new ArrayList<>();
        for (int answer = 0; answer < 4; answer++) {
            answers.add(
                    CompletableFuture.runAsync(
                            () -> {
                                if (!labels.everRead()) {
                                    labels.readFirst("t", "o", List.of("alpha"));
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
}
