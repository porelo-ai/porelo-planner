package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A working state whose rule asks for the story's analysis or estimate makes an analysis of that
 * one story in the analysis module: its issues move to the working state with the Start, on once
 * the person accepts it, and back once it ended without that.
 */
class StoryAnalysisTest {

    private final HandedResultsTest.Stage s = new HandedResultsTest.Stage();

    private final Analyses analyses = new Analyses();

    /** The fixture's readiness check, a stage of its own. */
    private final Work readiness = s.store.work;

    StoryAnalysisTest() {
        s.store.work = asking(WorkRule.Result.ANALYSIS);
        s.run.analyses(analyses);
    }

    private static Work asking(final WorkRule.Result result) {
        return new Work(
                Map.of(
                        HandedResultsTest.WORKING,
                        new WorkRule(
                                List.of("Backlog"),
                                HandedResultsTest.DONE,
                                null,
                                null,
                                WorkRule.Per.REPOSITORY,
                                List.of("AGENT"),
                                "Analyze {story}: {issues}; {tasks}",
                                Map.of("codex", "model"),
                                Map.of(),
                                result,
                                Roles.forRule(null, result))),
                List.of());
    }

    @Test
    void aStartMovesTheIssuesAndMakesTheAnalysis() {
        // Harm: the issues stay where they came from while their story is analyzed, so the board
        // shows no work and another Start takes them; or the analysis runs as a stage task that
        // draws a key of the run's or the plan's stock.
        final Order order = s.order();

        assertThat(order.tasks()).as("no stage task offered").isEmpty();
        assertThat(order.analysis()).as("the answer names the analysis").isEqualTo("analysis-1");
        assertThat(analyses.made).as("one analysis of the one story").containsExactly("ST1:[AA1]");
        assertThat(s.store.state("AA1")).as("moved").isEqualTo(HandedResultsTest.WORKING);
        final Run run = run();
        assertThat(run.analysis()).as("the run names its analysis").isEqualTo("analysis-1");
        assertThat(run.offers()).as("nothing to start from the run's stock").isEmpty();
        assertThat(asked(run)).as("no row for an issue").isEmpty();
    }

    @Test
    void theRunStandsBeforeAnyIssueMoves() {
        // Harm: a planner stopped between the moves and the run leaves issues in the working state
        // with nothing that knows where they came from.
        final List<String> from = new ArrayList<>();
        final java.util.concurrent.CountDownLatch[] held = s.queue.holdNext();
        final java.util.concurrent.CompletableFuture<Order> start =
                java.util.concurrent.CompletableFuture.supplyAsync(s::order);
        try {
            assertThat(held[0].await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            from.addAll(Objects.requireNonNull(run().taken(), "the moves").from().values());
            assertThat(analyses.made).as("no analysis before its moves stand").isEmpty();
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        } finally {
            held[1].countDown();
        }
        start.join();

        assertThat(from).as("where the issue came from").containsExactly("Backlog");
    }

    @Test
    void theChoicesAndTheCommentReachTheAnalysis() {
        // Harm: the person chooses a model and writes a comment, and the analysis is made with the
        // rule's own values.
        final AnalysisChoices choices = choices();

        order(
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(s.store.board()),
                        null,
                        "Mind the old pages.",
                        1,
                        null,
                        null,
                        null,
                        choices));

        assertThat(analyses.choices).containsExactly(choices);
        assertThat(analyses.comments).containsExactly("Mind the old pages.");
    }

    @ParameterizedTest
    @CsvSource({"ANALYSIS, false", "ESTIMATE, true"})
    void onlyAnEstimationIsAskedForSizes(final WorkRule.Result result, final boolean sized) {
        // Harm: an analysis estimates what nobody accepted yet, or the estimation gives nothing.
        s.store.work = asking(result);

        s.order();

        assertThat(analyses.sizes).as("whether sizes are asked for").containsExactly(sized);
    }

