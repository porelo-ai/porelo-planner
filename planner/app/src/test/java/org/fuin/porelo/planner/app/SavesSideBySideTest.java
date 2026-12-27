package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Saves of two issues beside each other, and saves of one issue in order: what each waits for, with
 * the goal beside it, as {@link SavesSideBySideGoals} says both. The tracker's stand-in answers one
 * request at a time, as an adapter's line does; the adapter itself and its lock are not run here.
 */
class SavesSideBySideTest {

    @TempDir Path state;

    private WritePathRig rig(final String name) {
        return WritePathRig.sideBySide(state.resolve(name));
    }

    @ParameterizedTest(name = "held {0}")
    @EnumSource(StandingSave.Hold.class)
    void whileASaveOfOneStoryIsHeldASaveOfAnotherDoesWhatItsCellSays(final StandingSave.Hold hold)
            throws Exception {
        // Harm: a person's save of one issue hangs for as long as the tracker takes over somebody
        // else's save of another.
        final String goal = SavesSideBySideGoals.GOAL.get(hold);
        final Map<String, String> seen = new LinkedHashMap<>();
        for (final SaveKind held : SaveKind.values()) {
            for (final SaveKind other : SaveKind.values()) {
                try (WritePathRig rig = rig("cell" + seen.size())) {
                    final WritePathRig.Call first = held.prepare(rig, 0);
                    final WritePathRig.Call second = other.prepare(rig, 1);
                    try (StandingSave standing = new StandingSave(rig, hold, first)) {
                        assertThat(standing.method())
                                .as("the write of %s that is held", held)
                                .isEqualTo(held.method);
                        seen.put(
                                SavesSideBySideGoals.cell(other, held),
                                SavesSideBySideGoals.besideGoal(
                                        standing.beside(second, false), goal));
                    }
                }
            }
        }

        final Map<String, String> today = new LinkedHashMap<>(SavesSideBySideGoals.TODAY.get(hold));
        today.replaceAll((cell, what) -> SavesSideBySideGoals.besideGoal(what, goal));
        assertThat(seen)
                .as("what each save does beside one held %s", hold)
                .containsExactlyInAnyOrderEntriesOf(today);
    }

    @Test
    void aSaveThatTakesNoLockIsSeenWaitingForTheCallUnderWay() throws Exception {
        // Harm: the goal of the cells held at their call is one no test could ever see reached.
        try (WritePathRig rig = rig("line")) {
            final String offer = WritePaths.ordered(rig, "Building", 1);
            final WritePathRig.Call edit = SaveKind.EDIT.prepare(rig, 0);
            try (StandingSave standing =
                    new StandingSave(rig, StandingSave.Hold.AT_ITS_CALL, edit)) {
                assertThat(standing.beside(() -> rig.work().take(offer), false))
                        .as("what the take of an offer does, which takes no lock for its call")
                        .isEqualTo(StandingSave.CALL);
            }
        }
    }

