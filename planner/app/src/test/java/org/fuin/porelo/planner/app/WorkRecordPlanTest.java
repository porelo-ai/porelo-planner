package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The plan's events committed by the durable work record and appended to the plan's log. */
class WorkRecordPlanTest {

    private static final String SOURCE = "https://example.org/store.git";

    private static final PlanFileCodec CODEC = new PlanFileCodec();

    @TempDir Path directory;

    // Prevents a run's event from being lost or doubled once the record that carries it is written.
    @Test
    void appendsARunsEventOnceAndDropsItFromTheRecordAfterwards() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));
            write(record, event("two"));
            assertThat(record.latest().planEvents())
                    .as("the record keeps no event the log holds")
                    .isEmpty();
            assertThat(texts(record.plan().read(1, 1 << 20)))
                    .as("each event once, numbered in order")
                    .containsExactly("one", "two");
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.plan().last()).as("a restart keeps the log as it was").isEqualTo(2);
        }
    }

    // Prevents a writer's own new event, which it still holds after its write, from being numbered
    // again by its next write.
    @Test
    void numbersAWritersEventOnceThoughItsNextWriteCarriesItAgain() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            record.locked(
                    session -> {
                        final Snapshot first =
                                session.read().withPlanEvents(List.of(event("once")));
                        session.write(first.withGeneration(1));
                        session.write(first.withGeneration(2));
                        return null;
                    });
            assertThat(record.plan().last()).as("one event, not two").isEqualTo(1);
        }
    }

    // Prevents two writers, one holding the writer lock and one marking a save, from taking the
    // same revision.
    @Test
    void givesTwoWritersAtOnceTwoRevisions() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false);
                var executor = Executors.newSingleThreadExecutor()) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            final CountDownLatch read = new CountDownLatch(1);
            final CountDownLatch marked = new CountDownLatch(1);
            final var writer =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                final Snapshot seen = session.read();
                                                read.countDown();
                                                await(marked);
                                                session.write(
                                                        seen.withGeneration(seen.generation() + 1)
                                                                .withPlanEvents(
                                                                        List.of(event("locked"))));
                                                return null;
                                            }));
            await(read);
            final WorkRun.Mark mark =
                    record.mark(
                            "save-1",
                            snapshot ->
                                    snapshot.withPlanEvents(
                                            append(snapshot.planEvents(), event("marked"))));
            marked.countDown();
            writer.get(10, TimeUnit.SECONDS);
            record.abandon(mark);
            assertThat(texts(record.plan().read(1, 1 << 20)))
                    .as("both events, each with a revision of its own")
                    .containsExactly("marked", "locked");
        }
    }

    // Prevents an event the plan cannot take from failing a run's write that already stands on the
    // disk, which would leave the run's caller with an error for a change that was made.
    @Test
    void letsARunsWriteStandThoughThePlanCannotTakeItsEvent() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, new PlanStore.Line(0, "{\"revision\":0,\"marker\":\"unreadable\"}"));
            assertThat(record.latest().generation()).as("the run's write stands").isEqualTo(1);
            assertThatThrownBy(() -> record.plan().plan())
                    .as("the plan says it is damaged instead of answering without the event")
                    .isInstanceOf(PlanStore.Unavailable.class);
        }
    }

    // Prevents a change of the plan alone from sharing a revision with an event the record holds.
    @Test
    void commitsAChangeOfThePlanAloneAfterTheEventsBeforeIt() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("run"));
            final PlanStore.Line line = record.commitPlan(WorkRecordPlanTest::planLine);
            assertThat(line.revision()).as("the next revision").isEqualTo(2);
            assertThat(record.plan().last()).as("forced before it answered").isEqualTo(2);
        }
    }

    // Prevents a pending event from being lost when the record is cleared for another source.
    @Test
    void appendsThePendingEventsOfARecordClearedForAnotherSource() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("before"));
        }
        // The record as a crash right after its write leaves it: the event still pending in it.
        final Path work = projectDirectory().resolve("work.json");
        final var tree =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(work.toFile());
        final var events = tree.putArray("planEvents");
        events.addObject().put("revision", 1).put("line", line(1, "before"));
        events.addObject().put("revision", 2).put("line", line(2, "pending"));
        final String pending = WorkRecord.JSON.writeValueAsString(tree);
        Files.writeString(work, pending, StandardCharsets.UTF_8);
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/other.git", null);
            assertThat(texts(record.plan().read(1, 1 << 20)))
                    .as("the pending event is in the log though the record was cleared")
                    .containsExactly("before", "pending");
        }
    }

    // Prevents a run's event from being lost when its append fails after the record that carries it
    // was written, or from being appended twice once the log takes it again.
    @Test
    void keepsARunsEventWhoseAppendFailedAfterItsRecordAndAppendsItOnceLater() throws Exception {
        final Path segment;
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));
            segment = onlySegment();
            Files.setPosixFilePermissions(segment, PosixFilePermissions.fromString("r--------"));
            write(record, event("two"));
            assertThat(record.latest().planEvents())
                    .as("the record still carries the event the log refused")
                    .extracting(PlanStore.Line::revision)
                    .containsExactly(2L);
        } finally {
            Files.setPosixFilePermissions(
                    onlySegment(), PosixFilePermissions.fromString("rw-------"));
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            write(record, event("three"));
            assertThat(texts(record.plan().read(1, 1 << 20)))
                    .as("each event once, in order, after the log takes them again")
                    .containsExactly("one", "two", "three");
        }
    }

    // Prevents a change of the plan alone from taking the revision of an event that a record write
    // whose outcome is unknown may have left on the disk.
    @Test
    void refusesAChangeOfThePlanAloneWhileTheRecordsLastWriteIsNotKnownToStand() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));
            final Path project = projectDirectory();
            Files.setPosixFilePermissions(project, PosixFilePermissions.fromString("r-x------"));
            try {
                assertThatThrownBy(() -> write(record, event("unsure")))
                        .as("the record cannot be written")
                        .isInstanceOf(RuntimeException.class);
                assertThatThrownBy(() -> record.commitPlan(WorkRecordPlanTest::planLine))
                        .as("no revision is given while the record's write is unsure")
                        .isInstanceOf(PlanStore.Unavailable.class);
            } finally {
                Files.setPosixFilePermissions(
                        project, PosixFilePermissions.fromString("rwx------"));
            }
            write(record, event("two"));
            assertThat(record.commitPlan(WorkRecordPlanTest::planLine).revision())
                    .as("a write that stands lets the plan go on")
                    .isEqualTo(3);
        }
    }

    // Prevents the plan's files from loading only in the state directory they were written in.
    @Test
    void loadsThePlansFilesFromAnotherStateDirectoryUnchanged() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));
        }
        final Path from = projectDirectory();
        final List<Path> planFiles;
        try (Stream<Path> listed = Files.list(from)) {
            planFiles =
                    listed.filter(
                                    path ->
                                            path.getFileName().toString().equals("plan.json")
                                                    || path.getFileName()
                                                            .toString()
                                                            .startsWith("events-"))
                            .toList();
        }
        assertThat(planFiles).as("the plan's file and one segment").hasSize(2);
        final Path elsewhere = Files.createTempDirectory(directory, "elsewhere");
        final Path to = projectDirectory(elsewhere);
        final var owner =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Files.createDirectory(to.getParent(), owner);
        Files.createDirectory(to, owner);
        for (final Path file : planFiles) {
            Files.copy(file, to.resolve(file.getFileName()));
        }
        Files.copy(from.resolve("work.json"), to.resolve("work.json"));
        try (WorkRecord records = new WorkRecord(environment(elsewhere), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            assertThat(texts(record.plan().read(1, 1 << 20)))
                    .as("the same events from another state directory")
                    .containsExactly("one");
        }
    }

    private Path onlySegment() throws java.io.IOException {
        try (Stream<Path> listed = Files.list(projectDirectory())) {
            return listed.filter(path -> path.getFileName().toString().startsWith("events-"))
                    .reduce(
                            (one, two) -> {
                                throw new IllegalStateException("more than one segment");
                            })
                    .orElseThrow();
        }
    }

    private static String planLine(final long revision) {
        return line(revision, "plan");
    }

    private Path projectDirectory() {
        return projectDirectory(directory);
    }

    private static Path projectDirectory(final Path state) {
        return state.resolve("porelo-planner").resolve("project");
    }

    private static Map<String, String> environment(final Path state) {
        return Map.of("XDG_STATE_HOME", state.toString());
    }

    private static void write(final WorkRun.Record record, final PlanStore.Line event) {
        record.locked(
                session -> {
                    final Snapshot seen = session.read();
                    session.write(
                            seen.withGeneration(seen.generation() + 1)
                                    .withPlanEvents(append(seen.planEvents(), event)));
                    return null;
                });
    }

    private static PlanStore.Line event(final String marker) {
        return new PlanStore.Line(0, line(0, marker));
    }

    /** A plan's start, the one event the plan's fold takes without a plan before it. */
    private static String line(final long revision, final String marker) {
        return CODEC.line(
                new PlanEvent(
                        revision,
                        Instant.parse("2026-12-10T08:00:00Z"),
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        new Reason("STARTED", "Started."),
                        null,
                        marker,
                        Map.of(
                                "end", "2026-12-10T20:00:00Z",
                                "tokens", "1000",
                                "story", "ST1",
                                "issues", "AA1")));
    }

    private static List<PlanStore.Line> append(
            final List<PlanStore.Line> lines, final PlanStore.Line line) {
        final List<PlanStore.Line> all = new ArrayList<>(lines);
        all.add(line);
        return all;
    }

    private static List<String> texts(final PlanStore.Page page) {
        return page.lines().stream().map(line -> CODEC.event(line.line()).subject()).toList();
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("waited in vain");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
