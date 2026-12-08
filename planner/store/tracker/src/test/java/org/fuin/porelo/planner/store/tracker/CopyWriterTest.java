package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The writer of a project's board copy, behind its saves. */
class CopyWriterTest {

    @Test
    void aJobOfferedAfterTheStoreRetiredIsNeverRun() {
        // Harm: a read still running as its store is replaced writes the old store's board over the
        // copy of the store that replaced it, and the next start shows the older board.
        final List<Runnable> waiting = new ArrayList<>();
        final List<String> written = new ArrayList<>();
        final CopyWriter writer = new CopyWriter(waiting::add);
        assertThat(writer.offer(() -> written.add("before"))).as("a job before the stop").isTrue();
        writer.finish();

        assertThat(writer.offer(() -> written.add("after"))).as("a job after the stop").isFalse();
        waiting.forEach(Runnable::run);

        assertThat(written).as("the jobs run").containsExactly("before");
    }

    @Test
    void noJobOfferedRunsAfterFinishReturned() throws Exception {
        // Harm: a job offered while the store retires runs after finish returned, and writes the
        // retired store's board over the copy of the store that replaced it.
        final AtomicInteger late = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 3_000 && late.get() == 0; round++) {
                final CopyWriter writer = new CopyWriter(executor);
                final AtomicBoolean finished = new AtomicBoolean();
                final CountDownLatch go = new CountDownLatch(1);
                final CompletableFuture<?> offer =
                        CompletableFuture.runAsync(
                                () -> {
                                    try {
                                        if (!go.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                            throw new IllegalStateException(
                                                    "go was not counted down within 30 s");
                                        }
                                    } catch (final InterruptedException e) {
                                        throw new IllegalStateException(e);
                                    }
                                    writer.offer(
                                            () -> {
                                                if (finished.get()) {
                                                    late.incrementAndGet();
                                                }
                                            });
                                });
                go.countDown();
                writer.finish();
                finished.set(true);
                offer.get(5, TimeUnit.SECONDS);
                Thread.sleep(0, 1000);
            }
        }
        assertThat(late.get()).as("jobs run after finish returned").isZero();
    }
}