    @Test
    void savesOfOtherIssuesEndOnceTheTimeLimitOfAHangingCallIsOver() throws Exception {
        // Harm: one call the tracker never answers holds up the saves of everybody else for longer
        // than that call may take.
        try (WritePathRig rig = rig("hangs")) {
            final WritePathRig.Call hangs = SaveKind.EDIT.prepare(rig, 0);
            final String hanging = rig.issuesOf(11).getFirst();
            final String agents = rig.issuesOf(13).getFirst();
            final Map<String, WritePathRig.Call> others = new LinkedHashMap<>();
            others.put("the window's edit", SaveKind.EDIT.prepare(rig, 1));
            others.put(
                    "the agent's edit",
                    () -> {
                        final int status =
                                rig.send(
                                                "PUT",
                                                "/issues/{id}/fields",
                                                List.of(agents),
                                                "{\"size\":\"L\",\"seen\":"
                                                        + rig.seen(List.of(agents))
                                                        + "}",
                                                new Caller("task:walk:coord"))
                                        .getStatus();
                        assertThat(status).as("what the agent is answered").isEqualTo(200);
                    });
            others.put("a queued move", SaveKind.MOVE.prepare(rig, 0));
            others.put("another queued move", SaveKind.MOVE.prepare(rig, 1));
            final java.util.concurrent.CountDownLatch stands =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch limit =
                    new java.util.concurrent.CountDownLatch(1);
            rig.tracker.gate(
                    request -> {
                        if (request.sends("SetField " + hanging) && stands.getCount() > 0) {
                            stands.countDown();
                            reached(limit);
                            throw new org.fuin.porelo.issues.api.TrackerException(
                                    new org.fuin.porelo.issues.api.Failure.Unreachable(
                                            "The call's time limit is over"));
                        }
                    });
            final CompletableFuture<Void> hung = new CompletableFuture<>();
            StandingSave.started(hangs, hung).start();
            reached(stands);
            rig.tracker.take();

            final Map<String, CompletableFuture<Void>> ends = new LinkedHashMap<>();
            for (final Map.Entry<String, WritePathRig.Call> other : others.entrySet()) {
                final CompletableFuture<Void> end = new CompletableFuture<>();
                final Thread thread = StandingSave.started(other.getValue(), end);
                thread.start();
                assertThat(StandingSave.seen(rig, thread, end))
                        .as("what %s waits for", other.getKey())
                        .isEqualTo(StandingSave.CALL);
                ends.put(other.getKey(), end);
            }
            limit.countDown();
            for (final Map.Entry<String, CompletableFuture<Void>> end : ends.entrySet()) {
                assertThat(end.getValue())
                        .as("the end of %s", end.getKey())
                        .succeedsWithin(15, TimeUnit.SECONDS);
            }

            final List<StandInTracker.Request> asked = rig.tracker.take();
            assertThat(asked.stream().filter(StandInTracker.Request::write).findFirst())
                    .as("the write after the hanging one, which the four other saves share")
                    .hasValueSatisfying(
                            request -> {
                                assertThat(request.batches()).hasSize(4);
                                assertThat(request.sends("SetField " + hanging)).isFalse();
                            });
        }
    }

    private static void reached(final java.util.concurrent.CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new AssertionError("Not reached in time");
            }
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void anEditBesideAReportsIdeaUnderWayWaitsForNoRecord() throws Exception {
        // Harm: a person's edit hangs for as long as the tracker takes over a task's idea.
        try (WritePathRig rig = rig("idea")) {
            final WritePathRig.Call idea =
                    java.util.Objects.requireNonNull(
                                    WritePaths.ALL.stream()
                                            .filter(
                                                    each ->
                                                            each.name()
                                                                    .equals(
                                                                            "the report reader, an"
                                                                                    + " idea"))
                                            .findFirst()
                                            .orElseThrow()
                                            .drive())
                            .prepare(rig, 1);
            final WritePathRig.Call edit = SaveKind.EDIT.prepare(rig, 0);
            try (StandingSave standing =
                    new StandingSave(rig, StandingSave.Hold.AT_ITS_CALL, idea)) {
                assertThat(standing.beside(edit, false))
                        .as("what the edit does, whose call alone waits for the line")
                        .isEqualTo(StandingSave.CALL);
            }
        }
    }

