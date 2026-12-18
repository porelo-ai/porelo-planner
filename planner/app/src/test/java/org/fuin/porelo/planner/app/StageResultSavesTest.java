package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.NextStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A stage's result of several issues saved through the project's command runner and its outbox. */
class StageResultSavesTest {

    private static final int STORY = 2;

    private static final int ISSUES = 4;

    @TempDir Path state;

    private static int executesOf(
            final List<StandInTracker.Request> requests, final String command) {
        return (int) requests.stream().filter(each -> each.sends(command)).count();
    }

    private static HandedResults.Handed handed(final WritePathRig rig) {
        final Map<String, HandedResults.Handed> results = rig.work().snapshot().results();
        assertThat(results).as("the one result the record keeps").hasSize(1);
        return results.values().iterator().next();
    }

    private static NextStep.Progress progress(final WritePathRig rig, final String issue) {
        return java.util.Objects.requireNonNull(
                java.util.Objects.requireNonNull(rig.work().work(WritePathRig.story(STORY)))
                        .issues()
                        .get(issue));
    }

    @Test
    void anIssueEditedBetweenTheJudgingAndTheWriteIsWorkedOutAnewAndNothingIsWrittenTwice()
            throws Exception {
        // Harm: a person's edit of one issue refuses the whole stage's work, is written over, or
        // has the issues that stand already written a second time.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final List<String> issues = rig.issuesOf(STORY);
            assertThat(issues).as("the issues of the result").hasSize(ISSUES);
            final String edited = issues.get(1);
            final AtomicBoolean once = new AtomicBoolean();
            rig.atSave =
                    method -> {
                        if (method.equals("write") && once.compareAndSet(false, true)) {
                            rig.tracker.personEdits(edited, "body", issues.getFirst());
                        }
                    };
            rig.forget();

            result.run();

            final List<StandInTracker.Request> requests = rig.tracker.take();
            assertThat(once).as("the person edited it meanwhile").isTrue();
            for (final String issue : issues) {
                assertThat(executesOf(requests, "MoveTo " + issue))
                        .as("the writes sent of %s, the edited one's first refused", issue)
                        .isEqualTo(issue.equals(edited) ? 2 : 1);
                assertThat(rig.tracker.held(issue).at("Analyzed"))
                        .as("%s in the stage's done state", issue)
                        .isTrue();
                assertThat(rig.tracker.held(issue).body())
                        .as("the plan of %s, once", issue)
                        .containsOnlyOnce("Read it.");
                assertThat(progress(rig, issue).needsYou()).as("%s asks nobody", issue).isFalse();
            }
            assertThat(rig.tracker.personKept(edited, "body", issues.getFirst()))
                    .as("the person's words")
                    .isTrue();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            assertThat(rig.heldSaves()).as("nothing left for the person").isEmpty();

            result.run();

            assertThat(rig.tracker.take().stream().filter(StandInTracker.Request::write))
                    .as("the same result handed in again writes nothing")
                    .isEmpty();
        }
    }

    @Test
    void aResultOfWhichOneIssueIsRefusedTellsTheOthersAsStandingAndAsksForThatOneAlone()
            throws Exception {
        // Harm: one issue the tracker refuses has the finished work of the others told as refused,
        // so a person is asked to do again what stands.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final List<String> issues = rig.issuesOf(STORY);
            final String refused = issues.get(1);
            final List<String> stand = issues.stream().filter(id -> !id.equals(refused)).toList();
            rig.tracker.refuseCommands(words -> words.startsWith("MoveTo " + refused + " "));
            rig.forget();

            result.run();

            assertThat(handed(rig).faults())
                    .as("what is refused and what stands")
                    .satisfiesExactly(
                            first ->
                                    assertThat(first)
                                            .contains(refused)
                                            .doesNotContain(stand.toArray(String[]::new)),
                            second ->
                                    assertThat(second)
                                            .isEqualTo(
                                                    "issues: "
                                                            + String.join(", ", stand)
                                                            + " are saved and stand."));
            asksForAlone(rig, refused, stand);

            final String offer = rig.work().snapshot().results().keySet().iterator().next();
            WritePaths.report(rig, "build", WritePaths.event(offer, "ENDED", "Done"));

            asksForAlone(rig, refused, stand);
            assertThat(rig.heldSaves()).as("no save of it is held beside that").isEmpty();
        }
    }

    @Test
    void aResultThatStandsInPartIsHandedInAgainForTheRestAlone() throws Exception {
        // Harm: a person moves on an issue whose part is saved while the tracker's answer for
        // another is lost, and the whole hand-in is refused, or the moved issue is set back.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final List<String> issues = rig.issuesOf(STORY);
            final String untold = issues.get(1);
            final List<String> stand = issues.stream().filter(id -> !id.equals(untold)).toList();
            rig.tracker.unknownOutcome(words -> words.startsWith("MoveTo " + untold + " "));

            org.assertj.core.api.Assertions.catchThrowable(result::run);

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.UNSURE);
            assertThat(handed(rig).issues()).as("what may not stand").containsExactly(untold);

            final String offer = rig.work().snapshot().results().keySet().iterator().next();
            // The end the planner records itself once the task cannot be asked for its result.
            rig.work()
                    .report(
                            "build",
                            PlanRequests.event(
                                    WritePathRig.JSON.readTree(
                                            WritePaths.event(offer, "ENDED", "Done"))));
            asksForAlone(rig, untold, stand);

            rig.tracker.unknownOutcome(words -> false);
            rig.tracker.moves(stand.getFirst(), "Building");
            rig.projects.store(WritePathRig.PROJECT).refresh();
            rig.forget();

            result.run();

            final List<StandInTracker.Request> requests = rig.tracker.take();
            for (final String issue : issues) {
                assertThat(executesOf(requests, "MoveTo " + issue))
                        .as("the writes sent of %s", issue)
                        .isEqualTo(issue.equals(untold) ? 1 : 0);
                assertThat(progress(rig, issue).needsYou()).as("%s asks nobody", issue).isFalse();
            }
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            assertThat(rig.tracker.held(untold).at("Analyzed")).as("the rest stands").isTrue();
            assertThat(rig.tracker.held(stand.getFirst()).at("Building"))
                    .as("the person's move stays")
                    .isTrue();
            assertThat(rig.heldSaves()).as("nothing left for the person").isEmpty();
        }
    }

    private static void asksForAlone(
            final WritePathRig rig, final String refused, final List<String> stand) {
        assertThat(progress(rig, refused).reason())
                .as("the refused issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        for (final String issue : stand) {
            assertThat(rig.tracker.held(issue).at("Analyzed")).as("%s stands", issue).isTrue();
            assertThat(progress(rig, issue).needsYou()).as("%s asks nobody", issue).isFalse();
        }
    }
}
