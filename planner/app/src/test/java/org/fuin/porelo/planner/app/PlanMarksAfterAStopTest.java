package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The marks of a release a stop cut off, over the real outbox and the stand-in tracker. */
class PlanMarksAfterAStopTest {

    /** A story of four issues. */
    private static final int STORY = 2;

    @TempDir Path state;

    @Test
    void openingAProjectClearsTheMarksOfAReleaseAStopCutOff() throws Exception {
        // Harm: the draft's issues stay held on every planner although its plan never ran, until
        // a person clears the field by hand.
        try (WritePathRig rig = new WritePathRig(state)) {
            final String story = WritePathRig.story(1);
            final String issue = rig.issuesOf(1).getFirst();
            final String draft =
                    rig.work()
                            .releases()
                            .create(
                                    new Scope(List.of(new Scope.Entry(issue, story))),
                                    WritePathRig.PROJECT)
                            .plan()
                            .id();
            // As the stop leaves it: the marks noted and written, the plan not started.
            final WorkRun.Record record =
                    rig.records.open(WritePathRig.PROJECT, StandInBoard.CLONE, null);
            record.locked(
                    session -> {
                        session.write(
                                session.read()
                                        .withMarkings(
                                                session.read().generation() + 1,
                                                Map.of(
                                                        draft,
                                                        new Marking(
                                                                List.of(
                                                                        UUID.randomUUID()
                                                                                .toString()),
                                                                List.of(issue)))));
                        return true;
                    });
            rig.tracker.marked(issue, rig.projects.host() + "/" + draft);

            rig.reopen();

            assertThat(rig.tracker.held(issue).field(FieldNames.PLAN))
                    .as("the field Plan at the tracker")
                    .isNull();
            assertThat(
                            rig.records
                                    .open(WritePathRig.PROJECT, StandInBoard.CLONE, null)
                                    .latest()
                                    .markings())
                    .as("nothing is left to settle")
                    .isEmpty();
        }
    }

    /** A draft of the story whose four issues wait for one of story 3, ready to be released. */
    private static Plan blocked(final WritePathRig rig, final String blocker) throws Exception {
        rig.issuesOf(STORY).forEach(id -> rig.tracker.estimated(id, 30));
        rig.tracker.estimated(blocker, 30);
        rig.givePlannable();
        final List<Scope.Entry> entries = new ArrayList<>();
        entries.add(new Scope.Entry(blocker, WritePathRig.story(3)));
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        for (final String id : rig.issuesOf(STORY)) {
            entries.add(new Scope.Entry(id, WritePathRig.story(STORY)));
            blockers.put(id, List.of(blocker));
        }
        final Plan made =
                rig.work().releases().create(new Scope(entries), WritePathRig.PROJECT).plan();
        final Plans plans = Objects.requireNonNull(rig.work().plans(made.id()));
        assertThat(
                        plans.orderDraft(
                                "a1",
                                1,
                                made.revision(),
                                "analyst",
                                made.scope(),
                                blockers,
                                Map.of()))
                .as("the draft ordered")
                .isTrue();
        return Objects.requireNonNull(plans.plan());
    }

    private static void release(final WritePathRig rig, final Plan draft) {
        rig.work()
                .releases()
                .release(
                        Objects.requireNonNull(rig.work().plans(draft.id())),
                        draft.revision(),
                        new PlanDrafts.Given(PlanEnds.END, 600_000_000L),
                        WritePathRig.PROJECT);
    }

    private static List<List<String>> blockersOf(final WritePathRig rig) {
        return rig.issuesOf(STORY).stream().map(id -> rig.tracker.held(id).blockers()).toList();
    }

    private static void nothingLeft(final WritePathRig rig, final List<List<String>> before) {
        assertThat(blockersOf(rig)).as("each issue's blockers at the tracker").isEqualTo(before);
        assertThat(rig.issuesOf(STORY))
                .as("the field Plan at the tracker")
                .allSatisfy(id -> assertThat(rig.tracker.held(id).field(FieldNames.PLAN)).isNull());
        assertThat(rig.work().snapshot().markings()).as("nothing left to settle").isEmpty();
        assertThat(rig.heldSaves()).as("nothing the person could send again").isEmpty();
    }