    @Test
    void anEditOfAnIssueWhoseMoveIsQueuedStandsInTheOrderSaid() throws Exception {
        // Harm: a save overtakes an earlier one of the same issue, so the earlier one is refused as
        // changed or stands over the later.
        try (WritePathRig rig = rig("order")) {
            final String issue = rig.issuesOf(51).getFirst();
            final WritePathRig.Call edit = SaveKind.size(rig, issue);
            final String move = WritePaths.moves(List.of(issue));
            rig.tracker.take();
            final CompletableFuture<Void> edited = new CompletableFuture<>();
            final JsonNode queued;
            final String does;
            rig.holdWorker();
            try {
                queued = rig.call("POST", "/states", List.of(), move);
                final Thread thread = StandingSave.started(edit, edited);
                thread.start();
                does = StandingSave.seen(rig, thread, edited);
            } finally {
                rig.releaseWorker();
            }
            edited.get(15, TimeUnit.SECONDS);
            final JsonNode moved = rig.ended(queued);

            final List<String> order = new ArrayList<>();
            for (final StandInTracker.Request request : rig.tracker.take()) {
                if (request.sends("MoveTo " + issue)) {
                    order.add("the move");
                }
                if (request.sends("SetField " + issue + " Size=L")) {
                    order.add("the edit");
                }
            }
            assertThat(
                            SavesSideBySideGoals.besideGoal(
                                    does, SavesSideBySideGoals.BEHIND_QUEUED_GOAL))
                    .as("what the edit does while the move waits in the queue")
                    .isEqualTo(
                            SavesSideBySideGoals.besideGoal(
                                    SavesSideBySideGoals.BEHIND_QUEUED_TODAY,
                                    SavesSideBySideGoals.BEHIND_QUEUED_GOAL));
            assertThat(
                            SavesSideBySideGoals.besideGoal(
                                    String.join(", then ", order)
                                            + "; the move ends "
                                            + moved.path("state").asString(),
                                    SavesSideBySideGoals.ORDER_GOAL))
                    .as("what was written of the two, the move sent first, and the move's end")
                    .isEqualTo(
                            SavesSideBySideGoals.besideGoal(
                                    SavesSideBySideGoals.ORDER_TODAY,
                                    SavesSideBySideGoals.ORDER_GOAL));
        }
    }

    /** The ways a batch of moves reaches the queue. */
    private enum Batch {
        AN_AGENTS,
        THE_WINDOWS
    }

    /** The ways a later save of the same issue comes in. */
    private enum Later {
        EDIT,
        FIELDS_OF_MANY,
        BOARD_CHANGE,
        BATCH
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> laterSaves() {
        return java.util.Arrays.stream(Batch.values())
                .flatMap(
                        batch ->
                                java.util.Arrays.stream(Later.values())
                                        .map(
                                                later ->
                                                        org.junit.jupiter.params.provider.Arguments
                                                                .of(batch, later)));
    }

    @ParameterizedTest(name = "{0} batch, then {1}")
    @org.junit.jupiter.params.provider.MethodSource("laterSaves")
    void aBatchOfMovesStillJudgedIsWrittenBeforeALaterSaveOfItsIssue(
            final Batch batch, final Later later) throws Exception {
        // Harm: a batch answered as queued is held as changed, for a save that came after it.
        try (WritePathRig rig = rig("judged-" + batch + later)) {
            final String issue = rig.issuesOf(51).getFirst();
            final String moves = WritePaths.moves(List.of(issue));
            final String confirmed =
                    batch == Batch.AN_AGENTS
                            ? moves
                            : Previewed.moves(
                                    moves,
                                    rig.call("POST", "/moves/preview", List.of(), moves)
                                            .toString());
            final WritePathRig.Call save = after(rig, later, issue);
            rig.tracker.take();
            final java.util.concurrent.CountDownLatch judged =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch goOn =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicBoolean first =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            rig.atQueue =
                    () -> {
                        if (first.compareAndSet(true, false)) {
                            judged.countDown();
                            reached(goOn);
                        }
                    };
            final java.util.concurrent.atomic.AtomicReference<JsonNode> end =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final CompletableFuture<Void> moved = new CompletableFuture<>();
            StandingSave.started(
                            () -> {
                                final var answer =
                                        batch == Batch.AN_AGENTS
                                                ? rig.send(
                                                        "POST",
                                                        "/states",
                                                        List.of(),
                                                        confirmed,
                                                        new Caller("task:walk:coord"))
                                                : rig.send(
                                                        "POST", "/moves", List.of(), confirmed,
                                                        null);
                                end.set(
                                        rig.ended(
                                                WritePathRig.JSON.readTree(
                                                        answer.getContentAsString())));
                            },
                            moved)
                    .start();
            reached(judged);
            final CompletableFuture<Void> saved = new CompletableFuture<>();
            final Thread thread = StandingSave.started(save, saved);
            thread.start();
            final String does;
            try {
                does = StandingSave.seen(rig, thread, saved);
            } finally {
                goOn.countDown();
            }
            moved.get(15, TimeUnit.SECONDS);
            saved.handle((none, failed) -> none).get(15, TimeUnit.SECONDS);

            assertThat(end.get().path("state").asString())
                    .as("the batch's end: %s", end.get())
                    .isEqualTo("SAVED");
            assertThat(does).as("what the later save does").isEqualTo(StandingSave.TURN);
            assertThat(
                            rig.tracker.take().stream()
                                    .filter(StandInTracker.Request::write)
                                    .findFirst()
                                    .orElseThrow()
                                    .sends("MoveTo " + issue))
                    .as("the batch is written first")
                    .isTrue();
        }
    }

