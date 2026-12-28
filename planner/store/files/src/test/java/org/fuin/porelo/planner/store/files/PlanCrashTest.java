package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Stops the commit of plan events after every single step, on a disk that keeps only what was
 * forced, starts again and checks that every committed event is in the plan once.
 */
class PlanCrashTest {

    /** The work record's file, replaced whole as the planner's record is. */
    private static final String RECORD = "work.json";

    /** Small segments, so the scenario closes and drops some. */
    private static final int SEGMENT = 200;

    private static final PlanStore.Retention RETENTION =
            new PlanStore.Retention(Duration.ofDays(7), 3, 1_000_000);

    // Prevents a crash at any step from losing or doubling an event of a committed change, of a
    // run (committed by the work record) or of the plan alone (committed by its forced line).
    @Test
    void keepsEveryCommittedEventOnceWhateverStepACrashStops() {
        final List<String> failures = failures(Set.of());
        assertThat(failures).as("each crash point and what it broke").isEmpty();
    }

    // Prevents a force from being dropped as needless: without any one of them some crash loses or
    // doubles a committed event, or leaves the plan unopenable.
    @Test
    void needsEveryForceItTakes() {
        final CrashDisk counting = new CrashDisk();
        new Scenario(counting).run();
        final Set<String> kinds = new TreeSet<>(counting.forceKinds());
        assertThat(kinds)
                .as("the kinds of force the commit takes")
                .containsExactlyInAnyOrder(
                        "force events",
                        "directory after append events",
                        "force new plan.json",
                        "force new work.json",
                        "directory after replace work.json",
                        "directory after replace plan.json");
        final Map<String, Integer> broken = new LinkedHashMap<>();
        // A new segment's name is proven by its own test: the plan's file follows it in every
        // commit.
        kinds.remove("directory after append events");
        // The plan's name before a drop is proven by its own test: here the plan never lags.
        kinds.remove("directory after replace plan.json");
        for (final String kind : kinds) {
            broken.put(kind, failures(Set.of(kind)).size());
        }
        assertThat(broken)
                .as("crash points that break with one kind of force left out")
                .allSatisfy((kind, count) -> assertThat(count).as(kind).isPositive());
    }

    // Prevents an event answered as appended from being lost with its segment's name.
    @Test
    void keepsAnAppendedEventInANewSegmentThroughACrash() {
        assertThat(lastAfterCrash(Set.of()))
                .as("the event of the new segment after a crash")
                .isEqualTo(6L);
        assertThat(lastAfterCrash(Set.of("directory after append events")))
                .as("without forcing the new segment's name the event is gone")
                .isEqualTo(5L);
    }

    // Prevents a plan that caught up late from being left behind its log by a crash that kept a
    // dropped segment's delete and lost the plan's new name.
    @Test
    void keepsThePlanWithinItsLogWhenACrashKeepsADropAndLosesThePlansName() {
        assertThat(openAfterLateDrop(Set.of()))
                .as("the plan and its log open after the crash")
                .isTrue();
        assertThat(openAfterLateDrop(Set.of("directory after replace plan.json")))
                .as("without forcing the plan's name before the drop the log starts above it")
                .isFalse();
    }

    private static boolean openAfterLateDrop(final Set<String> skipped) {
        final CrashDisk disk = new CrashDisk();
        skipped.forEach(disk::skip);
        final FilePlanStore store = new FilePlanStore(disk, SEGMENT);
        store.open();
        store.replacePlan(taken(0));
        final List<PlanStore.Line> lines = new ArrayList<>();
        for (long revision = 1; revision <= 12; revision++) {
            lines.add(
                    new PlanStore.Line(
                            revision,
                            "{\"revision\":" + revision + ",\"pad\":\"" + "x".repeat(40) + "\"}"));
        }
        for (final PlanStore.Line line : lines) {
            store.append(List.of(line));
        }
        // The plan caught up only now, far behind the log, and drops what it took.
        store.replacePlan(taken(12));
        store.drop(12, java.time.Instant.now(), new PlanStore.Retention(Duration.ofNanos(1), 1, 1));
        disk.crash(false, true);
        final PlanStore.Opened opened = new FilePlanStore(disk, SEGMENT).open();
        final long taken =
                opened.plan() == null
                        ? 0
                        : Long.parseLong(
                                new String(opened.plan(), java.nio.charset.StandardCharsets.UTF_8));
        return opened.oldest() <= taken + 1;
    }

