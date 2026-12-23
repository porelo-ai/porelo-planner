package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.RunStops.Kind;
import org.fuin.porelo.planner.core.porelo.FakeTaskLookup;
import org.fuin.porelo.planner.core.porelo.FakeTaskStops;
import org.fuin.porelo.planner.core.porelo.TaskLookup.Found;
import org.fuin.porelo.planner.core.porelo.TaskLookup.State;
import org.fuin.porelo.planner.core.porelo.TaskStops.Outcome;
import org.junit.jupiter.api.Test;

/** How a run's task is stopped, and when it counts as stopped. */
class RunStopsTest {

    private static final String KEY = "11111111-1111-4111-8111-111111111111";

    private final FakeTaskLookup lookup = new FakeTaskLookup();

    private final FakeTaskStops stops = new FakeTaskStops();

    private final RunStops runStops = new RunStops(lookup, stops);

    private static Found running() {
        return new Found.Task("t1", State.RUNNING);
    }

    // Harm: the task the key names is left running when the person stops the run.
    @Test
    void theTaskTheKeyNamesIsStopped() {
        lookup.script().then(running());
        stops.script().then(new Outcome.Stopped());
        final RunStops.Outcome outcome = runStops.stop("example", KEY, null);
        assertThat(stops.script().calls())
                .as("its container stopped")
                .containsExactly(List.of("example", "t1"));
        assertThat(outcome.kind()).as("a stop").isEqualTo(Kind.STOPPED);
    }

    // Harm: a program of the account gives its task the key of an offer and gets it stopped.
    @Test
    void aTaskOfAnotherContainerCarryingTheKeyIsNeverStopped() {
        lookup.script().then(running());
        final RunStops.Outcome outcome = runStops.stop("example", KEY, "other-box");
        assertThat(stops.script().calls()).as("nothing stopped").isEmpty();
        assertThat(outcome.kind()).as("said as another task").isEqualTo(Kind.OTHER_TASK);
        assertThat(outcome.kind().gone()).as("the offer's lane is not freed").isFalse();
    }

    // Harm: a key that names no task stops a task by a guess, or the run waits for one.
    @Test
    void aKeyNoTaskCarriesStopsNothingAndIsGone() {
        final RunStops.Outcome outcome = runStops.stop("example", KEY, null);
        assertThat(stops.script().calls()).as("nothing stopped").isEmpty();
        assertThat(outcome.kind().gone()).as("nothing is left to stop").isTrue();
    }

    // Harm: a stop refused for held work taken as a stop loses commits and frees the lane.
    @Test
    void aStopThatHoldsWorkIsNotAStop() {
        lookup.script().then(running());
        stops.script().then(new Outcome.HoldsWork("2 commits never reached the gate"));
        final RunStops.Outcome outcome = runStops.stop("example", KEY, null);
        assertThat(outcome.kind()).as("the task stays").isEqualTo(Kind.HOLDS_WORK);
        assertThat(outcome.kind().gone()).as("the lane stays").isFalse();
        assertThat(outcome.detail()).as("Porelo's detail is kept").contains("2 commits");
    }

    // Harm: "nothing to stop" taken as stopped while the record shows the task still works.
    @Test
    void nothingToStopCountsOnlyWithAnEndInTheRecord() {
        lookup.script().then(running(), running());
        stops.script().then(new Outcome.NothingToStop());
        assertThat(runStops.stop("example", KEY, null).kind())
                .as("no end recorded, look again")
                .isEqualTo(Kind.LOOK_AGAIN);
        lookup.script().then(running(), new Found.Task("t1", State.ENDED));
        stops.script().then(new Outcome.NothingToStop());
        assertThat(runStops.stop("example", KEY, null).kind())
                .as("an end recorded is a stop")
                .isEqualTo(Kind.HAD_ENDED);
    }

    // Harm: a name Porelo did not create taken as stopped hides a task that still runs.
    @Test
    void notATaskCountsOnlyWithAnEndInTheRecord() {
        lookup.script().then(running(), running());
        stops.script().then(new Outcome.NotATask());
        assertThat(runStops.stop("example", KEY, null).kind())
                .as("no end recorded, look again")
                .isEqualTo(Kind.LOOK_AGAIN);
    }

    // Harm: an unreadable answer taken as no task frees the lane of a task that still runs.
    @Test
    void anUnreadLookupOrStopLeavesTheTask() {
        lookup.script().then(new Found.NotReadable());
        assertThat(runStops.stop("example", KEY, null).kind())
                .as("unread lookup")
                .isEqualTo(Kind.UNREAD);
        lookup.script().then(running());
        assertThat(runStops.stop("example", KEY, null).kind())
                .as("no answer to Stop")
                .isEqualTo(Kind.UNREAD);
    }

    // Harm: a lookup that fails after a nothing-to-stop is read as an end.
    @Test
    void anUnreadRecordAfterNothingToStopIsUnread() {
        lookup.script().then(running(), new Found.NotReadable());
        stops.script().then(new Outcome.NothingToStop());
        assertThat(runStops.stop("example", KEY, null).kind()).as("unread").isEqualTo(Kind.UNREAD);
    }

    // Harm: each offer of a run is looked up alone, so one stop reads Porelo's records once per
    // task.
    @Test
    void theTasksOfSeveralKeysAreFoundFromOneLookupAndEachStoppedOnItsOwn() {
        final String second = "22222222-2222-4222-8222-222222222222";
        final String third = "33333333-3333-4333-8333-333333333333";
        final java.time.Instant since = java.time.Instant.parse("2026-11-10T08:00:00Z");
        lookup.script().then(running(), new Found.Task("t2", State.RUNNING), new Found.NotFound());
        stops.script().then(new Outcome.Stopped(), new Outcome.Stopped());

        final List<RunStops.Outcome> outcomes =
                runStops.stopAll(
                        "example",
                        List.of(
                                new RunStops.Target(KEY, null),
                                new RunStops.Target(second, null),
                                new RunStops.Target(third, null)),
                        since);

        assertThat(lookup.manyCalls())
                .as("one lookup of every key, from the given instant")
                .containsExactly(List.of("example", List.of(KEY, second, third), since));
        assertThat(outcomes)
                .extracting(RunStops.Outcome::kind)
                .as("each offer's own outcome, in order")
                .containsExactly(Kind.STOPPED, Kind.STOPPED, Kind.NO_TASK);
        assertThat(stops.script().calls())
                .as("each found task stopped")
                .containsExactly(List.of("example", "t1"), List.of("example", "t2"));
    }
}
