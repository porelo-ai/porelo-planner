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
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The plans' events committed by the durable work record and appended to each plan's log, each plan
 * in a folder of its own.
 */
class WorkRecordPlanTest {

    private static final String SOURCE = "https://example.org/store.git";

    private static final PlanFileCodec CODEC = new PlanFileCodec();

    @TempDir Path directory;

    @Test
    void aStateDirectoryGivenHoldsThePlansBesideTheHostId() throws Exception {
        // Harm: the plans kept in the account's state directory while the host id is kept in the
        // one given, so the id does not move with them, and a lost id is made anew beside plans.
        final Path account = directory.resolve("account");
        final Path given = Files.createDirectories(directory.resolve("given"));
        Files.setPosixFilePermissions(given, PosixFilePermissions.fromString("rwx------"));
        host(account, given).id();
        try (WorkRecord records =
                new WorkRecord(
                        environment(account),
                        false,
                        org.fuin.porelo.planner.store.files.PrivateFiles.ofSystem(),
                        org.fuin.porelo.wire.LimitFactors.DEFAULT,
                        given.toString())) {
            write(records.open("project", SOURCE, null), event("one"));
        }
        final List<Path> ids;
        final List<Path> plans;
        try (Stream<Path> all = Files.walk(given)) {
            final List<Path> found = all.toList();
            ids = found.stream().filter(p -> p.endsWith(KeptHost.FILE)).toList();
            plans = found.stream().filter(p -> p.endsWith(Path.of("project", "plans"))).toList();
        }

        assertThat(ids).as("the host id in the directory given").hasSize(1);
        assertThat(plans).as("the plans in the directory given").hasSize(1);
        assertThat(plans.getFirst().getParent().getParent())
                .as("one folder holds both")
                .isEqualTo(ids.getFirst().getParent());
        assertThat(account).as("nothing in the account's").doesNotExist();
        Files.delete(ids.getFirst());
        assertThatThrownBy(() -> host(account, given).id())
                .as("a lost id is not made anew beside the plans")
                .hasMessageContaining("plans are kept");
    }

