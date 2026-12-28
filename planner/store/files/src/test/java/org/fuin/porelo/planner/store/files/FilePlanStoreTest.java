package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The plan's log refuses damage, keeps what it must and pages without skipping. */
class FilePlanStoreTest {

    private static final int SEGMENT = 100;

    // Prevents a damaged line before the log's end from being skipped as if it were not there.
    @Test
    void refusesALogWithAnUnreadableLineBeforeItsEnd() {
        final CrashDisk disk = new CrashDisk();
        disk.plant(
                "events-00000000000000000001.jsonl",
                bytes(line(1) + "\n" + "garbage\n" + line(3) + "\n"));
        assertThatThrownBy(() -> new FilePlanStore(disk, SEGMENT).open())
                .as("an unreadable line before the end")
                .isInstanceOf(PlanStore.Unavailable.class)
                .hasMessageContaining("revision 2");
    }

    // Prevents a missing segment from leaving a gap the plan would never see.
    @Test
    void refusesALogWithAGapBetweenSegments() {
        final CrashDisk disk = new CrashDisk();
        disk.plant("events-00000000000000000001.jsonl", bytes(line(1) + "\n"));
        disk.plant("events-00000000000000000003.jsonl", bytes(line(3) + "\n"));
        assertThatThrownBy(() -> new FilePlanStore(disk, SEGMENT).open())
                .as("a segment that does not follow")
                .isInstanceOf(PlanStore.Unavailable.class)
                .hasMessageContaining("gap");
    }

    // Prevents a plan whose log was cut below what it took from being answered as if whole.
    @Test
    void makesThePlanUnavailableWhenTheLogIsShorterThanTheRevisionItTook() {
        final CrashDisk disk = new CrashDisk();
        disk.plant("events-00000000000000000001.jsonl", bytes(line(1) + "\n"));
        disk.plant(FilePlanStore.PLAN, bytes("1,2,3,"));
        final PlanJournal journal = journal(disk);
        assertThatThrownBy(() -> journal.open(List.of()))
                .as("the log ends below the plan")
                .isInstanceOf(PlanStore.Unavailable.class)
                .hasMessageContaining("below the plan's revision 3");
        assertThatThrownBy(journal::plan)
                .as("the plan stays unavailable with the reason")
                .isInstanceOf(PlanStore.Unavailable.class)
                .hasMessageContaining("below the plan's revision 3");
    }

    // Prevents the retention from dropping an event the plan has not taken, and lets it drop old
    // segments only.
    @Test
    void dropsOldSegmentsByTheLimitsButNeverOneAboveWhatThePlanTook() {
        final CrashDisk disk = new CrashDisk();
        final FilePlanStore store = new FilePlanStore(disk, SEGMENT);
        store.open();
        for (long revision = 1; revision <= 12; revision++) {
            store.append(List.of(new PlanStore.Line(revision, line(revision))));
        }
        final PlanStore.Retention two = new PlanStore.Retention(Duration.ofDays(7), 2, 1_000_000);
        final Instant now = Instant.parse("2026-01-02T00:00:00Z");
        assertThat(store.drop(0, now, two))
                .as("nothing above what the plan took is dropped")
                .isEqualTo(1);
        final long kept = store.drop(12, now, two);
        assertThat(kept).as("old segments dropped down to the newest").isGreaterThan(1);
        assertThatThrownBy(() -> store.read(1, 1000))
                .as("a dropped revision is gone, never an empty page")
                .isInstanceOf(PlanStore.Gone.class)
                .satisfies(gone -> assertThat(((PlanStore.Gone) gone).oldest()).isEqualTo(kept));
    }

    // Prevents an event larger than the store bounds from being written at all.
    @Test
    void refusesAnEventOverItsMostBytes() {
        final FilePlanStore store = new FilePlanStore(new CrashDisk(), SEGMENT);
        store.open();
        final String large =
                "{\"revision\":1,\"pad\":\"" + "x".repeat(PlanStore.MOST_EVENT) + "\"}";
        assertThatThrownBy(() -> store.append(List.of(new PlanStore.Line(1, large))))
                .as("an event over its bound")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Prevents events that waited in a large work record from never reaching the plan's log.
    @Test
    void takesInOneAppendEveryEventALargeRecordHeld() {
        final CrashDisk disk = new CrashDisk();
        final FilePlanStore store = new FilePlanStore(disk, SEGMENT);
        store.open();
        final String pad = "x".repeat(PlanStore.MOST_EVENT - 100);
        final List<PlanStore.Line> held = new ArrayList<>();
        for (long revision = 1; revision <= 70; revision++) {
            held.add(
                    new PlanStore.Line(
                            revision, "{\"revision\":" + revision + ",\"pad\":\"" + pad + "\"}"));
        }

        store.append(held);

        assertThat(new FilePlanStore(disk, SEGMENT).open().last())
                .as("the last event the log holds after a start")
                .isEqualTo(70);
    }

    // Prevents a reader from skipping an event between two pages.
    @Test
    void pagesThroughTheLogWithoutSkippingAnEvent() {
        final FilePlanStore store = new FilePlanStore(new CrashDisk(), SEGMENT);
        store.open();
        for (long revision = 1; revision <= 9; revision++) {
            store.append(List.of(new PlanStore.Line(revision, line(revision))));
        }
        final List<Long> read = new ArrayList<>();
        Long since = 1L;
        while (since != null) {
            final PlanStore.Page page = store.read(since, 60);
            page.lines().forEach(line -> read.add(line.revision()));
            since = page.next();
        }
        assertThat(read)
                .as("every event once, in order")
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
    }

    private static PlanJournal journal(final CrashDisk disk) {
        return new PlanJournal(
                new FilePlanStore(disk, SEGMENT),
                new PlanJournal.Applier() {
                    @Override
                    public long taken(final byte @Nullable [] plan) {
                        if (plan == null) {
                            return 0;
                        }
                        final String[] parts = new String(plan, StandardCharsets.UTF_8).split(",");
                        return Long.parseLong(parts[parts.length - 1]);
                    }

                    @Override
                    public byte[] apply(
                            final byte @Nullable [] plan,
                            final List<PlanStore.Line> events,
                            final long oldest) {
                        return plan == null ? new byte[0] : plan;
                    }
                },
                PlanStore.Retention.DEFAULT,
                Clock.fixed(Instant.parse("2026-01-02T00:00:00Z"), ZoneOffset.UTC));
    }

    private static String line(final long revision) {
        return "{\"revision\":" + revision + ",\"marker\":\"m\"}";
    }

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
