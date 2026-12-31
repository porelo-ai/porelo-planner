package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * A working state whose rule asks for the story's analysis or estimate makes an analysis of that
 * one story in the analysis module, and its issues move on only once the person accepts it.
 */
class StoryAnalysisTest {

    private final HandedResultsTest.Stage s = new HandedResultsTest.Stage();

    private final Analyses analyses = new Analyses();

    /** The fixture's readiness check, a stage of its own. */
    private final Work readiness = s.store.work;

    StoryAnalysisTest() {
        s.store.work =
                new Work(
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
                                        WorkRule.Result.ANALYSIS,
                                        Roles.forRule(null, WorkRule.Result.ANALYSIS))),
                        List.of());
        s.run.analyses(analyses);
    }

    @Test
    void aStorysAnalysisRuleMakesAnAnalysisThatWaitsForItsKeys() {
        // Harm: the story's analysis runs as a stage task that draws a key of the run's or the
        // plan's stock, or starts before the person released its own keys.
        final Order order = s.order();

        assertThat(order.tasks()).as("no stage task offered").isEmpty();
        assertThat(analyses.made).as("one analysis of the one story").containsExactly("ST1:[AA1]");
        final Run run = Objects.requireNonNull(s.run.work("ST1"), "the run");
        assertThat(run.analysis()).as("the run names its analysis").isEqualTo("analysis-1");
        assertThat(run.offers()).as("nothing to start from the run's stock").isEmpty();
        assertThat(waiting(run)).as("one row under Needs you").containsExactly("AA1");
        assertThat(s.store.state("AA1")).as("nothing moved before the start").isEqualTo("Backlog");
    }

    @Test
    void theIssuesMoveOnOnlyAtTheAcceptance() {
        // Harm: the issues move on as an agent's file arrives, before the person read and
        // accepted the analysis, or never move on after it.
        s.order();

        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1")).as("not accepted yet").isEqualTo("Backlog");

        analyses.accepted.add("analysis-1");
        s.run.analysisAccepted("ST1");

        assertThat(s.store.state("AA1"))
                .as("moved to the rule's done at the acceptance")
                .isEqualTo(HandedResultsTest.DONE);
        assertThat(waiting(Objects.requireNonNull(s.run.work("ST1"), "the run")))
                .as("nobody asked any more")
                .isEmpty();
    }

    @Test
    void aStoryOfARunningPlanStopsAtAnUnacceptedAnalysis() {
        // Harm: a plan's story whose analysis nobody accepted goes on to its next stage, or stands
        // still with nothing that tells the person why.
        s.run.order(
                "ST1",
                HandedResultsTest.WORKING,
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), null, "", 1, null),
                Start.into("plan-1"));

        final Run run = Objects.requireNonNull(s.run.work("ST1"), "the run");
        assertThat(run.analysis()).as("the plan's story analyzed").isEqualTo("analysis-1");
        assertThat(run.offers()).as("nothing for the plan to start").isEmpty();
        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1")).as("it stops at the stage").isEqualTo("Backlog");
        assertThat(waiting(Objects.requireNonNull(s.run.work("ST1"), "the run")))
                .as("one row under Needs you")
                .containsExactly("AA1");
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
    void anAnalysisMadeForARunThatIsNotWrittenIsEnded() {
        // Harm: an analysis no run names stays open, its keys released and its agents started
        // for a Start that never stood.
        analyses.onMake = () -> s.record.refuseWrite = new IllegalStateException("record full");

        assertThatThrownBy(s::order).as("the Start refused").hasMessage("record full");

        assertThat(analyses.made).as("made").hasSize(1);
        assertThat(analyses.ended).as("and ended").containsExactly("analysis-1");
        assertThat(s.run.work("ST1")).as("no run").isNull();
    }

    @Test
    void aSecondStartThatReplacesTheRunEndsItsAnalysis() {
        // Harm: the replaced run's analysis runs on beside the new one, its agents writing to
        // issues nobody waits on.
        s.order();
        final Run first = halted();

        s.run.order(
                "ST1",
                HandedResultsTest.WORKING,
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), null, "", 1, null),
                new Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1", "SAVE_REFUSED", first.id())));

        assertThat(Objects.requireNonNull(s.run.work("ST1"), "the new run").analysis())
                .isEqualTo("analysis-2");
        assertThat(analyses.ended).as("the first ended").containsExactly("analysis-1");
    }

    @Test
    void anAcceptedAnalysisStaysAcceptedWhenTheNextStartReplacesItsRun() {
        // Harm: the analysis the person accepted reads as ended once the story goes on.
        s.order();
        analyses.accepted.add("analysis-1");
        halted();

        s.run.order(
                "ST1",
                HandedResultsTest.WORKING,
                new WorkOrder.Decision("AGENT", Basis.of(s.store.board()), null, "", 1, null),
                new Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1",
                                "SAVE_REFUSED",
                                Objects.requireNonNull(s.run.work("ST1")).id())));

        assertThat(analyses.ended).as("nothing ended").isEmpty();
    }

    @Test
    void aStoppedRunsAnalysisIsEnded() {
        // Harm: the person stops the story's work, but its analysis's agents run on.
        s.order();

        s.run.stop("ST1");

        assertThat(analyses.ended).containsExactly("analysis-1");
    }

    /** The story's run halted, as a refused save leaves it, for a new Start. */
    private Run halted() {
        final Run run = Objects.requireNonNull(s.run.work("ST1"), "the run");
        final Draft draft = new Draft(run);
        draft.halted = true;
        draft.progress.replaceAll((id, progress) -> progress.attention("SAVE_REFUSED"));
        s.record.value = RunSaves.replace(s.record.value, draft.freeze());
        return Objects.requireNonNull(s.run.work("ST1"), "the halted run");
    }

    @Test
    void aFailedMoveOfAnAcceptedAnalysisIsTriedAgainLater() {
        // Harm: the tracker refuses the moves once at the acceptance, and the story waits for the
        // person forever, though nobody can accept the analysis again.
        s.order();
        analyses.accepted.add("analysis-1");
        s.queue.answer =
                new CommandOutcome.Refused(
                        new Command.Comment("c1", "AA1", "x"),
                        new StoreException.Changed(List.of("AA1")),
                        List.of(),
                        List.of());
        s.run.analysisAccepted("ST1");
        assertThat(s.store.state("AA1")).as("the refused move").isEqualTo("Backlog");

        s.run.analysesAccepted();

        assertThat(s.store.state("AA1"))
                .as("moved on at the next try")
                .isEqualTo(HandedResultsTest.DONE);
        assertThat(waiting(Objects.requireNonNull(s.run.work("ST1"), "the run")))
                .as("nobody asked any more")
                .isEmpty();
    }

    @Test
    void aRestartAfterTheAcceptanceMovesTheIssuesOn() {
        // Harm: the planner stops between the acceptance and the moves, and after its restart the
        // story waits for an acceptance that already stands.
        s.order();
        analyses.accepted.add("analysis-1");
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

        restarted.analysesAccepted();

        assertThat(s.store.state("AA1"))
                .as("moved on after the restart")
                .isEqualTo(HandedResultsTest.DONE);
        assertThat(waiting(Objects.requireNonNull(restarted.work("ST1"), "the run")))
                .as("nobody asked any more")
                .isEmpty();
    }

    @Test
    void anIssueWhoseAnalysisThePersonRejectedStaysAtTheAcceptanceAndAtEveryLaterTry() {
        // Harm: an issue whose plan the person rejected goes on to be built without one.
        s.order();
        analyses.accepted.add("analysis-1");
        analyses.kept.add("AA1");

        s.run.analysisAccepted("ST1");
        s.run.analysesAccepted();

        assertThat(s.store.state("AA1")).as("it stays").isEqualTo("Backlog");
        assertThat(waiting(Objects.requireNonNull(s.run.work("ST1"), "the run")))
                .as("nobody is asked to accept the accepted analysis again")
                .isEmpty();
    }

    @Test
    void movesThatStoodAlreadyAreOnlyRecorded() {
        // Harm: a try after the moves stood writes them again, or the run keeps asking the person
        // because there was nothing left to move.
        s.order();
        analyses.accepted.add("analysis-1");
        s.store.save(
                s.store.board().revision(),
                new Writes(
                        Map.of("AA1", HandedResultsTest.DONE),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of()));
        final int groups = s.queue.groups.size();

        s.run.analysesAccepted();

        assertThat(s.queue.groups).as("nothing sent again").hasSize(groups);
        assertThat(waiting(Objects.requireNonNull(s.run.work("ST1"), "the run")))
                .as("the progress recorded")
                .isEmpty();
    }

    @Test
    void aRunReplacedDuringTheMovesKeepsItsOwnWait() {
        // Harm: the moves of an accepted analysis are recorded on a run that replaced the one
        // they were written for, so the new run's own analysis is passed over.
        s.order();
        analyses.accepted.add("analysis-1");
        final Run old = Objects.requireNonNull(s.run.work("ST1"), "the run");
        final Run replacing = withId(old, "replacing", "analysis-2");
        analyses.onAccepted =
                () ->
                        s.record.onLock =
                                () -> s.record.value = RunSaves.replace(s.record.value, replacing);

        s.run.analysisAccepted("ST1");

        final Run now = Objects.requireNonNull(s.run.work("ST1"), "the run");
        assertThat(now.id()).as("the replacing run stands").isEqualTo("replacing");
        assertThat(waiting(now)).as("its own wait kept").containsExactly("AA1");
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
                analysis);
    }

    /** The issues of a run that ask the person to start or accept its analysis. */
    private static List<String> waiting(final Run run) {
        final List<String> asked = new ArrayList<>();
        run.issues()
                .forEach(
                        (id, progress) -> {
                            if (progress.needsYou()
                                    && progress.reason().equals(StoryAnalyses.WAITS)) {
                                asked.add(id);
                            }
                        });
        return asked;
    }

    /** The analysis module as the app runs it, its analyses made and accepted by name. */
    private static final class Analyses implements StoryAnalyses {
        final List<String> made = new ArrayList<>();
        final Set<String> accepted = new HashSet<>();
        final List<String> ended = new ArrayList<>();
        final Set<String> kept = new HashSet<>();

        /** Runs at the next make, once. */
        @org.jspecify.annotations.Nullable Runnable onMake;

        /** Runs once at the next question whether an analysis is accepted. */
        @org.jspecify.annotations.Nullable Runnable onAccepted;

        @Override
        public String make(
                final String story, final List<String> issues, final Map<String, String> seen) {
            made.add(story + ":" + issues);
            final Runnable hook = onMake;
            onMake = null;
            if (hook != null) {
                hook.run();
            }
            return "analysis-" + made.size();
        }

        @Override
        public void end(final String id) {
            ended.add(id);
        }

        @Override
        public boolean accepted(final String id) {
            final Runnable hook = onAccepted;
            if (hook != null) {
                onAccepted = null;
                hook.run();
            }
            return accepted.contains(id);
        }

        @Override
        public Set<String> kept(final String id) {
            return kept;
        }
    }
}
