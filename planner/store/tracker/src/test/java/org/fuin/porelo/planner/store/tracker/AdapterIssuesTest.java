package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.build.api.ForgeAccess;
import org.junit.jupiter.api.Test;

class AdapterIssuesTest {

    private static final ForgeAccess ACCESS = new ForgeAccess("https://github.com", "invented");

    // Harm: a project's store that is being retired waits without end behind another project's
    // slow question to the same adapter, so the planner never lets go of it.
    @Test
    void aCallerWaitingForItsTurnCanBeInterrupted() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger starts = new AtomicInteger();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            starting.countDown();
                            try {
                                release.await(10, TimeUnit.SECONDS);
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("no adapter in this test");
                        });
        final Thread first = new Thread(() -> ask(issues, new AtomicReference<>()));
        first.start();
        assertThat(starting.await(10, TimeUnit.SECONDS)).isTrue();

        final AtomicReference<RuntimeException> waited = new AtomicReference<>();
        final Thread second = new Thread(() -> ask(issues, waited));
        second.start();
        // The second caller waits for the first's turn; it is interrupted while it waits.
        final long bound = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (second.getState() != Thread.State.WAITING
                && second.getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() - bound > 0) {
                throw new IllegalStateException("the second caller did not wait within 30 s");
            }
            Thread.onSpinWait();
        }
        second.interrupt();
        second.join(10_000);

        assertThat(second.isAlive()).as("the waiting caller let go").isFalse();
        assertThat(waited.get()).isInstanceOf(CancellationException.class);
        assertThat(starts.get()).as("only the first caller started the adapter").isEqualTo(1);
        release.countDown();
        first.join(10_000);
    }

    // Harm: every caller asks the tracker again inside the time it named, which keeps its limit
    // from running out, so the planner stays without a board for as long as callers keep coming.
    @Test
    void noQuestionReachesTheAdapterBeforeTheTrackersLimitHasPassed() {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicLong now = new AtomicLong();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            throw org.fuin.porelo.issues.api.ForgeIssuesRefused.rateLimited(60);
                        },
                        now::get);
        final AtomicReference<RuntimeException> first = new AtomicReference<>();
        ask(issues, first);
        now.set(TimeUnit.SECONDS.toNanos(59));
        final AtomicReference<RuntimeException> inside = new AtomicReference<>();
        ask(issues, inside);

        assertThat(starts.get())
                .as("questions that reached the adapter within its limit")
                .isEqualTo(1);
        assertThat(inside.get())
                .as("the answer to a question inside the limit")
                .isInstanceOfSatisfying(
                        org.fuin.porelo.issues.api.ForgeIssuesRefused.class,
                        refused -> {
                            assertThat(refused.reason())
                                    .isEqualTo(
                                            org.fuin.porelo.issues.api.ForgeIssuesRefused.Reason
                                                    .RATE_LIMITED);
                            assertThat(refused.retryAfterSeconds()).isEqualTo(1);
                        });

        now.set(TimeUnit.SECONDS.toNanos(60));
        ask(issues, new AtomicReference<>());
        assertThat(starts.get())
                .as("questions that reached the adapter once it passed")
                .isEqualTo(2);
        issues.close();
    }

    // Harm: a limit one forge set refuses every project's calls to every other forge the adapter
    // reaches, sign-in included, for as long as it lasts.
    @Test
    void aLimitOfOneForgeLetsTheQuestionsToAnotherThrough() {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicLong now = new AtomicLong();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            throw org.fuin.porelo.issues.api.ForgeIssuesRefused.rateLimited(60);
                        },
                        now::get);
        ask(issues, new AtomicReference<>());
        final AtomicReference<RuntimeException> other = new AtomicReference<>();
        try {
            issues.issue(new ForgeAccess("https://forge.example", "invented"), "owner/repo#1");
        } catch (final RuntimeException failure) {
            other.set(failure);
        }

        assertThat(starts.get())
                .as("questions that reached the adapter, one per forge")
                .isEqualTo(2);
        issues.close();
    }

    // Harm: a tracker naming a wait of days, or one past the clock's range, blocks every call for
    // days or never blocks at all.
    @Test
    void aWaitTheTrackerNamesIsHeldToAQuarterOfAnHour() {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicLong now = new AtomicLong();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            throw org.fuin.porelo.issues.api.ForgeIssuesRefused.rateLimited(
                                    Long.MAX_VALUE / 1000);
                        },
                        now::get);
        ask(issues, new AtomicReference<>());
        now.set(TimeUnit.MINUTES.toNanos(14));
        ask(issues, new AtomicReference<>());
        assertThat(starts.get())
                .as("questions that reached the adapter within the wait")
                .isEqualTo(1);
        now.set(TimeUnit.MINUTES.toNanos(15));
        ask(issues, new AtomicReference<>());
        assertThat(starts.get())
                .as("questions that reached it after a quarter of an hour")
                .isEqualTo(2);
        issues.close();
    }

    // Harm: a stop waits for a read under way and the reads queued behind it, so the planner
    // hangs in its stop until the service manager kills it, and a restart takes half a minute.
    @Test
    void aStopEndsAReadUnderWayAtOnceAndNoQuestionReachesTheAdapterAfterIt() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger starts = new AtomicInteger();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            starting.countDown();
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("no adapter in this test");
                        });
        final Thread reading = new Thread(() -> ask(issues, new AtomicReference<>()));
        reading.start();
        assertThat(starting.await(10, TimeUnit.SECONDS)).isTrue();

        final long began = System.nanoTime();
        final Thread stopping = new Thread(issues::close);
        stopping.start();
        stopping.join(5_000);
        final boolean stoppedWhileReading = !stopping.isAlive();
        release.countDown();
        reading.join(10_000);
        stopping.join(10_000);
        final AtomicReference<RuntimeException> after = new AtomicReference<>();
        ask(issues, after);

        assertThat(stoppedWhileReading)
                .as("the stop returned within 5 s, while the read was still under way")
                .isTrue();
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began))
                .as("seconds the test took")
                .isLessThan(30);
        assertThat(starts.get()).as("no question after the stop starts the adapter").isEqualTo(1);
        assertThat(after.get())
                .as("a question after the stop is refused")
                .isInstanceOf(CancellationException.class);
    }

    // Harm: a stop cuts a write off with its request out, so the person's change may or may
    // not stand and nobody reads it back.
    @Test
    void aStopWaitsForAWriteUnderWay() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starting.countDown();
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("no adapter in this test");
                        });
        final Thread writing =
                new Thread(
                        () -> {
                            try {
                                issues.edit(
                                        ACCESS,
                                        "owner/repo#1",
                                        new org.fuin.porelo.issues.api.IssueChanges(
                                                "A title", null, null, null, null, null, null, null,
                                                null, null),
                                        "1");
                            } catch (final RuntimeException expected) {
                                // No adapter in this test.
                            }
                        });
        writing.start();
        assertThat(starting.await(10, TimeUnit.SECONDS)).isTrue();

        final Thread stopping = new Thread(issues::close);
        stopping.start();
        stopping.join(1_000);
        final boolean waited = stopping.isAlive();
        release.countDown();
        stopping.join(10_000);
        writing.join(10_000);

        assertThat(waited).as("the stop waits while the write is under way").isTrue();
        assertThat(stopping.isAlive()).as("the stop ends once the write ended").isFalse();
    }

    // Harm: an adapter that failed to start is never tried again, so the project stays unreadable
    // until the planner restarts.
    @Test
    void anAdapterThatFailedToStartIsStartedAgainAtTheNextQuestion() {
        final AtomicInteger starts = new AtomicInteger();
        final AdapterIssues issues =
                new AdapterIssues(
                        () -> {
                            starts.incrementAndGet();
                            throw new IllegalStateException("no adapter in this test");
                        });
        ask(issues, new AtomicReference<>());
        ask(issues, new AtomicReference<>());
        assertThat(starts.get()).isEqualTo(2);
        issues.close();
    }

    @Test
    void everyCallOfTheIssuesServiceIsPassedToTheInstalledAdapter() throws Exception {
        // Harm: a call the wrapper leaves to the interface's default is refused as not supported
        // in use, though the adapter serves it and every test over the fake passes.
        for (final java.lang.reflect.Method call :
                org.fuin.porelo.issues.api.IssuesReader.class.getMethods()) {
            if (java.lang.reflect.Modifier.isStatic(call.getModifiers())) {
                continue;
            }
            assertThat(
                            AdapterIssues.class
                                    .getMethod(call.getName(), call.getParameterTypes())
                                    .getDeclaringClass())
                    .as("the class that answers " + call.getName())
                    .isEqualTo(AdapterIssues.class);
        }
    }

    private static void ask(
            final AdapterIssues issues, final AtomicReference<RuntimeException> failed) {
        try {
            issues.issue(ACCESS, "owner/repo#1");
        } catch (final RuntimeException failure) {
            failed.set(failure);
        }
    }
}
