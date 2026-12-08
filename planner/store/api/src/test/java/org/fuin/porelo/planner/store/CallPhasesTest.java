package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Guards that a call's parts add up to its time, each moment in one part. */
// The call's phases are kept per thread and opened as the test is made, so each test runs in the
// thread that made it.
@Timeout(
        value = 5,
        unit = java.util.concurrent.TimeUnit.MINUTES,
        threadMode = Timeout.ThreadMode.SAME_THREAD)
class CallPhasesTest {

    private final AtomicLong nanos = new AtomicLong(7);

    private final CallPhases phases = CallPhases.open(nanos::get);

    @AfterEach
    void close() {
        phases.end();
    }

    private void micros(final long time) {
        nanos.addAndGet(time * 1000);
    }

    private static void addsUp(final String line) {
        final Matcher whole = Pattern.compile("took (\\d+) us").matcher(line);
        final Matcher part = Pattern.compile("(?: in|own work) (\\d+) us").matcher(line);
        assertThat(whole.find()).as(line).isTrue();
        long sum = 0;
        while (part.find()) {
            sum += Long.parseLong(part.group(1));
        }
        assertThat(sum).as("the parts of: %s", line).isEqualTo(Long.parseLong(whole.group(1)));
    }

    @Test
    void aPartInsideAnotherIsTakenOutOfItAndTheRestIsOwnWork() {
        // Harm: a helper's time counted twice, in its own part and in what it ran in, so the parts
        // are more than the whole and the planner's own work is hidden or negative.
        micros(1);
        CallPhases.during(
                CallPhases.Part.BOARD,
                () -> {
                    micros(10);
                    CallPhases.during(
                            CallPhases.Part.TOKEN,
                            () -> {
                                micros(100);
                                return "";
                            });
                    micros(20);
                    return "";
                });
        micros(1000);

        final String line = phases.end();

        assertThat(line)
                .startsWith("took 1131 us")
                .contains("board wait 1 in 30 us", "token helper 1 in 100 us")
                .endsWith("own work 1001 us");
        addsUp(line);
    }

    @Test
    void aReadIsBeforeOrAfterTheCallsFirstWrite() {
        // Harm: the reads a save makes after it read as what it needed to begin.
        micros(5);
        CallTimes.forge("GitHubGraphQl.issueBoard", 200, 5_000);
        micros(7);
        CallTimes.forge("GitHubClient.updateIssue", 200, 7_000);
        micros(3);
        CallTimes.forge("GitHubGraphQl.issueBoard", 200, 3_000);

        assertThat(phases.end())
                .contains("reads before 1 in 5 us", "writes 1 in 7 us", "reads after 1 in 3 us")
                .endsWith("own work 0 us");
    }

    @Test
    void aWaitForALockThatJustEndedIsTakenOutOfWhatWasUnderWay() {
        // Harm: a wait for another call read as the planner's own work.
        micros(2);
        micros(40);
        CallTimes.waited("the work record", 40_000);

        assertThat(phases.end()).contains("lock 1 in 40 us").endsWith("own work 2 us");
    }

    @Test
    void aRequestThatSaysItTookLongerThanTheCallKnowsIsCutSoNothingIsNegative() {
        // Harm: a time measured by another clock makes the line's own work negative.
        micros(3);
        CallTimes.forge("GitHubClient.updateIssue", 200, 9_000_000);

        final String line = phases.end();

        assertThat(line).contains("writes 1 in 3 us").endsWith("own work 0 us");
        addsUp(line);
    }

    @Test
    void lanesWaitForThePaceOnlyWhileEachOfThemWaits() throws Exception {
        // Harm: a save's writes side by side read as waiting for the pace while one of them is at
        // GitHub, or counted once for each lane.
        final Runnable lane =
                CallTimes.carrying(
                        () -> {
                            try (CallPhases.Span pace = CallPhases.begin(CallPhases.Part.PACE)) {
                                micros(50);
                            }
                            micros(8);
                            CallTimes.forge("GitHubGraphQl.setFieldValues", 200, 8_000);
                        });
        final Thread thread = new Thread(lane);
        thread.start();
        if (!thread.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("thread did not end within 30 s");
        }
        micros(1);

        final String line = phases.end();

        assertThat(line).contains("pace 1 in 50 us", "writes 1 in 8 us").endsWith("own work 1 us");
        addsUp(line);
    }

    @Test
    void laneTimeIsPaceOnlyWhileEveryLaneWaitsForIt() throws Exception {
        // Harm: a save's lanes read as waiting for the pace while another lane is at GitHub, so the
        // time of a write is billed as a wait.
        final java.util.concurrent.CountDownLatch paced =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch other =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final Thread waiting =
                new Thread(
                        CallTimes.carrying(
                                () -> {
                                    try (CallPhases.Span pace =
                                            CallPhases.begin(CallPhases.Part.PACE)) {
                                        paced.countDown();
                                        if (!release.await(
                                                30, java.util.concurrent.TimeUnit.SECONDS)) {
                                            throw new IllegalStateException(
                                                    "release was not counted down within 30 s");
                                        }
                                    } catch (final InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }));
        waiting.start();
        if (!paced.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("paced was not counted down within 30 s");
        }
        micros(50);
        final Thread busy =
                new Thread(
                        CallTimes.carrying(
                                () -> {
                                    other.countDown();
                                    try {
                                        if (!done.await(
                                                30, java.util.concurrent.TimeUnit.SECONDS)) {
                                            throw new IllegalStateException(
                                                    "done was not counted down within 30 s");
                                        }
                                    } catch (final InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }));
        busy.start();
        if (!other.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("other was not counted down within 30 s");
        }
        micros(40);
        release.countDown();
        done.countDown();
        if (!waiting.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("waiting did not end within 30 s");
        }
        if (!busy.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("busy did not end within 30 s");
        }

        final String line = phases.end();

        assertThat(line)
                .contains("pace 1 in 50 us", "writes 0 in 40 us")
                .as("only the time one lane waited alone is pace")
                .endsWith("own work 0 us");
        addsUp(line);
    }

    @Test
    void moreRequestsThanALineNamesAreStillCounted() {
        // Harm: the requests of a large save missing from its line, so it looks cheap.
        for (int at = 0; at < CallTimes.MOST_CALLS * 2; at++) {
            CallTimes.forge("GitHubClient.somethingNew", 200, 0);
        }

        assertThat(phases.end()).contains("reads before " + CallTimes.MOST_CALLS * 2 + " in 0 us");
    }

    @Test
    void whatRunsOutsideACallCountsForNone() {
        // Harm: a tick's requests counted for the call its thread served before.
        phases.end();
        CallTimes.forge("GitHubClient.updateIssue", 200, 1_000);
        try (CallPhases.Span none = CallPhases.begin(CallPhases.Part.PACE)) {
            micros(5);
        }

        assertThat(CallPhases.open(nanos::get).end())
                .contains("writes 0 in 0 us", "pace 0 in 0 us");
    }
}
