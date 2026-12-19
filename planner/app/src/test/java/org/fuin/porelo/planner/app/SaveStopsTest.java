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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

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
            rig.untoldWaitPasses();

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
            rig.untoldWaitPasses();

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
            rig.untoldWaitPasses();

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.UNSURE);
            assertThat(handed(rig).issues()).as("what may not stand").containsExactly(moved);
        }
    }

    @ParameterizedTest
    @CsvSource({"BEGIN, plan, Plan", "SEND, plan, Plan", "BEGIN, size, Size", "SEND, size, Size"})
    void whatAPersonWroteWhileThePlannerWasOffIsKeptAndTheResultRefusedNamingIt(
            final SaveStops.Step step, final String what, final String named) throws Exception {
        // Harm: a person writes an issue's plan or size while the planner is off, and its start
        // sends the stage's result over their words, which are gone without anybody told.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String offer = run(rig).offers().getLast().id();
            final String edited = rig.issuesOf(STORY).get(1);

            new SaveStops(rig, state)
                    .after(result, step, () -> rig.tracker.personEdits(edited, what, edited));
            rig.untoldWaitPasses();

            assertThat(rig.tracker.personKept(edited, what, edited)).as("theirs").isTrue();
            assertThat(sent(rig).get(1)).as("sent of it after the stop").isZero();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.REFUSED);
            assertThat(handed(rig).issues()).as("refused").containsExactly(edited);
            assertThat(handed(rig).faults().getFirst())
                    .as("what is told")
                    .contains(edited, "its " + named);

            ended(rig, offer);

            assertThat(run(rig).issues().get(edited).needsYou()).as("asks the person").isTrue();
            settled(rig);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = SaveStops.Step.class,
            names = {"BEGIN", "SEND"})
    void aTitleAPersonWroteWhileThePlannerWasOffStaysBesideTheWholeResult(final SaveStops.Step step)
            throws Exception {
        // Harm: an edit of another part refuses the stage's finished work, or is written over.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String edited = rig.issuesOf(STORY).get(1);

            new SaveStops(rig, state)
                    .after(result, step, () -> rig.tracker.personEdits(edited, "title", edited));
            rig.untoldWaitPasses();

            assertThat(rig.tracker.personKept(edited, "title", edited)).as("theirs").isTrue();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            assertThat(rig.tracker.held(edited).body()).as("the plan").contains("Read it.");
        }
    }

    @Test
    void whatAPersonWroteAfterAStopBeforeTheOutboxTookTheResultIsKept() throws Exception {
        // Harm: the planner stops as it notes a result, a person writes a plan while it is off,
        // and the result handed in again is written over their words.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String edited = rig.issuesOf(STORY).get(1);

            new SaveStops(rig, state)
                    .after(
                            result,
                            SaveStops.Step.NOTE,
                            () -> rig.tracker.personEdits(edited, "plan", edited));
            result.run();

            assertThat(rig.tracker.personKept(edited, "plan", edited)).as("theirs").isTrue();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.REFUSED);
            assertThat(handed(rig).issues()).as("refused").containsExactly(edited);
        }
    }

    @Test
    void aTitleAPersonWroteAsTheStartSendsTheResultAgainDoesNotRefuseIt() throws Exception {
        // Harm: a title edited in the moment between the start's read and its write has the
        // stage's finished work refused for good.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String edited = rig.issuesOf(STORY).get(1);
            final java.util.concurrent.atomic.AtomicBoolean once =
                    new java.util.concurrent.atomic.AtomicBoolean();

            new SaveStops(rig, state)
                    .after(
                            result,
                            SaveStops.Step.BEGIN,
                            () ->
                                    rig.atCall =
                                            method -> {
                                                if (method.equals("judgment")
                                                        && once.compareAndSet(false, true)) {
                                                    rig.tracker.personEdits(
                                                            edited, "title", edited);
                                                }
                                            });
            rig.untoldWaitPasses();
            assertThat(once).as("edited before the write").isTrue();
            assertThat(handed(rig).status()).as("not refused").isNotEqualTo(HandedResults.REFUSED);

            result.run();

            assertThat(rig.tracker.personKept(edited, "title", edited)).as("theirs").isTrue();
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
        }
    }

    @Test
    void aResultOfWhichAPartOfAnIssueLandedIsCompletedAfterAStop() throws Exception {
        // Harm: the tracker took some of an issue's writes before the stop, which count as a
        // person's, so the rest of the finished work is refused.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String half = rig.issuesOf(STORY).get(1);

            new SaveStops(rig, state)
                    .after(
                            result,
                            SaveStops.Step.BEGIN,
                            () -> {
                                rig.tracker.moves(half, "Analyzed");
                                rig.tracker.sizes(half, "L");
                            });
            rig.untoldWaitPasses();

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            assertThat(rig.tracker.held(half).body()).as("the plan").containsOnlyOnce("Read it.");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultBegunAtAStopIsSentOnlyOnceTheTrackerMustShowItAndHoldsNoPersonsSave(
            final boolean landsLate) throws Exception {
        // Harm: the start sends a result again before the tracker shows what it wrote, so its
        // reason stands twice, or a person's save of the issue waits minutes for it.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String issue = rig.issuesOf(STORY).getFirst();

            new SaveStops(rig, state).after(result, SaveStops.Step.BEGIN);

            assertThat(sent(rig)).as("sent at the start").containsOnly(0);
            rig.call(
                    "PUT",
                    "/issues/{id}/fields",
                    List.of(issue),
                    "{\"estimateMinutes\":77,\"seen\":" + rig.seen(List.of(issue)) + "}");
            assertThat(rig.tracker.take().stream().filter(each -> each.write()))
                    .as("the person's save, written at once")
                    .hasSize(1);
            result.run();
            assertThat(sent(rig)).as("handed in again meanwhile").containsOnly(0);
            if (landsLate) {
                rig.tracker.moves(issue, "Analyzed");
                rig.tracker.sizes(issue, "L");
            }

            rig.untoldWaitPasses();

            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            settled(rig);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aResultCutOffByAStopIsJudgedOnWhatAPersonSavedRightBeforeIt(final int look)
            throws Exception {
        // Harm: a person's save lands after the result's issues were read and before its turn, so
        // the result is refused as changed and held, and nobody hands it in again.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call result = WritePaths.stageResult(rig, "build", ISSUES);
            final String issue = rig.issuesOf(STORY).getFirst();
            new SaveStops(rig, state).after(result, SaveStops.Step.BEGIN);
            final String body =
                    "{\"estimateMinutes\":77,\"seen\":" + rig.seen(List.of(issue)) + "}";
            final java.util.concurrent.CompletableFuture<Void> ended =
                    new java.util.concurrent.CompletableFuture<>();
            final Thread person =
                    StandingSave.started(
                            () -> rig.call("PUT", "/issues/{id}/fields", List.of(issue), body),
                            ended);
            final java.util.concurrent.atomic.AtomicInteger looks =
                    new java.util.concurrent.atomic.AtomicInteger(-1);
            rig.atCall =
                    method -> {
                        if (Thread.currentThread() == person) {
                            return;
                        }
                        if (method.equals("refreshItem")) {
                            looks.set(0);
                        } else if (method.equals("board")
                                && looks.get() >= 0
                                && looks.incrementAndGet() == look) {
                            person.start();
                            final long until = System.nanoTime() + 20_000_000_000L;
                            while (person.isAlive() && !StandingSave.waitsForItsTurn(person)) {
                                if (System.nanoTime() > until) {
                                    throw new AssertionError(
                                            "The person's save neither ends nor waits");
                                }
                                Thread.onSpinWait();
                            }
                        }
                    };

            rig.untoldWaitPasses();

            rig.atCall = method -> {};
            person.join(java.time.Duration.ofSeconds(20));
            assertThat(looks.get()).as("looks at the board").isGreaterThanOrEqualTo(look);
            assertThat(handed(rig).status()).as("the result").isEqualTo(HandedResults.SAVED);
            at(rig, "Analyzed");
            assertThat(rig.heldSaves()).as("nothing is held for the person").isEmpty();
        }
    }

    @Test
    void aTakeThatCouldNotBeSettledOnceIsSettledSoonAfter() throws Exception {
        // Harm: the record could not be written once as the start ended a save, and its issues
        // answer busy to every later save until the planner is started again.
        final Path state = state("stopped");
        try (WritePathRig rig = new WritePathRig(state)) {
            final String offer = WritePaths.ordered(rig, "Building", ISSUES);
            final java.util.concurrent.atomic.AtomicBoolean failed =
                    new java.util.concurrent.atomic.AtomicBoolean();

            new SaveStops(rig, state)
                    .after(
                            () -> rig.work().take(offer),
                            SaveStops.Step.BEGIN,
                            () ->
                                    rig.atCall =
                                            method -> {
                                                if (method.equals("board")
                                                        && settling()
                                                        && failed.compareAndSet(false, true)) {
                                                    throw new IllegalStateException("not now");
                                                }
                                            });
            assertThat(failed).as("it could not be settled at first").isTrue();
            // The planner tries again after a pause by itself, which these projects leave to a
            // tell.
            rig.projects.savesEnded(WritePathRig.PROJECT);
            final long until = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
            while (rig.work().work(WritePathRig.story(STORY)) == null
                    && System.nanoTime() - until < 0) {
                Thread.sleep(20);
            }
            assertThat(rig.work().work(WritePathRig.story(STORY)))
                    .as("the run, hidden while its save is open")
                    .isNotNull();
            assertThat(offer(rig, offer).claim()).as("what the take holds").isNotNull();
            settled(rig);
        }
    }

    /** Whether this thread settles a save the stop left marked. */
    private static boolean settling() {
        return StackWalker.getInstance()
                .walk(
                        frames ->
                                frames.anyMatch(
                                        frame ->
                                                frame.getClassName().endsWith(".RunSaves")
                                                        && frame.getMethodName().equals("ended")));
    }
}
