package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskLookup.Found;
import org.fuin.porelo.planner.core.porelo.TaskLookup.State;
import org.junit.jupiter.api.Test;

/** How a task is found by the key its start was given. */
class PoreloTaskLookupTest {

    private static final String KEY = "11111111-1111-4111-8111-111111111111";

    private static final Instant T0 = Instant.parse("2026-11-10T08:00:00Z");

    private static FakeCalls listing(final boolean named) {
        return new FakeCalls(
                method ->
                        Map.of(
                                "tasks",
                                named
                                        ? List.of(
                                                Map.of(
                                                        "name",
                                                        "t1",
                                                        "project",
                                                        "example",
                                                        "callerKey",
                                                        KEY,
                                                        "running",
                                                        true))
                                        : List.of()));
    }

    private static TaskRecord record(final boolean ended) {
        return new TaskRecord(
                "t1",
                "t1",
                "example",
                null,
                List.of(),
                T0,
                ended ? T0.plusSeconds(1) : null,
                ended ? TaskRecord.End.STOPPED : null,
                List.of(),
                KEY);
    }

    // Harm: a task listed with no record yet taken as ended, so its lane is freed under it.
    @Test
    void aListedTaskWithoutARecordRuns() {
        final Found found =
                new PoreloTaskLookup(listing(true), (project, since) -> List.of())
                        .byCallerKey("example", KEY);
        assertThat(found).as("found as running").isEqualTo(new Found.Task("t1", State.RUNNING));
    }

    // Harm: an end read from anything but the record, so "nothing to stop" is believed too soon.
    @Test
    void theRecordAloneSaysItEnded() {
        assertThat(
                        new PoreloTaskLookup(
                                        listing(true), (project, since) -> List.of(record(true)))
                                .byCallerKey("example", KEY))
                .as("the record's end")
                .isEqualTo(new Found.Task("t1", State.ENDED));
        assertThat(
                        new PoreloTaskLookup(
                                        listing(true), (project, since) -> List.of(record(false)))
                                .byCallerKey("example", KEY))
                .as("a record with no end")
                .isEqualTo(new Found.Task("t1", State.RUNNING));
    }

    // Harm: a story is left in its pre-analysis for as long as nobody removes the container of its
    // ended agent, or leaves it while the agent still talks.
    @Test
    void aTalkIsOverOnceItsAgentEndedThoughItsContainerStands() {
        final Map<String, Object> row =
                new java.util.HashMap<>(
                        Map.of(
                                "name",
                                "t1",
                                "project",
                                "example",
                                "callerKey",
                                KEY,
                                "running",
                                true));
        final FakeCalls calls = new FakeCalls(method -> Map.of("tasks", List.of(row)));
        final PoreloTaskLookup talks =
                PoreloTaskLookup.ofTalks(calls, (project, since) -> List.of(record(false)));
        assertThat(talks.byCallerKey("example", KEY))
                .as("while the agent runs")
                .isEqualTo(new Found.Task("t1", State.RUNNING));

        row.put("agentEnded", Map.of("finished", true));

        assertThat(talks.byCallerKey("example", KEY))
                .as("once it ended")
                .isEqualTo(new Found.Task("t1", State.ENDED));
    }

    // Harm: a start Porelo still works on reads as none, and its story is taken from the assistant
    // that comes; or a failed one, or another's, holds the story for a day.
    @Test
    void aTalkWhoseStartPoreloStillListsIsBeingMade() {
        assertThat(talk("example", KEY, "STARTING"))
                .as("under way")
                .isEqualTo(new Found.Task("", State.STARTING));
        assertThat(talk("example", KEY, "FAILED")).as("failed").isInstanceOf(Found.NotFound.class);
        assertThat(talk("example", "another", "STARTING"))
                .as("another offer's")
                .isInstanceOf(Found.NotFound.class);
        assertThat(talk("other", KEY, "STARTING"))
                .as("another project's")
                .isInstanceOf(Found.NotFound.class);
    }

    private static Found talk(final String project, final String key, final String state) {
        final FakeCalls calls =
                new FakeCalls(
                        method ->
                                Map.of(
                                        "tasks",
                                        List.of(),
                                        "starts",
                                        List.of(
                                                Map.of(
                                                        "project",
                                                        project,
                                                        "callerKey",
                                                        key,
                                                        "state",
                                                        state))));
        return PoreloTaskLookup.ofTalks(calls, (name, since) -> List.of())
                .byCallerKey("example", KEY);
    }

    // Harm: stopping the story of a task's first run ends the run it makes for another story since,
    // or is asked again without end.
    @Test
    void aTaskThatRunsForAnotherOfferSinceIsOverForTheOneOfItsFirstRun() {
        assertThat(
                        new PoreloTaskLookup(
                                        listing(true),
                                        (project, since) ->
                                                List.of(record(false).withCallerKey("another")))
                                .byCallerKey("example", KEY))
                .as("nothing of the first run is left to stop")
                .isInstanceOf(Found.NotFound.class);
    }

