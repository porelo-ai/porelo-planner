package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.TaskRecord.End;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The velocity samples the plan reads come from a cache that reads Porelo's records aside. */
class VelocitySamplesTest {

    private static final Instant T0 = Instant.parse("2026-11-10T08:00:00Z");

    private static final Duration EVERY = Duration.ofMinutes(5);

    /** A clock the test moves. */
    private static final class Moving extends Clock {
        private volatile Instant now = T0;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final Moving clock = new Moving();

    /** The reads started and not yet run. */
    private final List<Runnable> started = new ArrayList<>();

    private final List<String> failures = new ArrayList<>();

    private final AtomicInteger reads = new AtomicInteger();

    /** What the next read answers, or null when it fails. */
    private @Nullable List<TaskRecord> answer = records(10, 20, 30, 40, 50);

    private final VelocitySamples samples =
            new VelocitySamples(
                    () -> {
                        reads.incrementAndGet();
                        final List<TaskRecord> now = answer;
                        if (now == null) {
                            throw new TaskRecords.Unanswered("porelod is not running");
                        }
                        return now;
                    },
                    VelocitySamplesTest::board,
                    clock,
                    started::add,
                    EVERY,
                    failures::add);

    @Test
    void theFirstCallAnswersNoSamplesAtOnceAndStartsOneReadAside() {
        // Harm: the plan waits on porelod inside the work record's lock, or reads it twice at once.
        assertThat(samples.get()).as("nothing read before the first read ended").isNull();
        assertThat(samples.get()).as("still nothing while it runs").isNull();

        assertThat(started).as("one read started, a second call starting none").hasSize(1);
        assertThat(reads.get()).as("no record read on the caller's thread").isZero();
    }

    @Test
    void onceTheReadEndedItsSamplesAreAnsweredUntilTheIntervalPassed() {
        // Harm: measured issues never reach the plan, or every recompute asks porelod again.
        samples.get();
        runStarted();

        assertThat(samples.get())
                .as("the samples of the records read")
                .isEqualTo(Map.of("alpha", Map.of("M", List.of(10.0, 20.0, 30.0, 40.0, 50.0))));
        clock.now = T0.plus(EVERY).minusSeconds(1);
        samples.get();
        assertThat(started).as("no read started within the interval").isEmpty();
    }

    @Test
    void aCallPastTheIntervalStartsOneRefreshAndAnswersTheLastSamplesMeanwhile() {
        // Harm: the samples never follow newly measured issues, or a refresh piles up on another.
        samples.get();
        runStarted();
        answer = records(10, 20, 30, 40, 50, 60);
        clock.now = T0.plus(EVERY);

        assertThat(samples.get())
                .as("the last samples while the refresh runs")
                .isEqualTo(Map.of("alpha", Map.of("M", List.of(10.0, 20.0, 30.0, 40.0, 50.0))));
        samples.get();
        assertThat(started).as("one refresh started").hasSize(1);
        runStarted();
        assertThat(samples.get())
                .as("the refreshed samples")
                .isEqualTo(
                        Map.of("alpha", Map.of("M", List.of(10.0, 20.0, 30.0, 40.0, 50.0, 60.0))));
    }

    @Test
    void aFailedReadKeepsTheLastSamplesAndSaysPorelodsWordsOnce() {
        // Harm: one failed read of porelod drops every p80 end, or floods the log.
        samples.get();
        runStarted();
        answer = null;
        clock.now = T0.plus(EVERY);
        samples.get();
        runStarted();

        assertThat(samples.get())
                .as("the samples kept")
                .isEqualTo(Map.of("alpha", Map.of("M", List.of(10.0, 20.0, 30.0, 40.0, 50.0))));
        assertThat(failures).as("the failure told once").containsExactly("porelod is not running");
        assertThat(started).as("no read started again at once after the failure").isEmpty();
    }

    @Test
    void aFailedFirstReadStillAnswersNothingReadSoNoMeasuredEndIsDropped() {
        // Harm: a porelod that is down reads as no issue measured, and every p80 end is dropped.
        answer = null;
        samples.get();
        runStarted();

        assertThat(samples.get()).as("nothing read yet").isNull();
    }

    @Test
    void aReadTheExecutorRefusesLeavesTheNextCallFreeToStartOne() {
        // Harm: one refused start blocks every later read, so the samples never come.
        final AtomicInteger offered = new AtomicInteger();
        final VelocitySamples refusing =
                new VelocitySamples(
                        () -> records(10, 20, 30, 40, 50),
                        VelocitySamplesTest::board,
                        clock,
                        command -> {
                            if (offered.incrementAndGet() == 1) {
                                throw new java.util.concurrent.RejectedExecutionException("full");
                            }
                            started.add(command);
                        },
                        EVERY,
                        failures::add);

        assertThat(refusing.get()).as("nothing read after the refused start").isNull();
        refusing.get();

        assertThat(started).as("the next call started a read").hasSize(1);
        assertThat(failures)
                .as("the refusal told")
                .containsExactly("No read of the task records could be started: full");
        runStarted();
        assertThat(refusing.get()).as("its samples").isNotNull();
    }

    private void runStarted() {
        final List<Runnable> now = List.copyOf(started);
        started.clear();
        now.forEach(Runnable::run);
    }

    /** One finished issue of size M in alpha per minutes given, each worked by one task. */
    private static List<TaskRecord> records(final int... minutes) {
        final List<TaskRecord> records = new ArrayList<>();
        for (int i = 0; i < minutes.length; i++) {
            records.add(
                    new TaskRecord(
                            "t" + i,
                            "t" + i,
                            "example",
                            "alpha",
                            List.of("EX" + i),
                            T0,
                            T0.plusSeconds(minutes[i] * 60L),
                            End.DONE,
                            List.of()));
        }
        return records;
    }

    private static Board board() {
        final List<Issue> issues = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            issues.add(
                    new Issue(
                            "EX" + i,
                            "alpha",
                            "EX" + i,
                            "Finished",
                            "M",
                            List.of(),
                            null,
                            null,
                            ""));
        }
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Building", "Finished"), List.of(), List.of("Finished"))
                        .marked(List.of("Building"), null),
                List.of(),
                issues,
                new Work(Map.of(), List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));
    }
}