    @Test
    void aReleaseTheTrackerRefusesPartWayLeavesNoBlocker() throws Exception {
        // Harm: an issue waits at the tracker for a blocker of a plan that never started.
        try (WritePathRig rig = new WritePathRig(state)) {
            final Plan draft = blocked(rig, rig.issuesOf(3).getFirst());
            final List<List<String>> before = blockersOf(rig);
            final String last = rig.issuesOf(STORY).getLast();
            rig.tracker.refuseLinks(link -> link.issue().equals(last));

            assertThatThrownBy(() -> release(rig, draft)).isInstanceOf(StoreException.class);

            assertThat(rig.tracker.written())
                    .as("the first issue's blocker was written")
                    .anyMatch(each -> each.command() instanceof Command.SetBlockers);
            nothingLeft(rig, before);
        }
    }

    @Test
    void aReleaseAStopCutOffAndTheStartFoundRefusedPartWayLeavesNoBlocker() throws Exception {
        // Harm: the start sends the rest of the release's blockers, one is refused, and the queue
        // keeps the group for the person, so the others hold their issues for good.
        try (WritePathRig rig = new WritePathRig(state)) {
            final Plan draft = blocked(rig, rig.issuesOf(3).getFirst());
            final List<List<String>> before = blockersOf(rig);
            final String last = rig.issuesOf(STORY).getLast();

            new SaveStops(rig, state, request -> request.sends("SetBlockers"))
                    .after(
                            () -> release(rig, draft),
                            SaveStops.Step.ENTRY,
                            () -> rig.tracker.refuseLinks(link -> link.issue().equals(last)));
            rig.work().clearEndedMarks();

            assertThat(rig.tracker.written())
                    .as("the first issue's blocker was written after the stop")
                    .anyMatch(each -> each.command() instanceof Command.SetBlockers);
            nothingLeft(rig, before);
        }
    }

    @Test
    void aBlockerThePersonSetStaysAfterAStopBeforeTheQueueTookTheReleases() throws Exception {
        // Harm: the start takes a blocker off that the person set and the release never sent, and
        // the person's issue starts too early.
        try (WritePathRig rig = new WritePathRig(state)) {
            final String blocker = rig.issuesOf(3).getFirst();
            final Plan draft = blocked(rig, blocker);
            final String first = rig.issuesOf(STORY).getFirst();

            new SaveStops(rig, state, request -> request.sends("SetBlockers"))
                    .after(
                            () -> release(rig, draft),
                            SaveStops.Step.NOTE,
                            () -> rig.tracker.held(first).blockedBy(rig.tracker.held(blocker)));
            rig.work().clearEndedMarks();

            assertThat(rig.tracker.held(first).blockers())
                    .as("the person's blocker at the tracker")
                    .contains(blocker);
            assertThat(rig.work().snapshot().markings()).as("nothing left to settle").isEmpty();
        }
    }

    @Test
    void aReleaseWhoseBlockersWereNotToldKeepsItsNoteUntilTheSaveEnded() throws Exception {
        // Harm: the note goes while the tracker may still hold a blocker nobody saw, or stays for
        // ever once the person gave the save up.
        try (WritePathRig rig = new WritePathRig(state)) {
            final Plan draft = blocked(rig, rig.issuesOf(3).getFirst());
            final List<List<String>> before = blockersOf(rig);
            final String last = rig.issuesOf(STORY).getLast();
            rig.tracker.unknownOutcome(
                    words -> words.startsWith("SetBlockers ") && words.contains(last));
            assertThatThrownBy(() -> release(rig, draft)).isInstanceOf(RuntimeException.class);
            rig.reopen();

            rig.work().clearEndedMarks();

            assertThat(rig.work().snapshot().markings())
                    .as("noted while a write may stand unseen")
                    .containsKey(draft.id());
            rig.tracker.unknownOutcome(words -> false);
            rig.heldSaves().forEach(rig.projects.tracker().held(WritePathRig.PROJECT)::drop);

            rig.work().clearEndedMarks();

            nothingLeft(rig, before);
        }
    }
}
