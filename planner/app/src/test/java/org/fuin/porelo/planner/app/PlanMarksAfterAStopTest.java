package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The marks of a release a stop cut off, over the real outbox and the stand-in tracker. */
class PlanMarksAfterAStopTest {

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
}