    @Test
    void choicesForAnAnalysisDoNotFitAStage() {
        // Harm: a start into another state swallows the choices, and the person believes they hold.
        s.store.work = readiness;

        assertThatThrownBy(
                        () ->
                                order(
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(s.store.board()),
                                                null,
                                                "",
                                                1,
                                                null,
                                                null,
                                                null,
                                                choices())))
                .isInstanceOf(WorkRefusal.class)
                .extracting(refused -> ((WorkRefusal) refused).name())
                .isEqualTo("InvalidSettings");

        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void theProposalNamesTheAnalysisAndMakesNothing() {
        // Harm: the wizard shows no agent of the analysis, or opening it already makes one.
        final WorkRun.Proposed proposed = s.run.proposed("ST1", HandedResultsTest.WORKING, null);

        assertThat(Objects.requireNonNull(proposed.analysis(), "the analysis").agents())
                .extracting(StoryAnalyses.Agent::name)
                .containsExactly("alpha");
        assertThat(proposed.release().wanted()).as("its key").isEqualTo(Map.of("alpha", 1));
        assertThat(analyses.proposed).as("the order's issues alone").containsExactly("ST1:[AA1]");
        assertThat(analyses.made).as("nothing made").isEmpty();
    }

    @Test
    void theIssuesMoveOnOnlyAtTheAcceptance() {
        // Harm: the issues move on as an agent's file arrives, before the person read and
        // accepted the analysis, or never move on after it.
        s.order();

        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1"))
                .as("not accepted yet")
                .isEqualTo(HandedResultsTest.WORKING);

        analyses.accept("analysis-1");
        s.run.analysisAccepted("ST1");

        assertThat(s.store.state("AA1"))
                .as("moved to the rule's done at the acceptance")
                .isEqualTo(HandedResultsTest.DONE);
        assertThat(s.queue.groups.getLast().rules())
                .as("the rule that asked, which the plan's report names")
                .isEqualTo(java.util.Map.of("AA1", HandedResultsTest.WORKING));
        assertThat(run().taken()).as("nothing open any more").isNull();
    }

