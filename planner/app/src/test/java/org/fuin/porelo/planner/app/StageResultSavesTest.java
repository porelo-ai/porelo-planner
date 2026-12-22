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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    void anIssueEditedBetweenTheJudgingAndTheWriteKeepsTheEditAndNothingIsWrittenTwice()
            throws Exception {
        // Harm: a person's edit of one issue's text refuses the stage's verdicts, which write no
        // text, is written over, or has the issues written a second time.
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
                        .as("the writes sent of %s, once", issue)
                        .isEqualTo(1);
                assertThat(rig.tracker.held(issue).at("Analyzed"))
                        .as("%s in the stage's done state", issue)
                        .isTrue();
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
                                    SentBody.of(
                                            WritePaths.event(offer, "ENDED", "Done")
                                                    .getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8))));
            asksForAlone(rig, untold, stand);

            rig.tracker.unknownOutcome(words -> false);
            rig.untoldWaitPasses();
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

    @Test
    void aTitleAPersonWroteWhileTheResultWasSentStaysBesideTheWholeResult() throws Exception {
        // Harm: an edit of another part refuses the stage's finished work, or is written over.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String edited = rig.issuesOf(STORY).get(1);
            edits(rig, edited, "title");

            result.run();

            assertThat(rig.tracker.personKept(edited, "title", edited)).as("theirs").isTrue();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            assertThat(rig.tracker.held(edited).at("Analyzed")).as("moved").isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "ANSWER_LOST, NOTHING",
        "ANSWER_LOST, LIMIT",
        "ANSWER_LOST, STOP",
        "LIMIT, NOTHING",
        "LIMIT, STOP"
    })
    void aResultHandedInAgainOverNothingOfAPersonIsSavedWhole(final Cut first, final Cut between)
            throws Exception {
        // Harm: finished work is refused as changed though nobody wrote anything.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            cut(rig, first, result);
            cut(rig, between, result);

            result.run();

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            for (final String issue : rig.issuesOf(STORY)) {
                assertThat(rig.tracker.held(issue).at("Analyzed")).as("%s moved", issue).isTrue();
            }
            assertThat(rig.heldSaves()).as("nothing left for the person").isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultWhoseAnswerWasLostIsNotSentAgainWhileTheTrackerMayNotShowItYet(
            final boolean stopped) throws Exception {
        // Harm: the task hands its result in again at once, before the tracker shows what the try
        // wrote whose answer was lost, and the issue says the same reason twice.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            rig.tracker.unknownOutcome(words -> true);
            org.assertj.core.api.Assertions.catchThrowable(result::run);
            rig.tracker.unknownOutcome(words -> false);
            assertThat(handed(rig).status()).as("untold").isEqualTo(HandedResults.UNSURE);
            final HandedResults.Handed untold = handed(rig);
            final String offer = rig.work().snapshot().results().keySet().iterator().next();
            if (stopped) {
                cut(rig, Cut.STOP, result);
            }
            rig.clock.pass(UnknownOutcomes.WAIT.minusMinutes(1));
            rig.tracker.take();
            final WritePathRig.Call again =
                    () ->
                            rig.takeResult(
                                    "build",
                                    offer,
                                    WritePaths.resultOf(rig, ISSUES)
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));

            again.run();

            assertThat(rig.tracker.take()).as("asked of the tracker meanwhile").isEmpty();
            assertThat(handed(rig)).as("the result, as it was").isEqualTo(untold);

            rig.untoldWaitPasses();
            again.run();

            final List<StandInTracker.Request> requests = rig.tracker.take();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            for (final String issue : rig.issuesOf(STORY)) {
                assertThat(executesOf(requests, "MoveTo " + issue))
                        .as("the writes sent of %s", issue)
                        .isEqualTo(1);
            }
        }
    }

    /** What cuts a hand-in short with nothing of it written, or comes between two. */
    private enum Cut {
        NOTHING,
        ANSWER_LOST,
        LIMIT,
        STOP
    }

    private static void cut(final WritePathRig rig, final Cut cut, final WritePathRig.Call result)
            throws Exception {
        switch (cut) {
            case NOTHING -> {}
            case ANSWER_LOST -> {
                rig.tracker.unknownOutcome(words -> true);
                org.assertj.core.api.Assertions.catchThrowable(result::run);
                rig.tracker.unknownOutcome(words -> false);
                rig.untoldWaitPasses();
            }
            case LIMIT -> {
                final java.time.Duration wait = java.time.Duration.ofMinutes(2);
                rig.tracker.gate(
                        request -> {
                            if (request.write()) {
                                throw new org.fuin.porelo.issues.api.TrackerException(
                                        new org.fuin.porelo.issues.api.Failure.RateLimited(
                                                wait, "Too many calls."));
                            }
                        });
                org.assertj.core.api.Assertions.catchThrowable(result::run);
                rig.tracker.gate(null);
                rig.clock.pass(wait.plusMinutes(1));
            }
            case STOP -> {
                rig.end();
                rig.start();
            }
        }
    }

    /** A person edits the issue at the tracker once the result's first write begins. */
    private static void edits(final WritePathRig rig, final String issue, final String what) {
        final AtomicBoolean once = new AtomicBoolean();
        rig.atSave =
                method -> {
                    if (method.equals("write") && once.compareAndSet(false, true)) {
                        rig.tracker.personEdits(issue, what, issue);
                    }
                };
        rig.forget();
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
