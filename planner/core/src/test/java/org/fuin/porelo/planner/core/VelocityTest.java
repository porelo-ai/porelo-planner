package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecord.Call;
import org.fuin.porelo.planner.core.TaskRecord.End;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The velocity read from Porelo's records of the tasks that worked a repository's issues. */
class VelocityTest {

    private static final Instant T0 = Instant.parse("2026-11-10T08:00:00Z");

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Implementing", "Review", "Finished", "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), "Review");

    private final List<Issue> issues = new ArrayList<>();

    // An estimate given from a whole task's time must be that time, not less or more.
    @Test
    void aTwoHourTaskOnAFinishedIssueGivesItsHundredAndTwentyMinutes() {
        issue("EX1", "own", "M", "Finished");

        assertThat(velocity(List.of(task("t1", "EX1", 0, 120, List.of())), "own", "M"))
                .as("the task's two hours")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(120.0, within(1e-9)));
    }

    // Harm: the work in a repository Porelo calls otherwise than the board gives no estimate there.
    @Test
    void aTaskCountsForItsIssuesRepositoryWhateverPorelosRecordCallsIt() {
        issue("EX1", "porelo", "M", "Finished");
        final TaskRecord recorded =
                new TaskRecord(
                        "t1",
                        "t1",
                        "porelo",
                        "core",
                        List.of("EX1"),
                        T0,
                        T0.plusSeconds(3600),
                        End.DONE,
                        List.of());

        assertThat(velocity(List.of(recorded), "porelo", "M"))
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(60.0, within(1e-9)));
    }

    // Two issues worked by one task must each be given their own sub-agent's time, not half each.
    @Test
    void theCallsOfTwoIssuesGiveEachItsSpanAndAnEvenShareOfTheRest() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "S", "Finished");
        final TaskRecord task =
                task("t1", null, 0, 100, List.of(call("EX1", 10, 60), call("EX2", 60, 90)));

        assertThat(velocity(List.of(task), "own", "M"))
                .as("EX1's 50 minutes and half of the 20 outside every sub-agent")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(60.0, within(1e-9)));
        assertThat(velocity(List.of(task), "own", "S"))
                .as("EX2's 30 minutes and the other half")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(40.0, within(1e-9)));
    }

    // Idle time between an issue's sub-agent runs must not be counted to that issue alone.
    @Test
    void anIssuesCallsWithAGapBetweenThemCountOnlyTheCalls() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "M", "Review");
        final TaskRecord task =
                task(
                        "t1",
                        null,
                        0,
                        100,
                        List.of(call("EX1", 0, 10), call("EX2", 10, 90), call("EX1", 90, 100)));

        assertThat(velocity(List.of(task), "own", "M"))
                .as("EX1's two calls of ten minutes, nothing of EX2's eighty between them")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(20.0, within(1e-9)));
    }

    // Parallel sub-agents must not make a task give more minutes than it lasted.
    @Test
    void twoSubAgentsInParallelOverAWholeTaskShareItsTime() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "M", "Finished");
        final TaskRecord task =
                task("t1", null, 0, 120, List.of(call("EX1", 0, 120), call("EX2", 0, 120)));

        assertThat(velocity(List.of(task), "own", "M"))
                .as("each issue half of the task's 120 minutes")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(60.0, within(1e-9)));
    }

    // A call Porelo timed outside its task must not add time the task never had.
    @Test
    void aCallOutsideItsTaskIsCutToTheTask() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "S", "Finished");
        final TaskRecord task =
                task("t1", null, 10, 40, List.of(call("EX1", 0, 20), call("EX2", 20, 30)));

        assertThat(velocity(List.of(task), "own", "M"))
                .as("EX1's ten minutes inside the task and half of the ten outside every call")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(15.0, within(1e-9)));
    }

    // A call without an end must not count its issue any time, nor end the task's count.
    @Test
    void aCallWithoutAnEndGivesItsIssueOnlyItsShare() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "S", "Finished");
        final TaskRecord task =
                task(
                        "t1",
                        null,
                        0,
                        60,
                        List.of(
                                call("EX1", 0, 40),
                                new Call("EX2", T0.plusSeconds(40 * 60), null)));

        assertThat(velocity(List.of(task), "own", "M"))
                .as("EX1's 40 minutes and half of the 20 outside its call")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(50.0, within(1e-9)));
        assertThat(velocity(List.of(task), "own", "S"))
                .as("EX2's half of the 20 minutes alone")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(10.0, within(1e-9)));
    }

    // A task whose issue nobody can say must not be counted to some issue.
    @Test
    void aTaskWithNoWorkAndNoCallsIssueGivesNothing() {
        issue("EX1", "own", "M", "Finished");

        assertThat(
                        velocity(
                                List.of(task("t1", null, 0, 60, List.of(call(null, 0, 60)))),
                                "own",
                                "M"))
                .as("no sample")
                .isEmpty();
    }

    // Work that is not finished, rejected, another repository's or another size's must not move
    // an estimate.
    @Test
    void onlyAFinishedIssueOfTheRepositoryAndSizeGivesASample() {
        issue("EX1", "own", "M", "Review");
        issue("EX2", "own", "M", "Rejected");
        issue("EX3", "other", "M", "Finished");
        issue("EX4", "own", "S", "Finished");
        final List<TaskRecord> records =
                List.of(
                        task("t1", "EX1", 0, 10, List.of()),
                        task("t2", "EX2", 0, 10, List.of()),
                        task("t3", "EX3", 0, 10, List.of()),
                        task("t4", "EX4", 0, 10, List.of()));

        assertThat(velocity(records, "own", "M")).as("no sample").isEmpty();
    }

    // A task with no time between its start and end measured nothing, and a zero would pull every
    // estimate down.
    @Test
    void anIssueThatTookNoTimeGivesNoSample() {
        issue("EX1", "own", "M", "Finished");

        assertThat(velocity(List.of(task("t1", "EX1", 5, 5, List.of())), "own", "M"))
                .as("no sample")
                .isEmpty();
    }

    // A task still running has no time yet; counting part of it would understate the issue.
    @Test
    void aRunningTaskGivesNothing() {
        issue("EX1", "own", "M", "Finished");
        final TaskRecord running =
                new TaskRecord(
                        "t1", "t1", "example", "own", List.of("EX1"), T0, null, null, List.of());

        assertThat(velocity(List.of(running), "own", "M")).as("no sample").isEmpty();
    }

    // An issue worked in two tasks, a failed first attempt among them, cost both.
    @Test
    void twoTasksOnOneIssueAddUpHoweverTheFirstEnded() {
        issue("EX1", "own", "M", "Finished");
        final List<TaskRecord> records =
                List.of(
                        new TaskRecord(
                                "t1",
                                "t1",
                                "example",
                                "own",
                                List.of("EX1"),
                                T0,
                                T0.plusSeconds(30 * 60),
                                End.FAILED,
                                List.of()),
                        task("t2", "EX1", 60, 100, List.of()));

        assertThat(velocity(records, "own", "M"))
                .as("30 and 40 minutes")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(70.0, within(1e-9)));
    }

    // A task started for two issues counted for one of them alone gives it the other's minutes.
    @Test
    void aTaskStartedForTwoIssuesSharesItsMinutesBetweenThem() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "M", "Finished");
        final List<TaskRecord> records =
                List.of(
                        new TaskRecord(
                                "t1",
                                "t1",
                                "example",
                                "own",
                                List.of("EX1", "EX2"),
                                T0,
                                T0.plusSeconds(40 * 60),
                                End.DONE,
                                List.of()));

        assertThat(velocity(records, "own", "M"))
                .as("20 minutes each")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(20.0, within(1e-9)));
    }

    // One task given twice must not be counted twice.
    @Test
    void aTaskRecordedTwiceIsRefused() {
        issue("EX1", "own", "M", "Finished");
        final TaskRecord task = task("t1", "EX1", 0, 10, List.of());

        assertThatThrownBy(() -> velocity(List.of(task, task), "own", "M"))
                .as("refused, naming the task")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("t1");
    }

    // A task name run again must not make the whole durations query fail.
    @Test
    void recordsOfOneTaskNameWithDifferentStartsAreEachCounted() {
        issue("EX1", "own", "M", "Finished");

        assertThat(
                        velocity(
                                List.of(
                                        task("t1", "EX1", 0, 10, List.of()),
                                        task("t1", "EX1", 20, 50, List.of())),
                                "own",
                                "M"))
                .as("the two runs add up")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(40.0, within(1e-9)));
    }

    // The median, not the mean, so one runaway task does not move every estimate.
    @Test
    void theMedianOfAnEvenNumberOfSamplesIsTheMeanOfTheMiddleTwo() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "M", "Finished");
        issue("EX3", "own", "M", "Finished");
        issue("EX4", "own", "M", "Finished");
        final List<TaskRecord> records =
                List.of(
                        task("t1", "EX1", 0, 10, List.of()),
                        task("t2", "EX2", 0, 20, List.of()),
                        task("t3", "EX3", 0, 40, List.of()),
                        task("t4", "EX4", 0, 900, List.of()));

        assertThat(velocity(records, "own", "M"))
                .as("between 20 and 40")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(30.0, within(1e-9)));
    }

    private void issue(
            final String id, final String repository, final String size, final String state) {
        issues.add(new Issue(id, repository, id, state, size, List.of(), null, null, ""));
    }

    private java.util.Optional<Double> velocity(
            final List<TaskRecord> records, final String repository, final String size) {
        final Board board =
                new Board(
                        new Revision("r1"),
                        WORKFLOW,
                        List.of(),
                        issues,
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("own", "other", "porelo")));
        return java.util.Optional.ofNullable(
                        Velocity.samples(records, board)
                                .getOrDefault(repository, Map.of())
                                .get(size))
                .map(Velocity::median);
    }

    /** A task that ran from one minute to another after {@link #T0} and finished. */
    private static TaskRecord task(
            final String id,
            final @Nullable String issue,
            final int from,
            final int to,
            final List<Call> calls) {
        return new TaskRecord(
                id,
                id,
                "example",
                "own",
                issue == null ? List.of() : List.of(issue),
                T0.plusSeconds(from * 60L),
                T0.plusSeconds(to * 60L),
                End.DONE,
                calls);
    }

    private static Call call(final @Nullable String issue, final int from, final int to) {
        return new Call(issue, T0.plusSeconds(from * 60L), T0.plusSeconds(to * 60L));
    }

    // Harm: the time figures of a project change, or vanish, because its tracker names its issues
    // in
    // another form, or because a task's record holds the name a commit uses instead of the id.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "EX1, EX1, EX2, EX2",
        "own#1, Example-Org/own#1, own#2, example-org/own#2",
        "NOMBA-99, NOMBA-99, NOMBA-502, NOMBA-502"
    })
    void aTrackersOwnNamesGiveTheSameFigures(
            final String one, final String recorded, final String gone, final String goneRecorded) {
        final Issue held = new Issue(one, "own", one, "Finished", "M", List.of(), null, null, "");
        issues.add(
                held.withNames(
                        new org.fuin.porelo.planner.store.ItemNames(
                                one, one, one.contains("#") ? "example-org/" + one : one)));

        assertThat(velocity(List.of(task("t1", recorded, 0, 120, List.of())), "own", "M"))
                .as("one issue: the task's two hours")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(120.0, within(1e-9)));
        assertThat(
                        velocity(
                                List.of(
                                        task(
                                                "t1",
                                                null,
                                                0,
                                                100,
                                                List.of(
                                                        call(recorded, 10, 60),
                                                        call(goneRecorded, 60, 90)))),
                                "own",
                                "M"))
                .as("its sub-agent's 50 minutes and half of the 20 outside every sub-agent")
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(60.0, within(1e-9)));
        final TaskRecord both =
                new TaskRecord(
                        "t1",
                        "t1",
                        "example",
                        "own",
                        List.of(recorded, goneRecorded),
                        T0,
                        T0.plusSeconds(3600),
                        End.DONE,
                        List.of());
        assertThat(velocity(List.of(both), "own", "M"))
                .as("two issues, %s no longer on the board: half of the hour", gone)
                .hasValueSatisfying(minutes -> assertThat(minutes).isCloseTo(30.0, within(1e-9)));
    }

    // A p80 from the wrong rank would promise a size sooner than most issues of it were done.
    @Test
    void theEightiethPercentileIsTheNearestRankAndTheMedianIsUnchanged() {
        assertThat(Velocity.p80(List.of(5.0))).isEqualTo(5.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0))).isEqualTo(4.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0, 5.0))).isEqualTo(4.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0)))
                .isEqualTo(8.0);
        assertThat(Velocity.median(List.of(1.0, 2.0, 3.0, 4.0))).isEqualTo(2.5);
    }

    // The grouped samples must be the ones median reads, each list sorted.
    @Test
    void theGroupedSamplesAreTheMediansSamplesSorted() {
        issue("EX1", "own", "M", "Finished");
        issue("EX2", "own", "M", "Finished");
        final List<TaskRecord> records =
                List.of(task("t1", "EX1", 0, 120, List.of()), task("t2", "EX2", 0, 60, List.of()));
        final Board board =
                new Board(
                        new Revision("r1"),
                        WORKFLOW,
                        List.of(),
                        issues,
                        org.fuin.porelo.planner.store.ProjectRepository.named(List.of("own")));

        assertThat(Velocity.samples(records, board).get("own").get("M")).hasSize(2);
        assertThat(Velocity.samples(records, board).get("own").get("M").getFirst())
                .isCloseTo(60.0, within(1e-9));
        assertThat(Velocity.median(Velocity.samples(records, board).get("own").get("M")))
                .isEqualTo(90.0);
    }

    // A repository's few samples must not stand for its size: two issues promise nothing, so the
    // project's figures answer, named as the project's.
    @Test
    void aRepositoryWithTwoSamplesTakesTheProjectsFiguresOfItsSize() {
        // The repository with the larger minutes comes first, so the pooled list must be sorted.
        final Map<String, Map<String, List<Double>>> samples = new java.util.LinkedHashMap<>();
        samples.put("own", Map.of("S", List.of(50.0, 60.0)));
        samples.put("other", Map.of("S", List.of(10.0, 20.0, 30.0, 40.0)));

        final Velocity.Figures figures = Velocity.figures(samples, "own", "S");

        assertThat(figures.source())
                .as("where the figures come from")
                .isEqualTo(Velocity.Source.PROJECT);
        assertThat(figures.own()).as("the repository's own samples").isEqualTo(2);
        assertThat(figures.project()).as("the project's samples").isEqualTo(6);
        assertThat(figures.median()).as("the project's median").isEqualTo(35.0);
        assertThat(figures.p80()).as("the project's 80th percentile").isEqualTo(50.0);
        assertThat(Velocity.figures(samples, "third", "S"))
                .as("a repository with none of the size")
                .isEqualTo(new Velocity.Figures(Velocity.Source.PROJECT, 0, 6, 35.0, 50.0));
        assertThat(Velocity.figures(Map.of(), "own", "S"))
                .as("nothing measured")
                .isEqualTo(new Velocity.Figures(Velocity.Source.NONE, 0, 0, null, null));
    }

    // Five samples are enough for a repository's own figures, which then stand for it.
    @Test
    void aRepositoryWithFiveSamplesKeepsItsOwnFigures() {
        final var samples =
                Map.of(
                        "own", Map.of("S", List.of(1.0, 2.0, 3.0, 4.0, 5.0)),
                        "other", Map.of("S", List.of(100.0)));

        final Velocity.Figures figures = Velocity.figures(samples, "own", "S");

        assertThat(figures.source()).isEqualTo(Velocity.Source.REPOSITORY);
        assertThat(figures.median()).isEqualTo(3.0);
        assertThat(figures.p80()).isEqualTo(4.0);
        assertThat(figures.project()).isEqualTo(6);
    }

    // Fewer than five in the whole project answer no figure at all rather than a guess.
    @Test
    void aSizeWithFourSamplesInTheProjectHasNoFigures() {
        final var samples =
                Map.of(
                        "own",
                        Map.of("S", List.of(1.0, 2.0)),
                        "other",
                        Map.of("S", List.of(3.0, 4.0)));

        final Velocity.Figures own = Velocity.figures(samples, "own", "S");
        final Velocity.Figures project = Velocity.figures(samples, null, "S");

        assertThat(own.source()).isEqualTo(Velocity.Source.NONE);
        assertThat(own.median()).as("no median").isNull();
        assertThat(own.p80()).as("no p80").isNull();
        assertThat(own.own()).isEqualTo(2);
        assertThat(project.source()).as("the project's own row").isEqualTo(Velocity.Source.NONE);
        assertThat(project.project()).isEqualTo(4);
    }

    // The project's own figures pool every repository's samples of the size.
    @Test
    void theProjectsFiguresPoolEveryRepository() {
        final var samples =
                Map.of(
                        "own", Map.of("S", List.of(10.0, 20.0, 30.0)),
                        "other", Map.of("S", List.of(40.0, 50.0), "M", List.of(99.0)));

        final Velocity.Figures project = Velocity.figures(samples, null, "S");

        assertThat(project.source()).isEqualTo(Velocity.Source.PROJECT);
        assertThat(project.median()).isEqualTo(30.0);
        assertThat(project.own()).as("no repository of its own").isEqualTo(5);
    }
}