    @Test
    void aStoryOfARunningPlanStopsAtAnUnacceptedAnalysis() {
        // Harm: a plan's story whose analysis nobody accepted goes on to its next stage.
        s.run.order(
                "ST1",
                HandedResultsTest.WORKING,
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), null, "", 1, null),
                Start.into("plan-1"));

        assertThat(run().analysis()).as("the plan's story analyzed").isEqualTo("analysis-1");
        assertThat(run().offers()).as("nothing for the plan to start").isEmpty();
        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1"))
                .as("it stops at the stage")
                .isEqualTo(HandedResultsTest.WORKING);
    }

    @Test
    void aReadinessRuleStillStartsItsStage() {
        // Harm: the readiness check, which has no agents' discussion, waits for an analysis
        // nobody makes, so no issue is ever found ready.
        s.store.work = readiness;

        final Order order = s.order();

        assertThat(order.tasks()).as("the readiness task offered").hasSize(1);
        assertThat(analyses.made).as("no analysis made").isEmpty();
    }

    @Test
    void aRunThatIsNotWrittenMovesAndMakesNothing() {
        // Harm: an analysis no run names stays open, or issues stand in the working state for a
        // Start that never stood.
        s.record.refuseWrite = new IllegalStateException("record full");

        assertThatThrownBy(s::order).as("the Start refused").hasMessage("record full");

        assertThat(analyses.made).as("nothing made").isEmpty();
        assertThat(s.store.state("AA1")).as("nothing moved").isEqualTo("Backlog");
        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void refusedMovesMakeNoAnalysisAndLeaveNoRun() {
        // Harm: the tracker refuses the moves, and an analysis stands for issues nobody moved.
        s.queue.answer = refused();

        assertThatThrownBy(s::order).isInstanceOf(StoreException.Changed.class);

        assertThat(analyses.made).as("nothing made").isEmpty();
        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void aRefusedAnalysisMovesTheIssuesBack() {
        // Harm: the analysis cannot be made, and its issues stay in the working state.
        analyses.refusal = WorkRefusal.invalidSettings("No agent reads this.");

        assertThatThrownBy(s::order).hasMessageContaining("No agent reads this.");

        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void movesOfUnknownOutcomeGoBackOnceTheyLanded() {
        // Harm: the tracker's answer is lost, the Start is refused, and the issue it moved after
        // all stands in the working state forever.
        s.queue.unsettled = true;
        s.queue.failure = new StoreException.Unreadable("alpha", "no answer");
        assertThatThrownBy(s::order).isInstanceOf(StoreException.Unreadable.class);
        assertThat(run().stopped()).as("the run waits for what is unknown").isTrue();

        moved(HandedResultsTest.WORKING);
        s.queue.unsettled = false;
        restarted().analysesAccepted();

        assertThat(analyses.made).as("nothing made").isEmpty();
        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
        assertThat(s.run.work("ST1")).as("the failed Start's run gone").isNull();
    }

    @Test
    void aStoppedRunsAnalysisIsEndedAndItsIssuesGoBack() {
        // Harm: the person stops the story's work, but its analysis's agents run on, or its issues
        // stay in a state nobody works them in.
        s.order();

        s.run.stop("ST1");

        assertThat(analyses.ended).containsExactly("analysis-1");
        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
        assertThat(asked(run())).as("nobody asked").isEmpty();
    }

    @Test
    void refusedMovesBackAreTriedAgain() {
        // Harm: the tracker refuses the moves back once, and the issues stay forever.
        s.order();
        s.queue.answer = refusedForGood();
        s.run.stop("ST1");
        assertThat(s.store.state("AA1"))
                .as("the refused move")
                .isEqualTo(HandedResultsTest.WORKING);

        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved back later").isEqualTo("Backlog");
    }

    @Test
    void anIssueSomebodyMovedAwayAndBackIsTheirs() {
        // Harm: a person put the issue into the working state again for work of their own, and the
        // end of the analysis takes it out of it.
        s.store.stamps = Instant.parse("2026-01-01T00:00:00Z");
        s.order();
        moved("Backlog");
        moved(HandedResultsTest.WORKING);

        s.run.stop("ST1");

        assertThat(s.store.state("AA1")).as("left alone").isEqualTo(HandedResultsTest.WORKING);
        assertThat(run().taken()).as("nothing owed").isNull();
    }

    @Test
    void anIssueSomebodyMovedAwayIsNotMovedOn() {
        // Harm: a person took the issue out of the analysis, and the acceptance moves it on.
        s.order();
        moved("Backlog");
        analyses.accept("analysis-1");

        s.run.analysisAccepted("ST1");

        assertThat(s.store.state("AA1")).as("left alone").isEqualTo("Backlog");
    }

    @Test
    void anAcceptanceThatHasBegunWinsOverStopWork() {
        // Harm: Stop work during an acceptance moves the issues back, and the acceptance moves
        // them on: they stand where the last writer left them.
        s.order();
        analyses.accepting = true;

        s.run.stop("ST1");
        assertThat(s.store.state("AA1"))
                .as("not moved back while it is being accepted")
                .isEqualTo(HandedResultsTest.WORKING);
        analyses.accept("analysis-1");
        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved on").isEqualTo(HandedResultsTest.DONE);
    }

    @Test
    void aStartStoppedWhileItsAnalysisIsMadeLeavesNothing() {
        // Harm: Stop work arrives before the analysis exists, finds nothing to end, and the
        // analysis stands open with its issues moved.
        analyses.onMake = () -> s.run.stop("ST1");

        assertThatThrownBy(s::order)
                .isInstanceOf(WorkRefusal.class)
                .extracting(refused -> ((WorkRefusal) refused).name())
                .isEqualTo("RunChanged");

        assertThat(analyses.ended).as("ended").containsExactly("analysis-1");
        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
    }

    @Test
    void aRunWhoseAnalysisWasNeverMadeGivesItsIssuesBackAfterARestart() {
        // Harm: the planner stops between the moves and the analysis, and the story stands in the
        // working state with nothing that ever ends it.
        s.order();
        analyses.states.clear();

        restarted().analysesAccepted();

        assertThat(run().stopped()).as("the run stopped").isTrue();
        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
    }

    @Test
    void anAnalysisThatCannotBeReadMovesNothing() {
        // Harm: an unreadable analysis is taken for one that ended, and its issues go back while
        // its agents work.
        s.order();
        analyses.states.put("analysis-1", StoryAnalyses.State.UNREAD);

        s.run.analysesAccepted();

        assertThat(run().stopped()).as("the run stands").isFalse();
        assertThat(s.store.state("AA1")).isEqualTo(HandedResultsTest.WORKING);
    }

    @Test
    void anAnalysisWhoseRunIsGoneIsEnded() {
        // Harm: the agents of an analysis no run names any more work on, their result for nobody.
        s.order();
        s.record.value = new org.fuin.porelo.planner.core.work.Snapshot(9, Map.of());

        s.run.analysesAccepted();

        assertThat(analyses.ended).containsExactly("analysis-1");
    }

    @Test
    void aSecondStartIsRefusedWhileTheAnalysisIsOpen() {
        // Harm: a second Start replaces the run, and two analyses of the same issues stand.
        s.order();

        assertThatThrownBy(s::order).as("the Start").isInstanceOf(WorkRefusal.class);
        assertThatThrownBy(() -> s.run.proposed("ST1", HandedResultsTest.WORKING, null))
                .as("its proposal")
                .isInstanceOf(WorkRefusal.class)
                .extracting(refused -> ((WorkRefusal) refused).name())
                .isEqualTo("WorkNotAllowed");

        assertThat(analyses.made).as("the one analysis").hasSize(1);
        assertThat(analyses.ended).as("still open").isEmpty();
    }

    @Test
    void aStoppedStoryIsAnalyzedAnew() {
        // Harm: after Stop work the story can never be analyzed again.
        s.order();
        s.run.stop("ST1");

        s.order();

        assertThat(run().analysis()).isEqualTo("analysis-2");
        assertThat(s.store.state("AA1")).isEqualTo(HandedResultsTest.WORKING);
    }

    @Test
    void anAcceptedAnalysisStaysAcceptedWhenTheNextStartReplacesItsRun() {
        // Harm: the analysis the person accepted reads as ended once the story goes on.
        s.order();
        analyses.accept("analysis-1");
        s.run.analysisAccepted("ST1");
        moved("Backlog");

        s.order();
        s.run.analysesAccepted();

        assertThat(run().analysis()).as("a new run").isEqualTo("analysis-2");
        assertThat(analyses.ended).as("nothing ended").isEmpty();
    }

    @Test
    void aFailedMoveOfAnAcceptedAnalysisIsTriedAgainLater() {
        // Harm: the tracker refuses the moves once at the acceptance, and the story waits forever,
        // though nobody can accept the analysis again.
        s.order();
        analyses.accept("analysis-1");
        s.queue.answer = refused();
        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1"))
                .as("the refused move")
                .isEqualTo(HandedResultsTest.WORKING);

        s.run.analysesAccepted();

        assertThat(s.store.state("AA1"))
                .as("moved on at the next try")
                .isEqualTo(HandedResultsTest.DONE);
    }

    @Test
    void aRestartAfterTheAcceptanceMovesTheIssuesOn() {
        // Harm: the planner stops between the acceptance and the moves, and after its restart the
        // story waits for an acceptance that already stands.
        s.order();
        analyses.accept("analysis-1");

        restarted().analysesAccepted();

        assertThat(s.store.state("AA1"))
                .as("moved on after the restart")
                .isEqualTo(HandedResultsTest.DONE);
        assertThat(run().taken()).as("nothing open any more").isNull();
    }

    @Test
    void anIssueWhoseAnalysisThePersonRejectedStaysAtTheAcceptanceAndAtEveryLaterTry() {
        // Harm: an issue whose plan the person rejected goes on to be built without one.
        s.order();
        final String before = s.store.state("AA1");
        analyses.accept("analysis-1");
        analyses.kept.add("AA1");

        s.run.analysisAccepted("ST1");
        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("it stays").isEqualTo(before);
        assertThat(run().taken()).as("nothing open any more").isNull();
    }

    @Test
    void movesThatStoodAlreadyAreOnlyRecorded() {
        // Harm: a try after the moves stood writes them again and again.
        s.order();
        analyses.accept("analysis-1");
        moved(HandedResultsTest.DONE);
        final int groups = s.queue.groups.size();

        s.run.analysesAccepted();

        assertThat(s.queue.groups).as("nothing sent again").hasSize(groups);
        assertThat(run().taken()).as("the end recorded").isNull();
    }

    @Test
    void aRunReplacedDuringTheMovesKeepsItsOwnMoves() {
        // Harm: the moves of an accepted analysis are recorded on a run that replaced the one they
        // were written for, so the new run's own issues are never moved on or back.
        s.order();
        analyses.accept("analysis-1");
        final Run replacing = withId(run(), "replacing", "analysis-2");
        analyses.onAccepted =
                () ->
                        s.record.onLock =
                                () -> s.record.value = RunSaves.replace(s.record.value, replacing);

        s.run.analysisAccepted("ST1");

        assertThat(run().id()).as("the replacing run stands").isEqualTo("replacing");
        assertThat(run().taken()).as("its own moves kept").isNotNull();
    }

    @Test
    void anAnalysisNamesOnlyAStateItsOwnMovesTake() {
        // Harm: a separate analysis of a story whose run does other work names where that run's
        // rule leads, and the person accepts moves that never come.
        final Work analyzing = s.store.work;
        s.store.work = readiness;
        s.order();
        s.store.work = analyzing;
        assertThat(s.run.acceptedMoves("separate", List.of(), Set.of()))
                .as("another run's rule")
                .isEmpty();

        s.run.stop("ST1");
        moved("Backlog");
        assertThat(s.run.acceptedMoves("of a draft", List.of("AA1"), Set.of()))
                .as("a draft's analysis, no run asking for it")
                .containsExactly(Map.entry("AA1", HandedResultsTest.DONE));
        moved(HandedResultsTest.DONE);
        assertThat(s.run.acceptedMoves("of a draft", List.of("AA1"), Set.of()))
                .as("a draft's issue no rule takes")
                .isEmpty();
    }

    @Test
    void anAnalysisOfARunNamesTheStateItsMovesTakeWhileTheyAreOwed() {
        // Harm: the person is told of moves for issues that somebody took away since, or for an
        // analysis whose work was stopped.
        s.order();
        assertThat(s.run.acceptedMoves("analysis-1", List.of(), Set.of()))
                .containsExactly(Map.entry("AA1", HandedResultsTest.DONE));
        assertThat(s.run.acceptedMoves("analysis-1", List.of(), Set.of("AA1")))
                .as("its analysis rejected")
                .isEmpty();

        moved("Backlog");
        assertThat(s.run.acceptedMoves("analysis-1", List.of(), Set.of()))
                .as("taken away")
                .isEmpty();
    }

    @Test
    void anAcceptanceOverABoardReadInPartKeepsWhatItMoves() {
        // Harm: a repository cannot be read as the person accepts, and its issues stay in the
        // working state for good, since the run forgot that they are still to be moved.
        s.order();
        analyses.accept("analysis-1");
        final Board whole = s.store.current;
        s.store.current = withoutIssues(whole);
        s.run.analysisAccepted("ST1");
        assertThat(run().taken()).as("still to be moved").isNotNull();

        s.store.current = whole;
        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved on").isEqualTo(HandedResultsTest.DONE);
    }

    @Test
    void aPollAfterARestartOverABoardReadInPartKeepsWhatItMoves() {
        // Harm: the planner starts again while a repository cannot be read, and the first poll
        // forgets the moves of an acceptance that stands.
        s.order();
        analyses.accept("analysis-1");
        final Board whole = s.store.current;
        s.store.current = withoutIssues(whole);
        final WorkRun restarted = restarted();
        restarted.analysesAccepted();

        s.store.current = whole;
        restarted.analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved on").isEqualTo(HandedResultsTest.DONE);
    }

    @Test
    void aFailedStartWhoseMovesBackAreRefusedGivesTheEarlierRunBackLater() {
        // Harm: the tracker refuses the moves back of a Start that failed, and the story's earlier
        // run, with its readings, is gone for good.
        final Run earlier = earlierRun();
        failedStartOwingItsMoves();
        assertThat(run().id()).as("the failed run stands").isNotEqualTo(earlier.id());

        restarted().analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
        assertThat(run()).as("the earlier run").isEqualTo(earlier);
    }

    @Test
    void aFailedStartWhoseMovesBackAreRefusedLeavesNoRunLater() {
        // Harm: a Start that failed over no run leaves a stopped one that nobody ordered.
        failedStartOwingItsMoves();

        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void aSecondFailedStartStillGivesTheEarlierRunBack() {
        // Harm: a new Start replaces the failed run and fails as well, and the story is left with
        // the failed run instead of the one before both.
        final Run earlier = earlierRun();
        failedStartOwingItsMoves();
        s.queue.answer = refused();
        assertThatThrownBy(s::order).isInstanceOf(RuntimeException.class);

        s.run.analysesAccepted();

        assertThat(run()).as("the earlier run").isEqualTo(earlier);
    }

    @Test
    void textChangedWhileTheIssuesMoveRefusesTheStart() {
        // Harm: somebody edits an issue while the Start moves it, and the agents analyze a text
        // the person never saw.
        final java.util.concurrent.CountDownLatch[] held = s.queue.holdNext();
        final java.util.concurrent.CompletableFuture<Order> start =
                java.util.concurrent.CompletableFuture.supplyAsync(s::order);
        try {
            assertThat(held[0].await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            s.store.current = withText(s.store.current, "Another text.");
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        } finally {
            held[1].countDown();
        }

        assertThatThrownBy(start::join).hasCauseInstanceOf(StoreException.Changed.class);
        assertThat(analyses.made).as("nothing made").isEmpty();
        assertThat(s.store.state("AA1")).as("moved back").isEqualTo("Backlog");
    }

    @Test
    void anOrderSendingTheProposalsEmptyRepositoriesBackStarts() {
        // Harm: a caller sends back the empty list the proposal gave it, and the Start is refused
        // for a repository the proposal never named.
        final WorkOrder.Decision empty =
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), List.of(), "", 1, null);

        assertThat(order(empty).analysis()).isEqualTo("analysis-1");
    }

    @Test
    void aStageOrderWithoutItsRepositoriesIsStillRefused() {
        // Harm: a stage whose proposal names a repository starts with choices the person sent
        // away.
        s.store.work = readiness;
        final WorkOrder.Decision empty =
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), List.of(), "", 1, null);

        assertThatThrownBy(() -> order(empty)).isInstanceOf(WorkRefusal.class);
    }

    @Test
    void movesNotWrittenAreToldWithTheirCause() {
        // Harm: the log says "Refused" alone, and nobody can tell what keeps the issues where they
        // are.
        s.order();
        analyses.accept("analysis-1");
        s.queue.answer = refusedForGood();
        s.run.analysisAccepted("ST1");
        assertThat(s.told).as("moves on").anyMatch(line -> line.contains("no access"));
        s.told.clear();
        analyses.states.put("analysis-1", StoryAnalyses.State.ENDED);

        s.queue.answer = new CommandOutcome.Held(List.of(), List.of(), "The project stays busy.");
        s.run.analysesAccepted();

        assertThat(s.told).as("moves back").anyMatch(line -> line.contains("stays busy"));
    }

    /** A run of the story whose analysis was accepted, its issue back in the backlog since. */
    private Run earlierRun() {
        s.order();
        analyses.accept("analysis-1");
        s.run.analysisAccepted("ST1");
        moved("Backlog");
        return run();
    }

    /** A Start whose analysis cannot be made and whose moves back the tracker refuses once. */
    private void failedStartOwingItsMoves() {
        analyses.onMake =
                () -> {
                    s.queue.answer = refusedForGood();
                    throw WorkRefusal.invalidSettings("No agent reads this.");
                };
        assertThatThrownBy(s::order).hasMessageContaining("No agent reads this.");
        assertThat(s.store.state("AA1")).as("not back").isEqualTo(HandedResultsTest.WORKING);
    }

    /** The board as read while the repository of its issues cannot be. */
    private static Board withoutIssues(final Board board) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                List.of(),
                board.repositories(),
                List.of("alpha could not be read"),
                board.tracked());
    }

    /** The board with another text of its issue. */
    private static Board withText(final Board board, final String text) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().map(issue -> withText(issue, text)).toList(),
                board.repositories(),
                board.faults(),
                board.tracked());
    }

    private static Issue withText(final Issue issue, final String text) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                issue.parent(),
                issue.link(),
                text,
                issue.worker(),
                issue.risk(),
                issue.estimate(),
                issue.minutes(),
                issue.priority(),
                issue.warnings(),
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created(),
                issue.plan(),
                issue.names());
    }

    private Order order(final WorkOrder.Decision decision) {
        return s.run.order("ST1", HandedResultsTest.WORKING, decision, Start.NONE);
    }

    private Run run() {
        return Objects.requireNonNull(s.run.work("ST1"), "the run");
    }

    /** The planner started again over the same record, board and analyses. */
    private WorkRun restarted() {
        final WorkRun restarted =
                new WorkRun(
                        s.store,
                        s.store.rules,
                        s.record,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                        s.told::add,
                        s.queue);
        restarted.analyses(analyses);
        restarted.opened();
        return restarted;
    }

    /** Moves the issue as somebody beside the planner does. */
    private void moved(final String state) {
        s.store.save(
                s.store.board().revision(),
                new Writes(Map.of("AA1", state), Map.of(), Map.of(), Map.of(), Map.of(), Map.of()));
    }

    private static CommandOutcome refused() {
        return new CommandOutcome.Refused(
                new Command.Comment("c1", "AA1", "x"),
                new StoreException.Changed(List.of("AA1")),
                List.of(),
                List.of());
    }

    /** Moves the tracker refused for a reason another try at once does not change. */
    private static CommandOutcome refusedForGood() {
        return new CommandOutcome.Refused(
                new Command.Comment("c1", "AA1", "x"),
                new StoreException.NotSavable("AA1", "no access"),
                List.of(),
                List.of());
    }

    private static AnalysisChoices choices() {
        return new AnalysisChoices(
                List.of(new AnalysisChoices.Agent("alpha", "codex", "other", "high")), 3, 5000);
    }

    /** The run with another id and analysis, as a new order of the story leaves it. */
    private static Run withId(final Run run, final String id, final String analysis) {
        return new Run(
                id,
                run.plan(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack(),
                run.waitedFor(),
                run.seenDone(),
                run.issue(),
                run.lastReleaseEnd(),
                analysis,
                run.taken(),
                run.failed());
    }

    /** The issues of a run that ask the person. */
    private static List<String> asked(final Run run) {
        final List<String> asked = new ArrayList<>();
        run.issues()
                .forEach(
                        (id, progress) -> {
                            if (progress.needsYou()) {
                                asked.add(id);
                            }
                        });
        return asked;
    }

    /** The analysis module as the app runs it, its analyses made and accepted by name. */
    private static final class Analyses implements StoryAnalyses {
        final List<String> made = new ArrayList<>();
        final List<String> proposed = new ArrayList<>();
        final List<@Nullable AnalysisChoices> choices = new ArrayList<>();
        final List<String> comments = new ArrayList<>();
        final List<Boolean> sizes = new ArrayList<>();
        final List<String> ended = new ArrayList<>();
        final Set<String> kept = new HashSet<>();
        final Map<String, State> states = new LinkedHashMap<>();
        private int checked;

        /** Whether an acceptance has begun, which an end waits for. */
        boolean accepting;

        /** Thrown by the next make, once. */
        @Nullable RuntimeException refusal;

        /** Runs at the next make, once. */
        @Nullable Runnable onMake;

        /** Runs once at the next question whether an analysis is accepted. */
        @Nullable Runnable onAccepted;

        void accept(final String id) {
            accepting = false;
            states.put(id, State.ACCEPTED);
        }

        @Override
        public Proposal proposed(final String story, final List<String> issues) {
            proposed.add(story + ":" + issues);
            return new Proposal(
                    List.of(
                            new Agent(
                                    "alpha",
                                    false,
                                    List.of("alpha"),
                                    false,
                                    "codex",
                                    "model",
                                    null,
                                    List.of(new Offered("codex", "model")))),
                    2,
                    1000);
        }

        @Override
        public String checked(
                final String story,
                final List<String> issues,
                final @Nullable AnalysisChoices given) {
            checked++;
            return "analysis-" + checked;
        }

        @Override
        public void make(
                final String id,
                final String story,
                final List<String> issues,
                final @Nullable AnalysisChoices given,
                final String comment,
                final boolean sized) {
            final RuntimeException refused = refusal;
            if (refused != null) {
                refusal = null;
                throw refused;
            }
            made.add(story + ":" + issues);
            choices.add(given);
            comments.add(comment);
            sizes.add(sized);
            final Runnable hook = onMake;
            onMake = null;
            if (hook != null) {
                hook.run();
            }
            states.put(id, State.OPEN);
        }

        @Override
        public State state(final String id) {
            return states.getOrDefault(id, State.NONE);
        }

        @Override
        public Set<String> ofRuns() {
            final Set<String> open = new TreeSet<>();
            states.forEach(
                    (id, state) -> {
                        if (state == State.OPEN) {
                            open.add(id);
                        }
                    });
            return open;
        }

        @Override
        public void end(final String id) {
            ended.add(id);
            if (!accepting) {
                states.put(id, State.ENDED);
            }
        }

        @Override
        public boolean accepted(final String id) {
            final Runnable hook = onAccepted;
            if (hook != null) {
                onAccepted = null;
                hook.run();
            }
            return state(id) == State.ACCEPTED;
        }

        @Override
        public Set<String> kept(final String id) {
            return kept;
        }
    }
}
