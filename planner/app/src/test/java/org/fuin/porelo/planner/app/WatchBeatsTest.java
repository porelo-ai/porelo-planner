package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.junit.jupiter.api.Test;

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
}