    // Harm: a task removed from the list is lost, so its key looks free and a second task starts.
    @Test
    void aRemovedTasksRecordStillNamesIt() {
        assertThat(
                        new PoreloTaskLookup(
                                        listing(false), (project, since) -> List.of(record(true)))
                                .byCallerKey("example", KEY))
                .as("found past its removal")
                .isEqualTo(new Found.Task("t1", State.ENDED));
    }

    // Harm: a key nothing holds read as a task, or the other way round.
    @Test
    void aKeyNoListNorRecordHoldsIsNotFound() {
        assertThat(
                        new PoreloTaskLookup(listing(false), (project, since) -> List.of())
                                .byCallerKey("example", KEY))
                .as("nothing holds it")
                .isInstanceOf(Found.NotFound.class);
    }

    // Harm: an unreadable list or records read as no task, so the key counts as free.
    @Test
    void anUnreadableListOrRecordsIsNotReadable() {
        assertThat(
                        new PoreloTaskLookup(FakeCalls.silent(), (project, since) -> List.of())
                                .byCallerKey("example", KEY))
                .as("an unread list")
                .isInstanceOf(Found.NotReadable.class);
        final TaskRecords broken =
                (project, since) -> {
                    throw new TaskRecords.Unanswered("no");
                };
        assertThat(new PoreloTaskLookup(listing(false), broken).byCallerKey("example", KEY))
                .as("unread records")
                .isInstanceOf(Found.NotReadable.class);
    }

    // Harm: a task the restart interrupted, gone from the running list, is taken for none, so a
    // stop of the run leaves it to come back with Go on.
    @Test
    void anInterruptedTaskNotListedStillCountsAsATaskToStop() {
        final TaskRecord held = record(false).withRestart(TaskRecord.AfterRestart.HELD, null);
        assertThat(
                        new PoreloTaskLookup(listing(false), (project, since) -> List.of(held))
                                .byCallerKey("example", KEY))
                .as("found by its record, as a task not ended")
                .isEqualTo(new Found.Task("t1", State.RUNNING));
    }

    // Not a red test: the lookup already reads only the record's end. It guards that RunStops
    // stops a task the restart interrupted, which a person's stop of the run must reach.
    @Test
    void aRunsStopStopsATaskTheRestartInterruptedAndHoldsItsLaneUntilThenEnds() {
        final TaskRecord held = record(false).withRestart(TaskRecord.AfterRestart.HELD, null);
        final List<String> stopped = new java.util.ArrayList<>();
        final org.fuin.porelo.planner.core.RunStops stops =
                new org.fuin.porelo.planner.core.RunStops(
                        new PoreloTaskLookup(listing(false), (project, since) -> List.of(held)),
                        (project, container) -> {
                            stopped.add(container);
                            return new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome
                                    .Stopped();
                        });

        final org.fuin.porelo.planner.core.RunStops.Outcome outcome =
                stops.stop("example", KEY, null);

        assertThat(stopped)
                .as("the interrupted task is stopped by its container")
                .containsExactly("t1");
        assertThat(outcome.kind())
                .as("and counts as stopped")
                .isEqualTo(org.fuin.porelo.planner.core.RunStops.Kind.STOPPED);
    }

    // Harm: every key of a run's stop lists Porelo's tasks and reads its records again.
    @Test
    void severalKeysAreFoundFromOneListAndOneReadOfTheRecordsFromTheGivenInstant() {
        final java.util.concurrent.atomic.AtomicInteger lists =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        final List<Instant> asked = new java.util.ArrayList<>();
        final String other = "22222222-2222-4222-8222-222222222222";
        final FakeCalls calls =
                new FakeCalls(
                        method -> {
                            lists.incrementAndGet();
                            return Map.of(
                                    "tasks",
                                    List.of(
                                            Map.of(
                                                    "name",
                                                    "t2",
                                                    "project",
                                                    "example",
                                                    "callerKey",
                                                    other,
                                                    "running",
                                                    true)));
                        });

        final Map<String, Found> found =
                new PoreloTaskLookup(
                                calls,
                                (project, since) -> {
                                    reads.incrementAndGet();
                                    asked.add(since);
                                    return List.of(record(true));
                                })
                        .byCallerKeys("example", List.of(KEY, other, "none"), T0);

        assertThat(lists.get()).as("the task list read once").isEqualTo(1);
        assertThat(reads.get()).as("the records read once").isEqualTo(1);
        assertThat(asked).as("from the instant given").containsExactly(T0);
        assertThat(found)
                .as("each key's own answer")
                .containsEntry(KEY, new Found.Task("t1", State.ENDED))
                .containsEntry(other, new Found.Task("t2", State.RUNNING))
                .containsEntry("none", new Found.NotFound());
    }
}
