package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.support.GenericApplicationContext;

/** The time seen goes on only while porelod's list is followed. */
class WatchBeatsTest {

    private static final Instant BEGIN = Instant.parse("2026-01-01T00:00:00Z");

    private final AtomicReference<Instant> now = new AtomicReference<>(BEGIN);

    private final Clock clock =
            new Clock() {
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
                    return now.get();
                }
            };

    @Test
    void theTimeSeenGoesOnWhileTheListIsFollowedAndBreaksWhileItIsNot() throws Exception {
        // Harm: a task that worked while porelod was away is stopped for the silence of a list
        // nobody read, or no task is ever found silent.
        final AtomicBoolean followed = new AtomicBoolean(true);
        final ObservedTime observed = new ObservedTime(clock);
        try (WatchBeats beats = new WatchBeats(followed::get, observed, Duration.ofMillis(5))) {
            beats.start();
            for (int minute = 1; minute <= 10; minute++) {
                now.set(BEGIN.plus(Duration.ofMinutes(minute)));
                Thread.sleep(50);
            }
            assertThat(observed.since()).as("followed for ten minutes").isEqualTo(BEGIN);

            followed.set(false);
            Thread.sleep(50);
            now.set(now.get().plus(Duration.ofMinutes(3)));
            Thread.sleep(50);
            assertThat(observed.since()).as("away for three minutes").isEqualTo(now.get());
        }
    }

    @Test
    void thePlannersStartBeginsToNoteThatTheTasksAreSeen() throws Exception {
        // Harm: the planner starts without it, so every look is a gap and no task is ever found
        // silent, while all else goes on as usual.
        final CountDownLatch stop = new CountDownLatch(1);
        final CountDownLatch noted = new CountDownLatch(1);
        final ObservedTime observed =
                new ObservedTime(
                        new Clock() {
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
                                if (Thread.currentThread().getName().equals("watch-beats")) {
                                    noted.countDown();
                                }
                                return now.get();
                            }
                        });
        final PoreloConfiguration wiring = new PoreloConfiguration();
        try (TaskWatch watch =
                        new TaskWatch(
                                follows(stop),
                                (project, since) -> List.of(),
                                Set::of,
                                project -> true,
                                project -> {},
                                (keys, anew) -> {},
                                line -> {},
                                Duration.ofMillis(5),
                                Duration.ofMillis(20));
                WatchBeats beats = wiring.watchBeats(watch, observed);
                PlanDeputyService deputies =
                        new PlanDeputyService(
                                TestProjects.of(
                                        Openers.ruled(
                                                () -> {
                                                    throw new AssertionError("no store is read");
                                                },
                                                () -> {
                                                    throw new AssertionError("no rule is read");
                                                }),
                                        new WorkRecord(Map.of(), true)),
                                () -> {
                                    throw new AssertionError("no plan runs");
                                },
                                Set::of,
                                project -> {},
                                () -> {},
                                project -> null,
                                new LiveDeputy(observed, clock),
                                Duration.ZERO,
                                clock)) {
            watch.start();
            final long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!watch.answers() && System.nanoTime() < end) {
                LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
            }
            assertThat(watch.answers()).as("porelod's list is followed").isTrue();
            now.set(BEGIN.plusSeconds(90));

            wiring.taskWatchStart(
                            watch,
                            beats,
                            deputies,
                            new DefaultListableBeanFactory().getBeanProvider(MockMode.class))
                    .onApplicationEvent(
                            new ApplicationReadyEvent(
                                    new SpringApplication(),
                                    new String[0],
                                    new GenericApplicationContext(),
                                    Duration.ZERO));

            assertThat(noted.await(10, TimeUnit.SECONDS)).as("noted at the start").isTrue();
            now.set(BEGIN.plusSeconds(180));
            assertThat(observed.since()).as("seen without a gap").isEqualTo(BEGIN);
        } finally {
            stop.countDown();
        }
    }

    /** A porelod whose list is followed until the test ends. */
    private static ScriptedPorelo follows(final CountDownLatch stop) {
        return new ScriptedPorelo() {
            @Override
            public Map<String, Object> call(
                    final String method,
                    final Map<String, Object> parameters,
                    final Duration limit) {
                return Map.of("line", "services=2.0");
            }

            @Override
            public void follow(
                    final String method,
                    final Map<String, Object> parameters,
                    final Predicate<Map<String, Object>> reply) {
                reply.test(Map.of("tasks", List.of()));
                try {
                    if (!stop.await(60, TimeUnit.SECONDS)) {
                        throw new AssertionError("the test did not end");
                    }
                } catch (final InterruptedException closed) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }
}
