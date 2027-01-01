package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RunlessTasksTest {

    private static final Instant NOON = Instant.parse("2026-01-01T12:00:00Z");

    private static final TaskProtection WEAKER =
            new TaskProtection(true, "gvisor", List.of("gate"));

    private static final TaskProtection WHOLE = new TaskProtection(false, "standard", List.of());

    private static final Role ROLE =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    @Test
    void aDeputyNeverTakesTheProtectionOfTheOneBefore() {
        // Harm: a deputy without a gate reads as protected, as the one before it was, where its own
        // record is missing and the time of the one before is no longer kept.
        final PlanDeputy second =
                PlanDeputy.NONE
                        .ordered(new PlanDeputy.Current("deputy.plan-a.2", ROLE, NOON))
                        .running("box-2", NOON);
        final Snapshot work = new Snapshot(0, Map.of()).withDeputies(Map.of("plan-a", second));
        final RunlessTasks tasks = new RunlessTasks();
        tasks.from(project -> RunlessTasks.deputies(work));
        final TaskRecord before =
                record("box-1", NOON.minusSeconds(600), WHOLE).withCallerKey("deputy.plan-a.1");

        tasks.read("project", List.of(before), tasks.due("project"));
        assertThat(tasks.deputy("project", "plan-a", NOON)).isEqualTo(TaskProtection.UNKNOWN);

        final TaskRecord own =
                record("box-2", NOON.minusSeconds(5), WEAKER).withCallerKey("deputy.plan-a.2");
        assertThat(tasks.read("project", List.of(before, own), tasks.due("project"))).isTrue();
        assertThat(tasks.deputy("project", "plan-a", NOON)).isEqualTo(WEAKER);
        assertThat(tasks.deputy("other", "plan-a", NOON))
                .as("another project's")
                .isEqualTo(TaskProtection.UNKNOWN);
    }

    @Test
    void aTaskAtWorkIsReadEachTimeAndAnEndedOneOnce() {
        // Harm: an agent that goes on without its gate after a restart of the machine stays shown
        // as protected; or every minute reads Porelo's records of weeks for tasks long ended.
        final List<RunlessTasks.Asked> named = new ArrayList<>();
        final RunlessTasks tasks = new RunlessTasks();
        tasks.from(project -> named);
        named.add(asked("a", NOON.minusSeconds(60), true));
        tasks.read("project", List.of(record("a", NOON, WHOLE)), tasks.due("project"));

        assertThat(tasks.read("project", List.of(record("a", NOON, WEAKER)), tasks.due("project")))
                .isTrue();
        assertThat(tasks.deputy("project", "a", NOON)).isEqualTo(WEAKER);
        tasks.read(
                "project",
                List.of(record("a", NOON, TaskProtection.UNKNOWN)),
                tasks.due("project"));
        assertThat(tasks.deputy("project", "a", NOON))
                .as("its record no longer says it")
                .isEqualTo(TaskProtection.UNKNOWN);

        named.set(0, asked("a", NOON.minusSeconds(60), false));
        tasks.read("project", List.of(record("a", NOON, WEAKER)), tasks.due("project"));
        assertThat(tasks.due("project")).as("read once after its end").isEmpty();
        assertThat(tasks.deputy("project", "a", NOON)).isEqualTo(WEAKER);
    }

    @Test
    void aLookBackHoldsUpNoTaskAtWorkAndOneThatFailsIsNotMadeAtEveryRead() throws Exception {
        // Harm: a long history Porelo cannot answer in time hides the protection of what runs now,
        // or is asked for again every minute.
        final RunlessTasks tasks = new RunlessTasks();
        tasks.from(
                project ->
                        List.of(
                                asked("old", NOON.minus(Duration.ofDays(30)), false),
                                asked("new", NOON, true)));
        final AtomicInteger back = new AtomicInteger();
        final AtomicInteger live = new AtomicInteger();
        final CountDownLatch waits = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);
        final List<String> told = new CopyOnWriteArrayList<>();
        final TaskRecords records =
                (project, from) -> {
                    if (from.isBefore(NOON)) {
                        back.incrementAndGet();
                        try {
                            waits.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            throw new AssertionError(e);
                        }
                        failed.countDown();
                        throw new TaskRecords.Unanswered("too long");
                    }
                    return List.of(
                            record(
                                    "new",
                                    NOON.plusSeconds(30),
                                    live.incrementAndGet() == 1 ? WHOLE : WEAKER));
                };
        final PlaceWatch watch =
                new PlaceWatch(
                        project -> {
                            throw new AssertionError("no place is read here");
                        },
                        records,
                        (project, place, task) -> {
                            throw new AssertionError("no review is read here");
                        },
                        told::add,
                        new TaskHelds(),
                        scheduler,
                        Duration.ofMinutes(1));
        watch.runless(tasks);

        watch.readRunless("project");
        watch.readRunless("project");

        assertThat(tasks.deputy("project", "new", NOON))
                .as("read anew while the look back waits")
                .isEqualTo(WEAKER);
        assertThat(told).as("the windows are told of both").hasSize(2);
        assertThat(failed.getCount()).as("the look back still waits").isEqualTo(1);
        waits.countDown();
        assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue();
        watch.readRunless("project");
        assertThat(back).as("one look back").hasValue(1);
        assertThat(tasks.deputy("project", "old", NOON)).isEqualTo(TaskProtection.UNKNOWN);
    }

    private static RunlessTasks.Asked asked(
            final String task, final Instant after, final boolean atWork) {
        return new RunlessTasks.Asked(
                "deputy " + task + " " + NOON, after, atWork, record -> record.task().equals(task));
    }

    private static TaskRecord record(
            final String task, final Instant started, final TaskProtection protection) {
        return new TaskRecord(
                        task,
                        task,
                        "project",
                        "alpha",
                        List.of(),
                        started,
                        null,
                        null,
                        List.of(),
                        Role.Workspace.OWN,
                        null,
                        (@Nullable Integer) null)
                .withProtection(protection);
    }
}
