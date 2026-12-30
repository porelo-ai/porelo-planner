package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/** What an offer took on the board goes back once it ends without its task starting. */
class GiveBackTest extends WorkRunSupport {

    /**
     * Orders ST1's building and takes AA1 for its offer as the planner does before Porelo's Start:
     * AA1 moved from Backlog to Building on the board, the take kept on the offer.
     */
    private static Offered taken(final Fixture f, final boolean startSent) {
        final Offered build = f.order().tasks().getFirst();
        f.store.current = moved(f.store.current, "AA1", "Building");
        final Claim take = Claim.taken(Map.of("AA1", "Backlog"));
        put(f, build, startSent ? take.sent() : take);
        return build;
    }

    /** Puts a take on the offer in the record, as the take writes it. */
    private static void put(final Fixture f, final Offered build, final Claim take) {
        final Draft draft = new Draft(Objects.requireNonNull(f.run.work("ST1")));
        draft.set(offer(f, build).withClaim(take));
        f.record.value = withRun(f.record.value, draft.freeze());
    }

    /** The fixture's board with no story, its issues left on it, as when the story was deleted. */
    private static Board withoutStories(final Board board) {
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(),
                board.issues(),
                board.repositories());
    }

    private static Offer offer(final Fixture f, final Offered build) {
        return offerOf(Objects.requireNonNull(f.run.work("ST1")), build.offer());
    }

    private static String state(final Fixture f, final String issue) {
        return f.store.current.issue(issue).orElseThrow().state();
    }

    private static void refuse(final Fixture f, final Offered build) {
        f.run.report("task", refused(build.offer(), "NotAllowed", "Porelo's words."));
    }

    // Harm: a Start Porelo refused leaves its issue in the working state, shown as worked by a
    // task that never ran, so neither this planner nor another person's planner takes it again.
    @Test
    void aRefusedStartGivesItsIssueBackToTheStateItCameFrom() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);
        final int writes = f.record.writes;

        refuse(f, build);

        assertThat(f.record.writes - writes)
                .as("the refusal and the owed give-back in one write")
                .isEqualTo(1);
        assertThat(offer(f, build).startRefusal()).as("the refusal stands").isNotNull();
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("the take is owed back")
                .isTrue();

        assertThat(f.run.giveBack()).as("the run changed").containsExactly("ST1");

        assertThat(state(f, "AA1")).as("AA1 back where it came from").isEqualTo("Backlog");
        assertThat(offer(f, build).claim()).as("the take cleared once written").isNull();
        assertThat(offer(f, build).startRefusal()).as("the refusal still stands").isNotNull();
    }

    // Harm: a give-back the tracker turned away while busy is lost, and the issue stays in the
    // working state for good.
    @Test
    void aGiveBackThatMeetsABusyStoreIsWrittenOnTheNextPass() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);
        refuse(f, build);
        f.store.failure = new StoreException.Busy("alpha");
        f.store.failsOnce = true;

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("nothing written while busy").isEqualTo("Building");
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("still owed")
                .isTrue();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).halted())
                .as("a refusal before writing halts nothing")
                .isFalse();

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("written on the next pass").isEqualTo("Backlog");
        assertThat(offer(f, build).claim()).as("the take cleared").isNull();
    }

    // Harm: the give-back moves an issue a person moved meanwhile back over the person's move.
    @Test
    void aGiveBackAfterAPersonMovedTheIssueMovesNothingAndAsks() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);
        refuse(f, build);
        // The person's move lands between the read and the write of the give-back.
        f.store.moves.add(board -> moved(board, "AA1", "Review"));
        final int saves = f.store.saves;

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("the person's move stands").isEqualTo("Review");
        assertThat(f.store.saves).as("nothing written").isEqualTo(saves);
        assertThat(offer(f, build).claim()).as("the take cleared, nothing owed").isNull();
        final NextStep.Progress progress =
                Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1");
        assertThat(Objects.requireNonNull(progress).needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason()).as("why").isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told).as("told in one line").anyMatch(line -> line.contains("moved since"));

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("a later pass moves nothing either").isEqualTo("Review");
    }

    // Harm: a stopped story's offer that never started keeps its issue in the working state.
    @Test
    void aStoppedStorysUnstartedTakenOfferGivesItsIssueBack() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, false);

        f.run.stop("ST1");

        assertThat(offer(f, build).status()).as("void").isEqualTo("VOID");
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("owed in the stop's own write")
                .isTrue();

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("given back").isEqualTo("Backlog");
        assertThat(offer(f, build).claim()).as("the take cleared").isNull();
    }

    // Harm: a stop moves an issue back under a task whose Start went out and may be running.
    @Test
    void aStopKeepsTheTakeOfAnOfferWhoseStartWasSent() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);

        f.run.stop("ST1");
        f.run.giveBack();

        assertThat(state(f, "AA1")).as("left in the working state").isEqualTo("Building");
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("not owed")
                .isFalse();
    }

    // Harm: a planner moves back an issue another planner took, as when that planner is gone.
    @Test
    void anIssueThePlannerHoldsNoTakeOfIsNeverMoved() {
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        // Another planner took AA1; this planner's offer holds no take of it.
        f.store.current = moved(f.store.current, "AA1", "Building");
        final int saves = f.store.saves;

        refuse(f, build);
        f.run.giveBack();

        assertThat(state(f, "AA1")).as("left as the other planner took it").isEqualTo("Building");
        assertThat(f.store.saves).as("nothing written").isEqualTo(saves);
    }

    // Harm: a new order replacing the run drops the old offer's take with it, so no give-back
    // ever finds it.
    @Test
    void aNewOrderReplacingTheRunStillGivesBackTheOldOffersTake() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, false);
        final Run old = Objects.requireNonNull(f.run.work("ST1"));

        f.order(new org.fuin.porelo.planner.core.work.Start(old.id(), null));

        final Offer carried = offer(f, build);
        assertThat(carried.status()).as("carried void").isEqualTo("VOID");
        assertThat(Objects.requireNonNull(carried.claim()).owedBack()).as("owed").isTrue();
        f.run.giveBack();
        assertThat(state(f, "AA1")).as("given back").isEqualTo("Backlog");
        assertThat(offer(f, build).claim()).as("the take cleared").isNull();
    }

    // Harm: a run halted by a save that died midway keeps its unstarted offer's issue in the
    // working state, which no task holds.
    @Test
    void aHaltedRunsUnstartedTakenOfferGivesItsIssueBack() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, false);
        // A save of the run left its mark when the planner stopped; the open repairs it.
        f.record.value = withRun(f.record.value, pending(f.run.work("ST1"), pendingMark()));

        f.run.repair();

        assertThat(Objects.requireNonNull(f.run.work("ST1")).halted()).as("halted").isTrue();
        assertThat(offer(f, build).status()).as("void").isEqualTo("VOID");
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("owed in the halt's own write")
                .isTrue();

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("given back").isEqualTo("Backlog");
        assertThat(offer(f, build).claim()).as("the take cleared").isNull();
    }

    // Harm: a gone story's run is dropped with its unstarted offer's take, so its issue stays in
    // the working state for good; or a run that owes nothing more is kept for ever.
    @Test
    void aGoneStorysRunStaysWhileItOwesAndGoesOnceGivenBack() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, false);
        final Board gone = withoutStories(f.store.current);

        f.record.value = RunSaves.without(f.record.value, RunSaves.goneRuns(f.record.value, gone));
        f.store.current = gone;

        final Run kept = f.run.work("ST1");
        assertThat(kept).as("the run kept while it owes").isNotNull();
        assertThat(Objects.requireNonNull(kept).stopped()).as("stopped").isTrue();
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack()).as("owed").isTrue();

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("given back").isEqualTo("Backlog");
        assertThat(RunSaves.without(f.record.value, RunSaves.goneRuns(f.record.value, gone)).runs())
                .as("dropped once nothing is owed")
                .doesNotContainKey("ST1");
    }

    // Harm: an offer that waited for a key past its period keeps its issue in the working state
    // while nothing can start it.
    @Test
    void aWaitForAKeyThatRanOutOwesTheTakeInItsOwnWrite() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);
        final int writes = f.record.writes;

        f.run.keyMissing("ST1", build.offer(), WorkRun.NO_CERTIFIED_KEY);

        assertThat(f.record.writes - writes).as("one write").isEqualTo(1);
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").reason())
                .as("the ask for a key")
                .isEqualTo(WorkRun.NO_CERTIFIED_KEY);
        assertThat(Objects.requireNonNull(offer(f, build).claim()).owedBack())
                .as("owed in that write")
                .isTrue();

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("given back").isEqualTo("Backlog");
    }

    // Harm: a freed offer that took its issue is dropped once the issue is no longer free, so its
    // take is lost; or its own take is read as the issue no longer being free.
    @Test
    void aFreedOfferNoLongerFreeThatTookItsIssueGoesVoidAndOwes() {
        final Fixture f = twoFree();
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));
        f.order();
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(true)));
        f.run.freed();
        final Offered freed =
                WorkRun.placeStarts(
                                Objects.requireNonNull(f.run.work("ST1")),
                                f.store.board(),
                                f.store.work)
                        .getFirst();
        final String from = state(f, "AA2");
        f.store.current = moved(f.store.current, "AA2", "Building");
        put(f, freed, Claim.taken(Map.of("AA2", from)));

        f.run.freed();

        assertThat(offer(f, freed).status())
                .as("its own take keeps it offered")
                .isEqualTo("OFFERED");

        f.store.current =
                changed(f.store.current, "AA2", i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk()));
        f.run.freed();

        assertThat(offer(f, freed).status()).as("void, kept").isEqualTo("VOID");
        assertThat(Objects.requireNonNull(offer(f, freed).claim()).owedBack())
                .as("its take kept, owed")
                .isTrue();
    }

    // Harm: a person's own move of an issue an owed take holds is overwritten by the give-back,
    // or the person is asked about the issue a second time after answering by the move.
    @Test
    void aPersonsMoveOfAnOwedIssueLetsGoOfItSoNobodyIsAskedTwice() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, true);
        refuse(f, build);

        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Review")),
                () -> {
                    f.store.current = moved(f.store.current, "AA1", "Review");
                    return "saved";
                });

        assertThat(offer(f, build).claim()).as("the take lets go of AA1").isNull();
        final int saves = f.store.saves;

        f.run.giveBack();

        assertThat(state(f, "AA1")).as("the person's move stands").isEqualTo("Review");
        assertThat(f.store.saves).as("nothing written").isEqualTo(saves);
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("not asked again")
                .isFalse();
        assertThat(f.told).as("nothing told").noneMatch(line -> line.contains("moved since"));
    }

    // Harm: the stop made for a move gives the issue back first, so the move the person confirmed
    // is refused as changed and the run was stopped for nothing.
    @Test
    void aStopMadeForAMoveLeavesTheIssuesOfTheMoveWhereTheyStand() {
        final Fixture f = new Fixture();
        final Offered build = taken(f, false);

        f.run.stop("ST1", new ShownRun(null, null, null), () -> java.util.Set.of("AA1"));
        f.run.giveBack();

        assertThat(offer(f, build).status()).as("withdrawn").isEqualTo("VOID");
        assertThat(state(f, "AA1")).as("left for the move").isEqualTo("Building");
    }
}