    /** A save of the issue that comes after the batch. */
    private static WritePathRig.Call after(
            final WritePathRig rig, final Later later, final String issue) {
        return switch (later) {
            case EDIT -> SaveKind.size(rig, issue);
            case FIELDS_OF_MANY -> {
                final String body = WritePaths.sizes(List.of(issue));
                yield () -> rig.call("PUT", "/fields", List.of(), body);
            }
            case BOARD_CHANGE -> {
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                body.withArray("updates").addObject().put("issue", issue).put("size", "L");
                yield () -> rig.call("POST", "/changes", List.of(), body.toString());
            }
            case BATCH -> {
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                body.withArray("moves").addObject().put("issue", issue).put("to", "Idea");
                yield () -> rig.ended(rig.call("POST", "/states", List.of(), body.toString()));
            }
        };
    }

    @ParameterizedTest
    @EnumSource(
            value = SaveKind.class,
            names = {"EDIT", "MOVE"})
    void aSaveOfAnIssueWhoseStageResultIsBeingSavedHasItsTurnAfterIt(final SaveKind kind)
            throws Exception {
        // Harm: an edit or a move written beside a stage result's save of the same issue, so the
        // result lands on an issue it was never judged against.
        try (WritePathRig rig = rig("result-" + kind.name())) {
            final WritePathRig.Call result = SaveKind.STAGE_RESULT.prepare(rig, 0);
            final String issue = rig.issuesOf(41).getFirst();
            final WritePathRig.Call save =
                    kind == SaveKind.MOVE ? SaveKind.move(rig, issue) : SaveKind.size(rig, issue);
            try (StandingSave standing =
                    new StandingSave(rig, StandingSave.Hold.BEFORE_ITS_CALL, result)) {
                assertThat(standing.beside(save, true))
                        .as("what %s of the result's issue does", kind)
                        .isEqualTo(StandingSave.TURN);
            }
        }
    }

    @Test
    void anEditOfAStoryWaitsForASaveThatTakesAnIssueOutOfItsList() throws Exception {
        // Harm: a story is written by two saves at once, since the one that changes another
        // story's list is not known to take an issue out of this one.
        try (WritePathRig rig = rig("parent")) {
            final String old = WritePathRig.story(61);
            final String taker = WritePathRig.story(62);
            final List<String> issues = new ArrayList<>(rig.issuesOf(62));
            issues.add(rig.issuesOf(61).getFirst());
            final List<String> seen = new ArrayList<>(issues);
            seen.addAll(List.of(taker, old));
            final ObjectNode list = WritePathRig.JSON.createObjectNode();
            issues.forEach(list.putArray("issues")::add);
            list.set("seen", WritePathRig.JSON.readTree(rig.seen(seen)));
            final String text = "{\"title\":\"Another\",\"seen\":" + rig.seen(List.of(old)) + "}";
            final WritePathRig.Call takes =
                    () -> rig.call("PUT", "/stories/{id}/issues", List.of(taker), list.toString());
            try (StandingSave standing =
                    new StandingSave(rig, StandingSave.Hold.BEFORE_ITS_CALL, takes)) {
                final String does =
                        standing.beside(
                                () -> rig.call("PUT", "/stories/{id}/text", List.of(old), text),
                                true);

                assertThat(
                                SavesSideBySideGoals.besideGoal(
                                        does, SavesSideBySideGoals.OLD_PARENT_GOAL))
                        .as("what an edit of the issue's old parent does")
                        .isEqualTo(
                                SavesSideBySideGoals.besideGoal(
                                        SavesSideBySideGoals.OLD_PARENT_TODAY,
                                        SavesSideBySideGoals.OLD_PARENT_GOAL));
            }
            assertThat(rig.issuesOf(62)).as("the list that was saved").isEqualTo(issues);
        }
    }
}
