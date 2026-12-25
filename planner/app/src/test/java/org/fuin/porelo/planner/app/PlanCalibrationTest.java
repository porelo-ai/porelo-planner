package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Calibration;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.MemoryPlanResults;
import org.fuin.porelo.planner.core.plan.MemoryPlanStore;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanResult;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Calibration survives independent plan endings, crashes and older snapshots. */
class PlanCalibrationTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String SOURCE = "https://example.org/store.git";
    private static final PlanFileCodec CODEC = new PlanFileCodec();
    private static final PlanResultCodec RESULTS = new PlanResultCodec();

    @TempDir Path directory;

    // Harm: concurrent plan endings overwrite each other or the next start loses their samples.
    @Test
    void twoPlansEndingAtOnceKeepBothResultsAcrossTheNextStartAndRestart() throws Exception {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false);
                var workers = Executors.newFixedThreadPool(2)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            final var one = workers.submit(() -> finish(record, "one", 2));
            final var two = workers.submit(() -> finish(record, "two", 1));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
            record.commitPlan("next", revision -> CODEC.line(start("next", revision, 1)));
            assertThat(records.calibration("project"))
                    .as("all three samples from both plans survive a new start")
                    .isEqualTo(new Calibration(0.25, 3, 2, Calibration.Source.MEASURED));
        }
        try (WorkRecord restarted = new WorkRecord(environment, false)) {
            restarted.open("project", SOURCE, null);
            assertThat(restarted.calibration("project"))
                    .as("the same measurement survives reopening each plan")
                    .isEqualTo(new Calibration(0.25, 3, 2, Calibration.Source.MEASURED));
        }
        try (var files = Files.walk(directory)) {
            final List<Path> results = files.filter(p -> p.endsWith("plan-results.jsonl")).toList();
            assertThat(results).as("one project file holds all results").hasSize(1);
            assertThat(results.getFirst().getParent().resolve("plans"))
                    .as("results stand beside the plans directory")
                    .isDirectory();
        }
    }

    // Harm: a forced ending followed by a crash never supplies a measurement, or supplies it twice,
    // or the ending is refused although it stands.
    @Test
    void aCrashAfterTheEndingEventKeepsTheMissingResultOnceAtOpen() {
        final MemoryPlanStore store = new MemoryPlanStore();
        final MemoryPlanResults results = new MemoryPlanResults(RESULTS::key);
        final Clock clock = Clock.fixed(START, ZoneOffset.UTC);
        final PlanJournal.Results kept = RESULTS.journal(() -> results);
        final PlanJournal interrupted =
                new PlanJournal(
                        store,
                        CODEC,
                        PlanStore.Retention.DEFAULT,
                        clock,
                        new PlanJournal.Results() {
                            @Override
                            public boolean ends(final PlanStore.Line line) {
                                return kept.ends(line);
                            }

                            @Override
                            public void keep(final byte[] plan) {
                                throw new PlanStore.Unavailable("The result write was interrupted");
                            }
                        });
        interrupted.open(List.of());
        interrupted.commit(revision -> List.of(CODEC.line(start("one", revision, 1))), List.of());
        interrupted.commit(revision -> List.of(CODEC.line(placed("story-0", revision))), List.of());
        interrupted.commit(
                revision -> List.of(CODEC.line(reached("story-0", revision))), List.of());
        final PlanStore.Line end =
                interrupted
                        .commit(revision -> List.of(CODEC.line(ended("one", revision))), List.of())
                        .getFirst();
        assertThat(interrupted.last())
                .as("the ending stands although its result could not follow")
                .isEqualTo(end.revision());
        assertThat(results.results()).as("no result was kept by the ending").isEmpty();
        final PlanJournal recovered =
                new PlanJournal(store, CODEC, PlanStore.Retention.DEFAULT, clock, kept);
        recovered.open(List.of());
        recovered.open(List.of());
        assertThat(results.results()).as("repeated recovery keeps exactly one result").hasSize(1);
        assertThat(RESULTS.result(results.results().getFirst()).items().getFirst().reached())
                .as("the recovered result retains the first review time")
                .isEqualTo(START.plusSeconds(1800));
    }

    // Harm: a running plan's event that stands in the log is answered as refused while its plan's
    // file cannot follow for a moment, so the caller repeats a change already committed.
    @Test
    void aRunningPlanWhoseFileCannotFollowStillCommitsItsEvent() {
        final MemoryPlanStore memory = new MemoryPlanStore();
        final boolean[] failing = new boolean[1];
        final PlanStore store =
                new PlanStore() {
                    @Override
                    public Opened open() {
                        return memory.open();
                    }

                    @Override
                    public void append(final List<Line> lines) {
                        memory.append(lines);
                    }

                    @Override
                    public void replacePlan(final byte[] plan) {
                        if (failing[0]) {
                            throw new PlanStore.Unavailable("The plan's file cannot be replaced");
                        }
                        memory.replacePlan(plan);
                    }

                    @Override
                    public Page read(final long since, final int most) {
                        return memory.read(since, most);
                    }

                    @Override
                    public long drop(
                            final long taken, final Instant now, final Retention retention) {
                        return memory.drop(taken, now, retention);
                    }
                };
        final MemoryPlanResults results = new MemoryPlanResults(RESULTS::key);
        final PlanJournal journal =
                new PlanJournal(
                        store,
                        CODEC,
                        PlanStore.Retention.DEFAULT,
                        Clock.fixed(START, ZoneOffset.UTC),
                        RESULTS.journal(() -> results));
        journal.open(List.of());
        journal.commit(revision -> List.of(CODEC.line(start("one", revision, 1))), List.of());
        failing[0] = true;

        final PlanStore.Line placed =
                journal.commit(
                                revision -> List.of(CODEC.line(placed("story-0", revision))),
                                List.of())
                        .getFirst();

        assertThat(journal.last()).as("the event stands in the log").isEqualTo(placed.revision());
        failing[0] = false;
        assertThat(CODEC.file(Objects.requireNonNull(journal.plan())).plan().baselines())
                .as("the plan's file takes the event once it can follow")
                .containsKey("story-0");
    }

    // Harm: a damaged results file makes a forced ending answer refused, so the person's end of
    // the plan is reported failed and what follows the ending is skipped.
    @Test
    void anEndingStandsAndIsAnsweredWhenTheResultsFileIsDamaged() throws Exception {
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final WorkRun.Record record = records.open("project", SOURCE, null);
            record.commitPlan("one", revision -> CODEC.line(start("one", revision, 1)));
            final Path damaged;
            try (var files = Files.walk(directory)) {
                damaged =
                        files.filter(path -> path.endsWith("plans"))
                                .findFirst()
                                .orElseThrow()
                                .resolveSibling("plan-results.jsonl");
            }
            Files.writeString(damaged, "broken\n");
            // Owner-only as the planner writes it, so its content alone is what is damaged.
            Files.setPosixFilePermissions(
                    damaged, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            record.commitPlan("one", revision -> CODEC.line(placed("story-0", revision)));
            record.commitPlan("one", revision -> CODEC.line(reached("story-0", revision)));

            record.commitPlan("one", revision -> CODEC.line(ended("one", revision)));

            final Plan plan = CODEC.file(Objects.requireNonNull(record.plan("one").plan())).plan();
            assertThat(plan.ended()).as("the ending stands").isEqualTo(PlanReasons.ENDED_TIME);
            assertThat(Files.readString(damaged))
                    .as("the damaged results are left for a person to see")
                    .isEqualTo("broken\n");
        }
    }

    // Harm: a restart changes the frozen multiplier, first promise, or first review time.
    @Test
    void filedPlansAndResultsRetainTheirMeasurementAndAnswerEachKindsEnds() {
        Plan plan = Objects.requireNonNull(PlanFold.apply(null, start("one", 1, 2)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, placed("story-0", 2)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, reached("story-0", 3)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, placed("story-1", 4)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, ended("one", 5)));
        final Plan read = CODEC.file(CODEC.file(new PlanFile(5, 1, plan))).plan();
        assertThat(read).as("snapshot retains every measurement field").isEqualTo(plan);
        final PlanResult result = Objects.requireNonNull(PlanResult.of(read));
        assertThat(RESULTS.result(RESULTS.bytes(result)))
                .as("result JSON retains the measured spans")
                .isEqualTo(result);
        final var answer = PlanService.answer(read, false, PlanService.Facts.NONE);
        assertThat(answer.calibration().factor())
                .as("the API names the frozen factor")
                .isEqualTo(1);
        assertThat(answer.stories().getFirst().planned())
                .as("the first promise is answered")
                .isEqualTo(START.plusSeconds(7200).toString());
        assertThat(answer.stories().getFirst().reached())
                .as("the review time is answered")
                .isEqualTo(START.plusSeconds(1800).toString());
        assertThat(answer.stories().getFirst().offBy())
                .as("early completion is negative minutes")
                .isEqualTo(-90.0);
        assertThat(answer.stories().get(1).planned())
                .as("unfinished work retains its promise")
                .isEqualTo(START.plusSeconds(7200).toString());
        assertThat(answer.stories().get(1).reached())
                .as("unfinished work has no reached end")
                .isNull();
        assertThat(answer.stories().get(1).offBy())
                .as("unfinished work has no error figure")
                .isNull();
    }

    // Harm: an issue of no story loses its ends when the API maps only stories.
    @Test
    void anIssueOfNoStoryAnswersItsOwnPlannedReachedAndDifference() {
        final PlanEvent start =
                new PlanEvent(
                        1,
                        START,
                        EventKind.PLAN_STARTED,
                        Maker.PLANNER,
                        PlanReasons.RELEASED,
                        null,
                        "one",
                        Map.of(
                                "story",
                                "AA1",
                                "issues",
                                "AA1",
                                "end",
                                START.plusSeconds(14400).toString(),
                                "tokens",
                                "1",
                                PlanFold.ALONE,
                                "true"));
        Plan plan = Objects.requireNonNull(PlanFold.apply(null, start));
        plan = Objects.requireNonNull(PlanFold.apply(plan, placed("AA1", 2)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, reached("AA1", 3)));
        plan = Objects.requireNonNull(PlanFold.apply(plan, ended("one", 4)));
        final var answer =
                PlanService.answer(plan, false, PlanService.Facts.NONE).stories().getFirst();
        assertThat(answer.issue()).as("the issue owns its end figures").isEqualTo("AA1");
        assertThat(answer.planned())
                .as("the issue's first forecast is retained")
                .isEqualTo(START.plusSeconds(7200).toString());
        assertThat(answer.reached())
                .as("the issue's first review is retained")
                .isEqualTo(START.plusSeconds(1800).toString());
        assertThat(answer.offBy()).as("the issue finished ninety minutes early").isEqualTo(-90.0);
    }

    // Harm: a deleted draft supplies misleading results although it did no ordinary work.
    @Test
    void aDeletedDraftKeepsNoResult() {
        final MemoryPlanResults results = new MemoryPlanResults(RESULTS::key);
        final Plan started = Objects.requireNonNull(PlanFold.apply(null, start("one", 1, 1)));
        final Plan deleted =
                Objects.requireNonNull(
                        PlanFold.apply(
                                started,
                                new PlanEvent(
                                        2,
                                        START,
                                        EventKind.PLAN_ENDED,
                                        Maker.PERSON,
                                        PlanReasons.DRAFT_DELETED,
                                        null,
                                        "one",
                                        Map.of())));
        RESULTS.keep(deleted, results);
        assertThat(results.results())
                .as("deleting a draft creates no throughput history")
                .isEmpty();
    }

    // Harm: existing snapshots become unreadable or acquire a made-up measurement.
    @Test
    void aSnapshotWithoutMeasurementFieldsReadsAsUnmeasured() {
        final Plan plan = Objects.requireNonNull(PlanFold.apply(null, start("one", 1, 1)));
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode file = (ObjectNode) json.readTree(CODEC.file(new PlanFile(1, 1, plan)));
        final ObjectNode data = (ObjectNode) file.required("plan");
        data.remove("calibration");
        data.remove(PlanFold.ANALYSIS_OF);
        data.remove("endedAt");
        final Plan read = CODEC.file(json.writeValueAsBytes(file)).plan();
        assertThat(read.calibration())
                .as("old snapshots keep estimates unchanged")
                .isEqualTo(Calibration.NONE);
        assertThat(read.analysisOf()).as("old snapshots are ordinary plans").isNull();
        assertThat(read.baselines().get("story-0").planned())
                .as("a plan bound is never mistaken for a frozen forecast")
                .isNull();
    }

    // Harm: any later fold or restart silently resets a running plan's frozen multiplier.
    @Test
    void aMeasuredStartKeepsItsCalibrationAndAnalysisMarkerThroughLaterChanges() {
        final PlanEvent ordinary = start("one", 1, 1);
        final Map<String, String> change = new java.util.HashMap<>(ordinary.change());
        final Calibration measured = new Calibration(0.25, 3, 2, Calibration.Source.MEASURED);
        measured.write(change);
        change.put(PlanFold.ANALYSIS_OF, "target");
        final List<PlanEvent> events =
                List.of(
                        new PlanEvent(
                                1,
                                START,
                                EventKind.PLAN_STARTED,
                                Maker.PLANNER,
                                PlanReasons.RELEASED,
                                null,
                                "one",
                                change),
                        new PlanEvent(
                                2,
                                START,
                                EventKind.INPUT_CHANGED,
                                Maker.PERSON,
                                PlanReasons.INPUTS_SET,
                                null,
                                "one",
                                Map.of()),
                        new PlanEvent(
                                3,
                                START,
                                EventKind.PLAN_RENAMED,
                                Maker.PERSON,
                                PlanReasons.RENAMED,
                                null,
                                "one",
                                Map.of(PlanFold.NAME, "Round")),
                        placed("story-0", 4));
        final byte[] bytes =
                CODEC.apply(
                        null,
                        events.stream()
                                .map(
                                        event ->
                                                new PlanStore.Line(
                                                        event.revision(), CODEC.line(event)))
                                .toList(),
                        1);
        final Plan plan = CODEC.file(bytes).plan();
        assertThat(plan.calibration())
                .as("inputs, naming, placements and restart keep throughput")
                .isEqualTo(measured);
        assertThat(plan.analysisOf())
                .as("the analysis marker survives all copies")
                .isEqualTo("target");
        final var answer = PlanService.answer(plan, false, PlanService.Facts.NONE).calibration();
        assertThat(answer.source()).as("the API names measured throughput").isEqualTo("MEASURED");
        assertThat(answer.stories()).as("the API names its usable samples").isEqualTo(3);
        assertThat(answer.plans()).as("the API names its distinct plans").isEqualTo(2);
    }

    // Harm: a malformed line is accepted as an empty result or different model.
    @Test
    void malformedResultJsonFailsClosed() {
        final byte[] empty = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThatThrownBy(() -> RESULTS.result(empty))
                .as("missing required result fields are refused")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Starts a plan, brings each story to review a quarter into its planned span, ends it. */
    static void finish(final WorkRun.Record record, final String id, final int stories) {
        record.commitPlan(id, revision -> CODEC.line(start(id, revision, stories)));
        for (int at = 0; at < stories; at++) {
            final String story = "story-" + at;
            record.commitPlan(id, revision -> CODEC.line(placed(story, revision)));
            record.commitPlan(id, revision -> CODEC.line(reached(story, revision)));
        }
        record.commitPlan(id, revision -> CODEC.line(ended(id, revision)));
    }

    private static PlanEvent start(final String id, final long revision, final int stories) {
        final List<org.fuin.porelo.planner.core.plan.Scope.Entry> entries =
                java.util.stream.IntStream.range(0, stories)
                        .mapToObj(
                                index ->
                                        new org.fuin.porelo.planner.core.plan.Scope.Entry(
                                                "issue-" + index, "story-" + index))
                        .toList();
        return new PlanEvent(
                revision,
                START,
                EventKind.PLAN_STARTED,
                Maker.PLANNER,
                PlanReasons.RELEASED,
                null,
                id,
                Map.of(
                        "end",
                        START.plusSeconds(14400).toString(),
                        "tokens",
                        "1",
                        PlanFold.SCOPE,
                        PlanFold.scope(new org.fuin.porelo.planner.core.plan.Scope(entries))));
    }

    private static PlanEvent placed(final String story, final long revision) {
        return new PlanEvent(
                revision,
                START,
                EventKind.PLACED,
                Maker.PLANNER,
                PlanReasons.ENDS_MOVED,
                null,
                story,
                Map.of(
                        PlanFold.END_BY_ESTIMATES,
                        START.plusSeconds(7200).toString(),
                        PlanFold.ESTIMATED_MINUTES,
                        "120"));
    }

    private static PlanEvent reached(final String story, final long revision) {
        return new PlanEvent(
                revision,
                START.plusSeconds(1800),
                EventKind.REVIEW_REACHED,
                Maker.PLANNER,
                PlanReasons.REVIEW_REACHED,
                null,
                story,
                Map.of());
    }

    private static PlanEvent ended(final String id, final long revision) {
        return new PlanEvent(
                revision,
                START.plusSeconds(3600),
                EventKind.PLAN_ENDED,
                Maker.PLANNER,
                PlanReasons.ENDED_TIME,
                null,
                id,
                Map.of());
    }
}