    private static KeptHost host(final Path account, final Path given) {
        return new KeptHost(
                org.fuin.porelo.planner.store.files.PrivateFiles.ofSystem(),
                environment(account),
                given.toString());
    }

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
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
                    .as("each event once, numbered in order")
                    .containsExactly("one", "two");
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.plan("plan-1").last())
                    .as("a restart keeps the log as it was")
                    .isEqualTo(2);
        }
    }

    @Test
    void aJoinNotFinishedIsKeptAfterARestartAndOneOfUnnotedIssuesIsRefused() {
        // Harm: a restart forgets that marked issues still join their plan, and frees them.
        final String group = java.util.UUID.randomUUID().toString();
        final Marking note =
                new Marking(
                        List.of(group),
                        List.of("AA1", "AA2"),
                        new Marking.Joining("ST1", List.of("AA2")));
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            note(records.open("project", SOURCE, null), note);
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.latest().markings())
                    .as("the note after a restart")
                    .containsExactly(Map.entry("plan-1", note));
            note(
                    record,
                    new Marking(
                            List.of(group),
                            List.of("AA1"),
                            new Marking.Joining("ST1", List.of("AA2"))));
        }
        try (WorkRecord damaged = new WorkRecord(environment(directory), false)) {
            assertThatThrownBy(() -> damaged.open("project", SOURCE, null).latest())
                    .as("a record whose join names an issue without a note of its mark")
                    .isInstanceOf(org.fuin.porelo.planner.core.WorkRefusal.class)
                    .hasMessageContaining("fails its check");
        }
    }

    @Test
    void aRecordWrittenBeforeANoteKeptBlockersIsReadWithItsNote() throws Exception {
        // Harm: the planner refuses the record of the version before, or forgets the marks of a
        // release a stop cut off, once it is updated.
        final String group = "3f0c5a52-6f0b-4d0e-9d6e-0a6f4f2f7b11";
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            write(records.open("project", SOURCE, null), event("one"));
        }
        Files.writeString(
                projectDirectory().resolve("work.json"),
                """
                {"version":1,"project":"project","repository":"%s","branch":null,"generation":7,
                 "runs":{},"ideas":{},"results":{},"followed":{},"reports":{},"planEvents":{},
                 "markings":{"plan-1":{"groups":["%s"],"issues":["AA1","AA2"],"joins":null}},
                 "moves":{"number":-1,"waiting":{}},"builds":{},"refusedStarts":{},"deputy":{},
                 "deputies":{},"assistants":{},"reported":{},"splits":{}}
                """
                        .formatted(SOURCE, group),
                StandardCharsets.UTF_8);
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            assertThat(again.open("project", SOURCE, null).latest().markings())
                    .as("the note, which adds no blocker")
                    .containsExactly(
                            Map.entry(
                                    "plan-1", new Marking(List.of(group), List.of("AA1", "AA2"))));
        }
    }

    @Test
    void theBlockersOfANoteAreKeptAfterARestartAndOneOfNoIssueIsRefused() {
        // Harm: a stop forgets which blockers a refused release added, and they stay for good.
        final Marking note =
                new Marking(
                                List.of(java.util.UUID.randomUUID().toString()),
                                List.of("AA1", "AA2"),
                                Map.of("AA2", List.of("AA1", "AA3")),
                                null)
                        .adding(
                                java.util.UUID.randomUUID().toString(),
                                Map.of("AA1", List.of("AA3")));
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            note(records.open("project", SOURCE, null), note);
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.latest().markings())
                    .as("the note after a restart")
                    .containsExactly(Map.entry("plan-1", note));
            note(record, note.withBlockers(Map.of("AA2", List.of("../AA1"))));
        }
        try (WorkRecord damaged = new WorkRecord(environment(directory), false)) {
            assertThatThrownBy(() -> damaged.open("project", SOURCE, null).latest())
                    .as("a record whose note names no issue as a blocker")
                    .isInstanceOf(org.fuin.porelo.planner.core.WorkRefusal.class);
        }
    }

    @Test
    void theNoteOfAReleaseOf500IssuesWithTheirBlockersHasRoomInTheRecord() {
        // Harm: a large draft can never be released, as what it adds cannot be noted.
        final List<String> issues = new java.util.ArrayList<>();
        final Map<String, List<String>> blockers = new java.util.LinkedHashMap<>();
        for (int at = 1; at <= 500; at++) {
            final String issue = "a-repository-with-a-rather-long-name#" + (10_000 + at);
            if (at > 10) {
                blockers.put(issue, List.copyOf(issues.subList(at - 11, at - 1)));
            }
            issues.add(issue);
        }
        final Marking note =
                new Marking(
                        List.of(
                                java.util.UUID.randomUUID().toString(),
                                java.util.UUID.randomUUID().toString()),
                        issues,
                        blockers,
                        null);
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            note(records.open("project", SOURCE, null), note);
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            assertThat(again.open("project", SOURCE, null).latest().markings())
                    .as("the whole note after a restart")
                    .containsExactly(Map.entry("plan-1", note));
        }
    }

    private static void note(final WorkRun.Record record, final Marking note) {
        record.locked(
                session -> {
                    final Snapshot now = session.read();
                    session.write(now.withMarkings(now.generation() + 1, Map.of("plan-1", note)));
                    return true;
                });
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
                                session.read()
                                        .withPlanEvents(Map.of("plan-1", List.of(event("once"))));
                        session.write(first.withGeneration(1));
                        session.write(first.withGeneration(2));
                        return null;
                    });
            assertThat(record.plan("plan-1").last()).as("one event, not two").isEqualTo(1);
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
                                                                        Map.of(
                                                                                "plan-1",
                                                                                List.of(
                                                                                        event(
                                                                                                "locked")))));
                                                return null;
                                            }));
            await(read);
            final WorkRun.Mark mark =
                    record.mark(
                            "save-1",
                            snapshot ->
                                    snapshot.withPlanEvents(
                                            Map.of(
                                                    "plan-1",
                                                    append(
                                                            snapshot.planEvents()
                                                                    .getOrDefault(
                                                                            "plan-1", List.of()),
                                                            event("marked")))));
            marked.countDown();
            writer.get(10, TimeUnit.SECONDS);
            record.abandon(mark);
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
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
            assertThatThrownBy(() -> record.plan("plan-1").plan())
                    .as("the plan says it is damaged instead of answering without the event")
                    .isInstanceOf(PlanStore.Unavailable.class);
        }
    }

    // Prevents a plan from starting on a log that cannot take its start, its deputy switched on.
    @Test
    void aChangeOfADamagedPlanWithOneOfTheRecordIsRefusedWholeAndASoundOneIsNumbered() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            final java.util.function.UnaryOperator<Snapshot> change =
                    work ->
                            org.fuin.porelo.planner.core.deputy.DeputyRecord.switched(
                                    work, "plan-1", true, java.time.Instant.EPOCH);
            final List<Long> first = new java.util.ArrayList<>();
            record.commitPlanLines(
                    "plan-1",
                    revision -> {
                        first.add(revision);
                        return List.of(line(revision, "one"), line(revision + 1, "two"));
                    },
                    change);
            assertThat(first).as("the first revision").containsExactly(1L);
            assertThat(record.plan("plan-1").last()).as("both lines").isEqualTo(2);
            assertThat(record.latest().deputies().get("plan-1").on()).isTrue();
            records.forget("project");
            final WorkRun.Record again = records.open("project", SOURCE, null);
            assertThat(texts(again.plan("plan-1").read(1, 1 << 20)))
                    .as("each line once after a restart")
                    .containsExactly("one", "two");
            assertThat(again.latest().deputies().get("plan-1").on()).isTrue();

            write(again, new PlanStore.Line(0, "{\"revision\":0,\"marker\":\"unreadable\"}"));
            final Snapshot before = again.latest();
            assertThatThrownBy(
                            () ->
                                    again.commitPlanLines(
                                            "plan-1",
                                            revision -> List.of(line(revision, "three")),
                                            work ->
                                                    org.fuin.porelo.planner.core.deputy.DeputyRecord
                                                            .switched(
                                                                    work,
                                                                    "plan-1",
                                                                    false,
                                                                    java.time.Instant.EPOCH)))
                    .isInstanceOf(PlanStore.Unavailable.class);
            assertThat(again.latest()).as("nothing of it is written").isEqualTo(before);
        }
    }

    // Prevents a change of the plan alone from sharing a revision with an event the record holds.
    @Test
    void commitsAChangeOfThePlanAloneAfterTheEventsBeforeIt() {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("run"));
            final PlanStore.Line line = record.commitPlan("plan-1", WorkRecordPlanTest::planLine);
            assertThat(line.revision()).as("the next revision").isEqualTo(2);
            assertThat(record.plan("plan-1").last()).as("forced before it answered").isEqualTo(2);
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
        final var events = tree.putObject("planEvents").putArray("plan-1");
        events.addObject().put("revision", 1).put("line", line(1, "before"));
        events.addObject().put("revision", 2).put("line", line(2, "pending"));
        final String pending = WorkRecord.JSON.writeValueAsString(tree);
        Files.writeString(work, pending, StandardCharsets.UTF_8);
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/other.git", null);
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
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
            assertThat(record.latest().planEvents().get("plan-1"))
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
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
                    .as("each event once, in order, after the log takes them again")
                    .containsExactly("one", "two", "three");
        }
    }

    // Prevents an event as large as one may be from filling the record that carries it, or from
    // being lost while the log cannot take it.
    @Test
    void keepsTheLargestEventPendingUnderTheRecordsOwnBoundAndAppendsItLater() throws Exception {
        final PlanStore.Line large = largest();
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));
            Files.setPosixFilePermissions(
                    onlySegment(), PosixFilePermissions.fromString("r--------"));
            write(record, large);
            assertThat(record.latest().planEvents().get("plan-1"))
                    .as("the record carries it")
                    .hasSize(1);
            assertThat(Files.size(projectDirectory().resolve("work.json")))
                    .as("the record's size with it")
                    .isBetween((long) PlanStore.MOST_EVENT, 2L * PlanStore.MOST_EVENT);
        } finally {
            Files.setPosixFilePermissions(
                    onlySegment(), PosixFilePermissions.fromString("rw-------"));
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            write(record, event("three"));
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
                    .as("each event once, in order")
                    .containsExactly("one", "large", "three");
        }
    }

    /** An event as large as one may be before it is numbered. */
    private static PlanStore.Line largest() {
        final int most = PlanStore.MOST_EVENT - PlanStore.Line.NUMBER_ROOM;
        final int rest = most - large("").getBytes(StandardCharsets.UTF_8).length;
        return new PlanStore.Line(0, large("x".repeat(rest)));
    }

    private static String large(final String issue) {
        return CODEC.line(
                new PlanEvent(
                        0,
                        Instant.parse("2026-12-10T08:00:00Z"),
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        new Reason("STARTED", "Started."),
                        null,
                        "large",
                        Map.of(
                                "end", "2026-12-10T20:00:00Z",
                                "tokens", "1000",
                                "story", "ST1",
                                "issues", issue)));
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
                assertThatThrownBy(() -> record.commitPlan("plan-1", WorkRecordPlanTest::planLine))
                        .as("no revision is given while the record's write is unsure")
                        .isInstanceOf(PlanStore.Unavailable.class);
            } finally {
                Files.setPosixFilePermissions(
                        project, PosixFilePermissions.fromString("rwx------"));
            }
            write(record, event("two"));
            assertThat(record.commitPlan("plan-1", WorkRecordPlanTest::planLine).revision())
                    .as("a write that stands lets the plan go on")
                    .isEqualTo(3);
        }
    }

    // Harm: what the person keeps beside a plan is gone after a restart, or a refused change of it
    // leaves the plan's file broken.
    @Test
    void whatIsKeptBesideAPlanSurvivesARestartAndARefusedChangeLeavesTheFileAsItWas()
            throws Exception {
        final org.fuin.porelo.planner.core.plan.PlanVariant variant =
                new org.fuin.porelo.planner.core.plan.PlanVariant(
                        "Friday",
                        Instant.parse("2026-12-10T09:00:00Z"),
                        1,
                        new org.fuin.porelo.planner.core.plan.InputsChange(
                                List.of("AA1"), Map.of(), 2, null, null, Map.of(), Map.of()),
                        Map.of(),
                        Map.of(),
                        org.fuin.porelo.planner.core.plan.Calibration.NONE);
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));

            record.rewritePlan(
                    "plan-1",
                    bytes -> CODEC.file(CODEC.file(bytes).withVariants(List.of(variant))));

            final Map<Path, String> before = contents();
            assertThatThrownBy(
                            () ->
                                    record.rewritePlan(
                                            "plan-1",
                                            bytes -> {
                                                throw new IllegalStateException("refused");
                                            }))
                    .as("what the change threw")
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.rewritePlan("plan-unknown", bytes -> bytes))
                    .as("a plan the record does not hold")
                    .isInstanceOf(PlanStore.Unavailable.class);
            assertThat(contents()).as("the plans' files, none more").isEqualTo(before);
            assertThat(record.plan("plan-1").last()).as("no revision").isEqualTo(1);
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(CODEC.file(record.plan("plan-1").plan()).variants())
                    .as("the variant after a restart")
                    .containsExactly(variant);
        }
    }

    /** Every file and folder of the project's plans, a file with its bytes. */
    private Map<Path, String> contents() throws Exception {
        final Map<Path, String> contents = new java.util.TreeMap<>();
        try (Stream<Path> all = Files.walk(projectDirectory().resolve("plans"))) {
            for (final Path each : all.toList()) {
                contents.put(
                        each,
                        Files.isDirectory(each)
                                ? "a folder"
                                : Files.readString(each, StandardCharsets.UTF_8));
            }
        }
        return contents;
    }

    // Harm: a read of a plan the project does not hold, or a change of a plan the record refuses,
    // leaves an empty folder that every later start lists as one more plan of the project.
    @Test
    void neitherAReadOfAnUnknownPlanNorARefusedChangeOfOneMakesAFolder() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            write(record, event("one"));

            assertThat(record.plan("plan-read").plan())
                    .as("an unknown plan reads as none")
                    .isNull();
            assertThat(record.plan("plan-read").last()).as("with no event").isZero();

            final Path project = projectDirectory();
            Files.setPosixFilePermissions(project, PosixFilePermissions.fromString("r-x------"));
            try {
                assertThatThrownBy(() -> write(record, event("unsure")))
                        .as("the record cannot be written")
                        .isInstanceOf(RuntimeException.class);
                assertThatThrownBy(
                                () ->
                                        record.commitPlan(
                                                "plan-refused", WorkRecordPlanTest::planLine))
                        .as("the change refused while the record's write is unsure")
                        .isInstanceOf(PlanStore.Unavailable.class);
            } finally {
                Files.setPosixFilePermissions(
                        project, PosixFilePermissions.fromString("rwx------"));
            }

            assertThat(record.planIds()).as("the plans the record keeps").containsExactly("plan-1");
            assertThat(project.resolve("plans").resolve("plan-read"))
                    .as("no folder for the read")
                    .doesNotExist();
            assertThat(project.resolve("plans").resolve("plan-refused"))
                    .as("no folder for the refused change")
                    .doesNotExist();
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            assertThat(again.open("project", SOURCE, null).planIds())
                    .as("a restart lists no other plan")
                    .containsExactly("plan-1");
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
        try (Stream<Path> listed = Files.list(from.resolve("plans/plan-1"))) {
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
            Files.createDirectories(to.resolve("plans/plan-1"), owner);
            Files.copy(file, to.resolve("plans/plan-1").resolve(file.getFileName()));
        }
        Files.copy(from.resolve("work.json"), to.resolve("work.json"));
        try (WorkRecord records = new WorkRecord(environment(elsewhere), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            assertThat(texts(record.plan("plan-1").read(1, 1 << 20)))
                    .as("the same events from another state directory")
                    .containsExactly("one");
        }
    }

    // Harm: two plans of one project share a folder or a journal, so ending one ends or changes
    // the other, or a restart reads back only one of them.
    @Test
    void twoPlansKeepAFolderAndJournalEachAndEndingOneLeavesTheOtherAsItWas() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            record.locked(
                    session -> {
                        final Snapshot seen = session.read();
                        session.write(
                                seen.withGeneration(seen.generation() + 1)
                                        .withPlanEvents(
                                                Map.of(
                                                        "plan-a",
                                                        List.of(started("plan-a", "ST1")),
                                                        "plan-b",
                                                        List.of(started("plan-b", "ST2")))));
                        return null;
                    });
            assertThat(record.planIds())
                    .as("a journal of each plan")
                    .containsExactlyInAnyOrder("plan-a", "plan-b");
            assertThat(segments("plan-a")).as("the first plan's own folder").isNotEmpty();
            assertThat(segments("plan-b")).as("the second plan's own folder").isNotEmpty();
            final List<PlanStore.Line> before = record.plan("plan-b").read(1, 1 << 20).lines();

            record.commitPlan("plan-a", revision -> ended(revision, "plan-a"));

            assertThat(state(record, "plan-a")).as("the first plan").isEqualTo(PlanState.ENDED);
            assertThat(state(record, "plan-b")).as("the second plan").isEqualTo(PlanState.RUNNING);
            assertThat(record.plan("plan-b").read(1, 1 << 20).lines())
                    .as("the second plan's events, unchanged")
                    .isEqualTo(before);
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.planIds())
                    .as("both plans read back after a restart")
                    .containsExactlyInAnyOrder("plan-a", "plan-b");
            assertThat(state(record, "plan-a")).as("the first plan").isEqualTo(PlanState.ENDED);
            assertThat(state(record, "plan-b")).as("the second plan").isEqualTo(PlanState.RUNNING);
        }
    }

    // Harm: after an update some of a project's plans are gone, or each start brings them over
    // anew.
    @Test
    void tenFilesOfAnOlderPlannerAreAllReadAndStandInTheNewForm() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            for (int at = 0; at < 10; at++) {
                final String id = "older-" + at;
                record.commitPlan(
                        id,
                        revision ->
                                CODEC.line(
                                        CODEC.event(started(id, "ST1").line())
                                                .withRevision(revision)));
            }
        }
        for (int at = 0; at < 10; at++) {
            // Of the two forms version 1 had, in turn.
            Files.writeString(
                    planFile("older-" + at),
                    PlanFileCodecTest.stored(
                                    at % 2 == 0
                                            ? "version-1-before-the-persons-limits.json"
                                            : "version-1.json")
                            .replace("\"plan-1\"", "\"older-" + at + "\""));
        }

        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);

            for (int at = 0; at < 10; at++) {
                assertThat(state(record, "older-" + at))
                        .as("the plan older-" + at)
                        .isEqualTo(PlanState.RUNNING);
                assertThat(Files.readString(planFile("older-" + at)))
                        .as("its file on the disk")
                        .startsWith("{\"version\":3,");
            }
        }
    }

    private Path planFile(final String id) {
        return projectDirectory().resolve("plans").resolve(id).resolve("plan.json");
    }

    // Harm: a plan the project kept before each plan had a folder of its own is read as one of
    // the new plans, or stays on the disk unsaid.
    @Test
    void theProjectsOneOldPlanIsDroppedAtTheOpenWithALogLine() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            write(records.open("project", SOURCE, null), event("kept"));
        }
        final var ownerOnly = PosixFilePermissions.fromString("rw-------");
        final Path oldPlan = projectDirectory().resolve("plan.json");
        final Path oldSegment = projectDirectory().resolve("events-1.jsonl");
        Files.writeString(oldPlan, "{}", StandardCharsets.UTF_8);
        Files.writeString(oldSegment, line(1, "old") + "\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(oldPlan, ownerOnly);
        Files.setPosixFilePermissions(oldSegment, ownerOnly);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(WorkRecord.class);
        log.addAppender(lines);
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.planIds())
                    .as("the plan kept in its folder")
                    .containsExactly("plan-1");
        } finally {
            log.detachAppender(lines);
        }

        assertThat(oldPlan).as("the old plan's file").doesNotExist();
        assertThat(oldSegment).as("the old plan's log").doesNotExist();
        assertThat(lines.list)
                .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .as("one line that says so")
                .filteredOn(line -> line.contains("single plan"))
                .singleElement()
                .satisfies(
                        line ->
                                assertThat(line)
                                        .as("naming the project")
                                        .contains("project")
                                        .contains("one folder each"));
    }

    // Harm: a restart drops the whole record, a plan's run and every idea, result and report with
    // it, because a run beside it belongs to no plan, as every run of a Start on a story does.
    @Test
    void aRunOfNoPlanBesideARunOfAPlanIsKeptAfterARestart() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            records.open("project", SOURCE, null)
                    .locked(
                            session -> {
                                session.write(
                                        new Snapshot(
                                                1,
                                                Map.of(
                                                        "ST1",
                                                        planless("ST1"),
                                                        "ST2",
                                                        ofPlan(planless("ST2"), "plan-2"))));
                                return null;
                            });
        }
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.latest().runs())
                    .as("both runs kept, the plan's under its story and plan")
                    .containsOnlyKeys("ST1", "ST2@plan-2");
            assertThat(java.util.Objects.requireNonNull(record.latest().runs().get("ST1")).plan())
                    .as("the run of the Start still of no plan")
                    .isNull();
            assertThat(
                            java.util.Objects.requireNonNull(
                                            record.latest().runs().get("ST2@plan-2"))
                                    .plan())
                    .as("the run of the plan still of its plan")
                    .isEqualTo("plan-2");
            assertThat(record.latest().generation()).as("no reset").isEqualTo(1);
        }
        withoutPlanProperty();
        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            final WorkRun.Record record = again.open("project", SOURCE, null);
            assertThat(record.latest().runs())
                    .as("a record whose runs name no plan property is kept too")
                    .containsOnlyKeys("ST1", "ST2");
            assertThat(record.latest().runs().values())
                    .as("each run then of no plan")
                    .allSatisfy(run -> assertThat(run.plan()).as("its plan").isNull());
        }
    }

    // Harm: an entry under the plans folder that is no plan's folder is passed over, or fails the
    // open with an error the person cannot read.
    @Test
    void anEntryOfThePlansFolderThatIsNoPlanRefusesTheRecordWithItsReason() throws Exception {
        try (WorkRecord records = new WorkRecord(environment(directory), false)) {
            write(records.open("project", SOURCE, null), event("kept"));
        }
        final Path stray = projectDirectory().resolve("plans").resolve("Not A Plan");
        Files.writeString(stray, "marker", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(stray, PosixFilePermissions.fromString("rw-------"));

        try (WorkRecord again = new WorkRecord(environment(directory), false)) {
            assertThatThrownBy(() -> again.open("project", SOURCE, null))
                    .as("the record refused")
                    .isInstanceOf(org.fuin.porelo.planner.core.WorkRefusal.class)
                    .hasMessageContaining("no plan's folder");
        }
    }

    private List<Path> segments(final String plan) throws java.io.IOException {
        try (Stream<Path> listed = Files.list(projectDirectory().resolve("plans").resolve(plan))) {
            return listed.filter(path -> path.getFileName().toString().startsWith("events-"))
                    .toList();
        }
    }

    private static PlanState state(final WorkRun.Record record, final String plan) {
        final org.fuin.porelo.planner.core.plan.@org.jspecify.annotations.Nullable Plan read =
                PlanFold.apply(CODEC, null, record.plan(plan).read(1, 1 << 20).lines());
        return java.util.Objects.requireNonNull(read, "the plan " + plan).state();
    }

    /** A plan's start of a story, numbered by the record. */
    private static PlanStore.Line started(final String plan, final String story) {
        return new PlanStore.Line(
                0,
                CODEC.line(
                        new PlanEvent(
                                0,
                                Instant.parse("2026-12-10T08:00:00Z"),
                                EventKind.PLAN_STARTED,
                                Maker.PERSON,
                                new Reason("STARTED", "Started."),
                                null,
                                plan,
                                Map.of(
                                        "end", "2026-12-10T20:00:00Z",
                                        "tokens", "1000",
                                        "story", story,
                                        "issues", "AA1"))));
    }

    /** The person's end of a plan, at a revision. */
    private static String ended(final long revision, final String plan) {
        return CODEC.line(
                new PlanEvent(
                        revision,
                        Instant.parse("2026-12-10T09:00:00Z"),
                        EventKind.PLAN_ENDED,
                        Maker.PERSON,
                        new Reason("ENDED_BY_PERSON", "The person ended the plan."),
                        null,
                        plan,
                        Map.of()));
    }

    /** A run kept before each run had its plan. */
    private static Run planless(final String story) {
        return new Run(
                "00000000-0000-0000-0000-000000000001",
                story,
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(),
                Map.of(),
                false,
                false,
                null);
    }

    /** The record as one written before each run had its plan leaves it: no run names a plan. */
    private void withoutPlanProperty() throws java.io.IOException {
        final Path work = projectDirectory().resolve("work.json");
        final var tree =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(work.toFile());
        for (final var run : tree.path("runs")) {
            ((tools.jackson.databind.node.ObjectNode) run).remove("plan");
        }
        Files.writeString(work, WorkRecord.JSON.writeValueAsString(tree), StandardCharsets.UTF_8);
    }

    /** A run as it is under another id, belonging to a plan. */
    private static Run ofPlan(final Run run, final String plan) {
        return new Run(
                "00000000-0000-0000-0000-000000000002",
                plan,
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    private Path onlySegment() throws java.io.IOException {
        try (Stream<Path> listed = Files.list(projectDirectory().resolve("plans/plan-1"))) {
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
                                    .withPlanEvents(
                                            Map.of(
                                                    "plan-1",
                                                    append(
                                                            seen.planEvents()
                                                                    .getOrDefault(
                                                                            "plan-1", List.of()),
                                                            event))));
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
