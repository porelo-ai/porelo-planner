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
                does = StandingSave.seen(rig, thread, edited, null);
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