    private static byte[] taken(final long revision) {
        return String.valueOf(revision).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static long lastAfterCrash(final Set<String> skipped) {
        final CrashDisk disk = new CrashDisk();
        final FilePlanStore store = new FilePlanStore(disk, SEGMENT);
        store.open();
        final List<PlanStore.Line> first = new ArrayList<>();
        for (long revision = 1; revision <= 5; revision++) {
            first.add(
                    new PlanStore.Line(
                            revision,
                            "{\"revision\":" + revision + ",\"pad\":\"" + "x".repeat(40) + "\"}"));
        }
        store.append(first);
        disk.crash(false);
        skipped.forEach(disk::skip);
        final FilePlanStore again = new FilePlanStore(disk, SEGMENT);
        again.open();
        again.append(List.of(new PlanStore.Line(6, "{\"revision\":6,\"marker\":1}")));
        disk.crash(false);
        return new FilePlanStore(disk, SEGMENT).open().last();
    }

    // Prevents a full disk from leaving a half line that hides later events, or from losing a
    // change of a run that the work record still carries.
    @Test
    void keepsAPendingEventThroughAFullDiskAndAppendsItLater() {
        final CrashDisk disk = new CrashDisk();
        final Scenario scenario = new Scenario(disk);
        scenario.start();
        scenario.runChange(2);
        disk.full(true);
        final long pendingRevision = scenario.journal.last() + 1;
        try {
            scenario.runChange(1);
        } catch (final PlanStore.Unavailable expected) {
            // The run's change is committed by the record; its append waits.
        }
        disk.full(false);
        scenario.runChange(1);
        scenario.restart();

        assertThat(revisions(scenario.journal.plan()))
                .as("the plan holds every event once, the one held back by the full disk too")
                .containsExactly(1L, 2L, pendingRevision, pendingRevision + 1);
    }

    /** Runs the scenario stopped before each step, each crash kept whole or torn. */
    private static List<String> failures(final Set<String> skipped) {
        final CrashDisk counting = new CrashDisk();
        skipped.forEach(counting::skip);
        new Scenario(counting).run();
        final int steps = counting.steps();
        final List<String> failures = new ArrayList<>();
        for (int at = 1; at <= steps + 1; at++) {
            for (int mode = 0; mode < 4; mode++) {
                final String failure = crashedAt(at, mode, skipped);
                if (failure != null) {
                    failures.add("step " + at + " mode " + mode + ": " + failure);
                }
            }
        }
        return failures;
    }

    private static @Nullable String crashedAt(
            final int at, final int mode, final Set<String> skipped) {
        final CrashDisk disk = new CrashDisk();
        skipped.forEach(disk::skip);
        final Scenario scenario = new Scenario(disk);
        disk.crashAt(at);
        try {
            scenario.run();
        } catch (final CrashDisk.Crash crashed) {
            // Where the process stopped.
        }
        if (mode == 3) {
            disk.processCrash();
        } else {
            disk.crash(mode == 1, mode == 2);
        }
        try {
            // A second crash right after the restart loses what the restart did not force.
            new Scenario(disk).start();
            disk.crash(false);
            final Scenario after = new Scenario(disk);
            after.start();
            after.planChange();
            return after.check(scenario.committed);
        } catch (final RuntimeException refused) {
            return "the restart failed: " + refused;
        }
    }

    /** A planner over the disk: its work record, the plan's store and the journal. */
    private static final class Scenario {
        final CrashDisk disk;
        final Map<Long, String> attempted = new LinkedHashMap<>();
        final Set<Long> committed = new TreeSet<>();
        List<PlanStore.Line> pending = List.of();
        PlanJournal journal;
        private int counter;

        Scenario(final CrashDisk disk) {
            this.disk = disk;
        }

        void run() {
            start();
            runChange(2);
            planChange();
            runChange(1);
            disk.advance(Duration.ofDays(8));
            planChange();
            runChange(3);
            planChange();
            planChange();
            planChange();
            planChange();
            planChange();
            planChange();
        }

        void start() {
            journal =
                    new PlanJournal(
                            new FilePlanStore(disk, SEGMENT),
                            new ListApplier(),
                            RETENTION,
                            Clock.fixed(Instant.parse("2026-01-10T00:00:00Z"), ZoneOffset.UTC));
            pending = readRecord();
            journal.open(pending);
            if (!pending.isEmpty()) {
                writeRecord(journal.stillPending(pending));
            }
        }

        void restart() {
            start();
        }

        /** A change of a run: committed once the record carrying its events is in place. */
        void runChange(final int events) {
            final List<PlanStore.Line> carried = new ArrayList<>(pending);
            for (int i = 0; i < events; i++) {
                carried.add(line(0));
            }
            final List<PlanStore.Line> numbered = journal.number(carried);
            numbered.forEach(line -> attempted.put(line.revision(), line.line()));
            writeRecord(numbered);
            numbered.forEach(line -> committed.add(line.revision()));
            pending = numbered;
            journal.committed(numbered);
            pending = journal.stillPending(numbered);
            writeRecord(pending);
        }

        /** A change of the plan alone: committed once its line is forced. */
        void planChange() {
            final int marker = ++counter;
            final PlanStore.Line line =
                    journal.commit(
                                    revision ->
                                            List.of(
                                                    "{\"revision\":"
                                                            + revision
                                                            + ",\"marker\":\"change "
                                                            + marker
                                                            + "\"}"),
                                    pending)
                            .getFirst();
            attempted.put(line.revision(), line.line());
            committed.add(line.revision());
            pending = journal.stillPending(pending);
        }

        private PlanStore.Line line(final long revision) {
            return new PlanStore.Line(
                    revision,
                    "{\"revision\":" + revision + ",\"marker\":\"change " + (++counter) + "\"}");
        }

        private void writeRecord(final List<PlanStore.Line> lines) {
            final StringBuilder text = new StringBuilder();
            lines.forEach(line -> text.append(line.line()).append('\n'));
            try {
                disk.replace(RECORD, text.toString().getBytes(StandardCharsets.UTF_8));
                disk.forceDirectory();
            } catch (final java.io.IOException failed) {
                throw new IllegalStateException(failed);
            }
        }

        private List<PlanStore.Line> readRecord() {
            final byte[] bytes = disk.contents(RECORD);
            if (bytes == null) {
                return List.of();
            }
            final List<PlanStore.Line> lines = new ArrayList<>();
            for (final String text : new String(bytes, StandardCharsets.UTF_8).split("\n")) {
                if (!text.isEmpty()) {
                    final String number =
                            text.substring("{\"revision\":".length(), text.indexOf(','));
                    lines.add(new PlanStore.Line(Long.parseLong(number), text));
                }
            }
            return lines;
        }

        /** What is wrong with the plan after a restart, or null. */
        @Nullable String check(final Set<Long> committedBefore) {
            final List<Long> held = revisions(journal.plan());
            if (!held.containsAll(committedBefore)) {
                final Set<Long> lost = new TreeSet<>(committedBefore);
                lost.removeAll(held);
                return "lost " + lost + " of the plan " + held;
            }
            for (int i = 0; i < held.size(); i++) {
                if (held.get(i) != i + 1L) {
                    return "the plan's revisions are not 1.." + held.size() + ": " + held;
                }
            }
            return null;
        }
    }

    /** A plan that is the list of revisions it has taken, so a doubled or lost one shows. */
    private static final class ListApplier implements PlanJournal.Applier {

        @Override
        public long taken(final byte @Nullable [] plan) {
            final List<Long> held = revisions(plan);
            return held.isEmpty() ? 0 : held.get(held.size() - 1);
        }

        @Override
        public byte[] apply(
                final byte @Nullable [] plan,
                final List<PlanStore.Line> events,
                final long oldest) {
            final StringBuilder text =
                    new StringBuilder(plan == null ? "" : new String(plan, StandardCharsets.UTF_8));
            for (final PlanStore.Line event : events) {
                text.append(event.revision()).append(',');
            }
            return text.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    /** The applier of a planner that writes the plan's file in a new form, marked by its start. */
    private static final class NewFormApplier implements PlanJournal.Applier {

        private static final String NEW = "new:";
        private final ListApplier list = new ListApplier();

        private static byte[] old(final byte[] plan) {
            final String text = new String(plan, StandardCharsets.UTF_8);
            return (text.startsWith(NEW) ? text.substring(NEW.length()) : text)
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public long taken(final byte @Nullable [] plan) {
            return list.taken(plan == null ? null : old(plan));
        }

        @Override
        public byte[] apply(
                final byte @Nullable [] plan,
                final List<PlanStore.Line> events,
                final long oldest) {
            final byte[] applied = list.apply(plan == null ? null : old(plan), events, oldest);
            return (NEW + new String(applied, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public byte[] current(final byte[] plan) {
            return new String(plan, StandardCharsets.UTF_8).startsWith(NEW)
                    ? plan
                    : apply(plan, List.of(), 1);
        }
    }

    private static CrashDisk ofOldForm() {
        final CrashDisk disk = new CrashDisk();
        final PlanJournal before =
                new PlanJournal(
                        new FilePlanStore(disk, SEGMENT),
                        new ListApplier(),
                        PlanStore.Retention.DEFAULT,
                        Clock.systemUTC());
        before.open(List.of());
        before.commit(revision -> List.of("{\"revision\":" + revision + ",\"a\":1}"), List.of());
        // It has stood on the disk since long before the update.
        disk.plant("plan.json", java.util.Objects.requireNonNull(disk.contents("plan.json")));
        disk.crashAt(Integer.MAX_VALUE);
        return disk;
    }

    private static PlanJournal ofNewForm(final CrashDisk disk) {
        return new PlanJournal(
                new FilePlanStore(disk, SEGMENT),
                new NewFormApplier(),
                PlanStore.Retention.DEFAULT,
                Clock.systemUTC());
    }

    private static @Nullable String planFile(final CrashDisk disk) {
        final byte[] bytes = disk.contents("plan.json");
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    // Harm: a stop while a plan is brought to a new form leaves no file the next start can read.
    @Test
    void aPlanOfAnOlderFormStandsInTheNewOneAtOnceWhateverStepACrashStops() {
        final CrashDisk whole = ofOldForm();
        ofNewForm(whole).open(List.of());
        assertThat(planFile(whole)).as("the file once it is opened").isEqualTo("new:1,");
        final int steps = whole.steps();
        assertThat(steps).as("the steps of an open that writes").isPositive();

        for (int at = 1; at <= steps; at++) {
            final CrashDisk disk = ofOldForm();
            disk.crashAt(at);
            final PlanJournal stopped = ofNewForm(disk);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> stopped.open(List.of()))
                    .as("stopped before step " + at)
                    .isInstanceOf(CrashDisk.Crash.class);
            disk.crash(true);
            assertThat(planFile(disk)).as("whole after step " + at).isIn("1,", "new:1,");

            final PlanJournal next = ofNewForm(disk);
            next.open(List.of());

            assertThat(revisions(NewFormApplier.old(next.plan())))
                    .as("the plan at the next start, stopped before step " + at)
                    .containsExactly(1L);
            assertThat(planFile(disk)).as("its file then").isEqualTo("new:1,");
        }
    }

    // Harm: a full disk at the update takes a plan away that can be read.
    @Test
    void aPlanWhoseNewFormCannotBeWrittenIsReadFromMemoryAndWrittenWithItsNextChange() {
        final CrashDisk disk = ofOldForm();
        final PlanStore files = new FilePlanStore(disk, SEGMENT);
        final java.util.concurrent.atomic.AtomicBoolean full =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final PlanStore store =
                (PlanStore)
                        java.lang.reflect.Proxy.newProxyInstance(
                                PlanStore.class.getClassLoader(),
                                new Class<?>[] {PlanStore.class},
                                (self, method, arguments) -> {
                                    if (full.get() && method.getName().equals("replacePlan")) {
                                        throw new PlanStore.Unavailable("No space left on device");
                                    }
                                    return method.invoke(files, arguments);
                                });
        final PlanJournal journal =
                new PlanJournal(
                        store,
                        new NewFormApplier(),
                        PlanStore.Retention.DEFAULT,
                        Clock.systemUTC());

        journal.open(List.of());

        assertThat(new String(journal.plan(), StandardCharsets.UTF_8))
                .as("read from memory")
                .isEqualTo("new:1,");
        assertThat(planFile(disk)).as("the older file stays").isEqualTo("1,");

        full.set(false);
        journal.commit(revision -> List.of("{\"revision\":" + revision + ",\"a\":1}"), List.of());

        assertThat(planFile(disk)).as("written with the next change").isEqualTo("new:1,2,");
    }

    private static List<Long> revisions(final byte @Nullable [] plan) {
        final List<Long> held = new ArrayList<>();
        if (plan != null) {
            for (final String part : new String(plan, StandardCharsets.UTF_8).split(",")) {
                if (!part.isEmpty()) {
                    held.add(Long.parseLong(part));
                }
            }
        }
        return held;
    }
}
