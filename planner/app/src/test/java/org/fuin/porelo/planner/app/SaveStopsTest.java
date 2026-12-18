package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The planner stopped after each durable step of a run's save and opened again: one effect on the
 * tracker, and a work record that fits it.
 */
class SaveStopsTest {

    private static final int STORY = 2;

    private static final int ISSUES = 4;

    @TempDir Path folder;

    private Path state(final String name) throws Exception {
        return Files.createDirectory(
                folder.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static Run run(final WritePathRig rig) {
        return Objects.requireNonNull(rig.work().work(WritePathRig.story(STORY)));
    }

    private static List<String> offers(final WritePathRig rig) {
        return run(rig).offers().stream()
                .map(each -> each.status() + " of " + each.binding().issues())
                .toList();
    }

    private static Offer offer(final WritePathRig rig, final String id) {
        return run(rig).offers().stream()
                .filter(each -> each.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    private static HandedResults.Handed handed(final WritePathRig rig) {
        return rig.work().snapshot().results().values().iterator().next();
    }

    /** How often a move of each of the story's issues was sent since the planner started. */
    private static List<Integer> sent(final WritePathRig rig) {
        final List<StandInTracker.Request> requests = rig.tracker.take();
        return rig.issuesOf(STORY).stream()
                .map(
                        issue ->
                                (int)
                                        requests.stream()
                                                .filter(each -> each.sends("MoveTo " + issue))
                                                .count())
                .toList();
    }

    private static void at(final WritePathRig rig, final String column) {
        for (final String issue : rig.issuesOf(STORY)) {
            assertThat(rig.tracker.held(issue).at(column)).as("%s in %s", issue, column).isTrue();
        }
    }

    private static void settled(final WritePathRig rig) {
        assertThat(run(rig).pending()).as("no save of the run is open").isNull();
        assertThat(run(rig).halted()).as("the run goes on").isFalse();
        assertThat(rig.heldSaves()).as("nothing is held for the person").isEmpty();
    }

    private static List<Integer> times(final SaveStops.Step step, final SaveStops.Step last) {
        return java.util.Collections.nCopies(ISSUES, step.compareTo(last) <= 0 ? 1 : 0);
    }

    @ParameterizedTest
    @EnumSource(
            value = SaveStops.Step.class,
            names = {"ENTRY", "BEGIN", "SEND", "ANSWER"})
    void aTasksEndWhoseSaveAStopCutOffIsWrittenOnceAndItsRunGoesOn(final SaveStops.Step step)
            throws Exception {
        // Harm: the planner stopped while it saved a finished task's end, and its run is halted
        // though the save stands or could simply be sent, so a person starts the work again.
        final Path state = state("stopped");
        try (WritePathRig whole = new WritePathRig(state("whole"));
                WritePathRig rig = new WritePathRig(state)) {
            WritePaths.report(
                    whole,
                    "build",
                    WritePaths.event(
                            WritePaths.started(whole, "Building", ISSUES), "ENDED", "Built"));
            final String offer = WritePaths.started(rig, "Building", ISSUES);
            final String column =
                    rig.board().workflow().states().stream()
                            .filter(
                                    each ->
                                            whole.tracker
                                                    .held(whole.issuesOf(STORY).getFirst())
                                                    .at(each))
                            .findFirst()
                            .orElseThrow();

            new SaveStops(rig, state)
                    .after(
                            () ->
                                    WritePaths.report(
                                            rig,
                                            "build",
                                            WritePaths.event(offer, "ENDED", "Built")),
                            step);

            assertThat(sent(rig))
                    .as("sent after the stop")
                    .isEqualTo(times(step, SaveStops.Step.BEGIN));
            at(rig, column);
            settled(rig);
            assertThat(offers(rig))
                    .as("the offers of a run no stop cut off")
                    .isEqualTo(offers(whole));
        }
    }

    @Test
    void aTasksEndNotedAndNeverTakenByTheOutboxWritesNothingAndHaltsItsRun() throws Exception {
        // Harm: a run told as saved though nothing of its save reached the tracker, or left open
        // so that nothing of its story can ever be saved again.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final String offer = WritePaths.started(rig, "Building", ISSUES);

            new SaveStops(rig, state)
                    .after(
                            () ->
                                    WritePaths.report(
                                            rig,
                                            "build",
                                            WritePaths.event(offer, "ENDED", "Built")),
                            SaveStops.Step.NOTE);

            assertThat(sent(rig)).as("sent after the stop").containsOnly(0);
            at(rig, "Building");
            assertThat(run(rig).pending()).as("no save of the run is open").isNull();
            assertThat(run(rig).halted()).as("the person starts it again").isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(SaveStops.Step.class)
    void aTakeThatAStopCutOffIsMadeOnceAndItsOfferStillStarts(final SaveStops.Step step)
            throws Exception {
        // Harm: the planner stopped while it took an offer's issues, and the offer is void while
        // its issues stand in work, or they are taken for another planner's and never started.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final String offer = WritePaths.ordered(rig, "Building", ISSUES);

            new SaveStops(rig, state).after(() -> rig.work().take(offer), step);
            final OfferTakes.Take again = rig.work().take(offer);

            assertThat(again)
                    .as("the take after the start")
                    .isInstanceOf(OfferTakes.Take.Taken.class);
            assertThat(sent(rig))
                    .as("sent after the stop")
                    .isEqualTo(times(step, SaveStops.Step.BEGIN));
            at(rig, "Building");
            settled(rig);
            assertThat(offer(rig, offer).status()).as("the offer waits").isEqualTo("OFFERED");
            assertThat(Objects.requireNonNull(offer(rig, offer).claim()).from())
                    .as("what the take holds")
                    .containsOnlyKeys(rig.issuesOf(STORY));
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = SaveStops.Step.class,
            names = {"ENTRY", "BEGIN", "SEND", "ANSWER"})
    void aResultWhoseSaveAStopCutOffIsSavedOnceWithNobodyHandingItInAgain(final SaveStops.Step step)
            throws Exception {
        // Harm: a finished stage's result, kept whole in the outbox, is thrown away by a stop, and
        // its task or a person has to bring it again.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);

            new SaveStops(rig, state).after(result, step);

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            assertThat(sent(rig))
                    .as("sent after the stop")
                    .isEqualTo(times(step, SaveStops.Step.BEGIN));
            at(rig, "Analyzed");
            settled(rig);

            result.run();

            assertThat(sent(rig)).as("handed in again").containsOnly(0);
            for (final String issue : rig.issuesOf(STORY)) {
                assertThat(rig.tracker.held(issue).body())
                        .as("the plan of %s, once", issue)
                        .containsOnlyOnce("Read it.");
            }
        }
    }

    @Test
    void aResultNotedAndNeverTakenByTheOutboxIsSavedOnceByItsNextHandIn() throws Exception {
        // Harm: a finished stage's result is refused for good only because the planner stopped.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);

            new SaveStops(rig, state).after(result, SaveStops.Step.NOTE);

            assertThat(sent(rig)).as("sent after the stop").containsOnly(0);
            assertThat(handed(rig).status()).as("to be handed in").isEqualTo(HandedResults.UNSURE);

            result.run();

            assertThat(sent(rig)).as("sent by the hand-in").containsOnly(1);
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            settled(rig);
        }
    }

    @Test
    void aResultOfATaskThatEndedIsStillSavedAfterAStop() throws Exception {
        // Harm: the task is gone, so nobody hands its result in again: the finished work is lost
        // though the outbox holds it.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String offer = run(rig).offers().getLast().id();

            new SaveStops(rig, state)
                    .after(
                            () -> {
                                rig.atSave =
                                        method -> {
                                            rig.atSave = any -> {};
                                            ended(rig, offer);
                                        };
                                result.run();
                            },
                            SaveStops.Step.BEGIN);

            assertThat(offer(rig, offer).status()).as("the task ended").isEqualTo("ENDED");
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            assertThat(run(rig).issues().values())
                    .as("no issue asks for it")
                    .noneMatch(each -> each.needsYou());
        }
    }

    private static void ended(final WritePathRig rig, final String offer) {
        try {
            WritePaths.report(rig, "build", WritePaths.event(offer, "ENDED", "Done"));
        } catch (final Exception failed) {
            throw new AssertionError(failed);
        }
    }

    @Test
    void aResultThatStandsInPartAfterAStopAsksForTheRestAlone() throws Exception {
        // Harm: a person moved one issue on while the planner was off, and the finished work of
        // the others is asked for again and refused with it.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String moved = rig.issuesOf(STORY).get(1);

            new SaveStops(rig, state)
                    .after(result, SaveStops.Step.SEND, () -> rig.tracker.moves(moved, "Building"));

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.UNSURE);
            assertThat(handed(rig).issues()).as("what may not stand").containsExactly(moved);
        }
    }
}
