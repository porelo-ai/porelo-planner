package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.fuin.porelo.planner.core.ReadingCycle.Choice;
import org.fuin.porelo.planner.core.ReadingCycle.Counted;
import org.fuin.porelo.planner.core.ReadingCycle.Next;
import org.fuin.porelo.planner.core.ReadingCycle.Rounds;
import org.fuin.porelo.planner.core.WorkEnds.Finding;
import org.fuin.porelo.planner.core.WorkEnds.Read;
import org.fuin.porelo.planner.core.WorkEnds.Severity;
import org.junit.jupiter.api.Test;

/** An issue's readings counted against its limit, and the operator's three choices at it. */
class ReadingCycleTest {

    private static final Read BLOCKING =
            new Read(List.of(new Finding(1, Severity.BLOCKING, null, null, "broken")));

    private static final Read NOTES =
            new Read(List.of(new Finding(1, Severity.NOTE, null, null, "a word")));

    @Test
    void everyReadingWithBlockingFindingsStopsForAChoice() {
        // A count that went on to the rework would spend the person's agents outside a plan too.
        final Counted first = ReadingCycle.count(Rounds.start(2), BLOCKING);
        assertThat(first.next()).as("a reading left still stops").isEqualTo(Next.STOP);
        assertThat(first.rounds()).as("stopped at one of two").isEqualTo(new Rounds(1, 2, true));
        assertThat(ReadingCycle.stopReason(first.rounds()))
                .as("below the limit the findings are why")
                .isEqualTo("BLOCKING_FINDINGS");
        assertThatThrownBy(() -> ReadingCycle.count(first.rounds(), NOTES))
                .as("no reading ends while the operator decides")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aReworkBelowTheLimitKeepsTheRoundsSoTheNextBlockingReadingStopsAtTheLimit() {
        // A rework that granted readings would let reading and rework run past the person's limit.
        final Rounds stopped = ReadingCycle.count(Rounds.start(2), BLOCKING).rounds();
        final Counted rework =
                ReadingCycle.choose(
                        stopped, 1, Choice.REWORK, "", BLOCKING.findings(), false, true);
        assertThat(rework.rounds())
                .as("the rounds stand as they were")
                .isEqualTo(new Rounds(1, 2, false));

        final Counted again = ReadingCycle.count(rework.rounds(), BLOCKING);
        assertThat(again.next()).as("the next blocking reading stops again").isEqualTo(Next.STOP);
        assertThat(ReadingCycle.stopReason(again.rounds()))
                .as("at the limit the limit is why")
                .isEqualTo("ROUND_LIMIT");
    }

    @Test
    void aReworkNeedsNoWordsOnlyWhenTheSavedFindingsBlock() {
        // A rework without words or blocking findings would start an agent with nothing to fix.
        final Rounds stopped = new Rounds(1, 2, true);
        assertThat(
                        ReadingCycle.choose(
                                        stopped,
                                        1,
                                        Choice.REWORK,
                                        "",
                                        BLOCKING.findings(),
                                        false,
                                        true)
                                .next())
                .as("blocking findings go with the rework")
                .isEqualTo(Next.REWORK);
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        stopped,
                                        1,
                                        Choice.REWORK,
                                        " ",
                                        NOTES.findings(),
                                        false,
                                        true))
                .as("notes alone give a rework nothing to fix")
                .hasMessage("ReworkNeedsWords");
    }

    @Test
    void notesOrNoFindingsReachReviewEvenOnTheLastReading() {
        // A clean last reading held for the operator would stop work that is done.
        final Rounds last = new Rounds(1, 2, false);
        assertThat(ReadingCycle.count(last, NOTES).next()).as("notes").isEqualTo(Next.REVIEW);
        assertThat(ReadingCycle.count(last, new Read(List.of())).next())
                .as("nothing found")
                .isEqualTo(Next.REVIEW);
    }

    @Test
    void theStartingLimitIsBounded() {
        // An unbounded limit would let a story's work read and rework without end.
        assertThat(Rounds.start(ReadingCycle.MOST_START).roundsMost()).as("the most").isEqualTo(10);
        assertThatThrownBy(() -> Rounds.start(ReadingCycle.MOST_START + 1)).as("one more");
        assertThatThrownBy(() -> Rounds.start(0)).as("none");
    }

    @Test
    void theThreeChoicesAtTheLimit() {
        // A choice counted as a reading, or one granting nothing, would stop the issue again at
        // once.
        final Rounds stopped = new Rounds(2, 2, true);
        final Counted review =
                ReadingCycle.choose(stopped, 2, Choice.REVIEW_ANYWAY, "", List.of(), false, true);
        assertThat(review.next()).as("review anyway").isEqualTo(Next.REVIEW);
        assertThat(review.rounds()).as("nothing counted").isEqualTo(new Rounds(2, 2, false));

        final Counted more =
                ReadingCycle.choose(stopped, 2, Choice.ONE_MORE_ROUND, "", List.of(), false, true);
        assertThat(more.next()).as("one more reading").isEqualTo(Next.READ);
        assertThat(more.rounds())
                .as("one more allowed, none counted yet")
                .isEqualTo(new Rounds(2, 3, false));

        final Counted rework =
                ReadingCycle.choose(
                        stopped, 2, Choice.REWORK, "Fix the parser.", List.of(), false, true);
        assertThat(rework.next()).as("rework").isEqualTo(Next.REWORK);
        assertThat(rework.rounds()).as("one more allowed").isEqualTo(new Rounds(2, 3, false));
    }

    @Test
    void aChoiceOnAReadingNotStoppedOrOnAnOldRoundOrAReworkWithoutWordsIsRefused() {
        // A stale or doubled choice would grant readings twice or rework without the person's
        // words.
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        new Rounds(1, 2, false),
                                        1,
                                        Choice.REVIEW_ANYWAY,
                                        "",
                                        List.of(),
                                        false,
                                        true))
                .as("not stopped")
                .hasMessage("ReadingNotStopped");
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        new Rounds(3, 3, true),
                                        2,
                                        Choice.ONE_MORE_ROUND,
                                        "",
                                        List.of(),
                                        false,
                                        true))
                .as("an old round")
                .hasMessage("ReadingRoundChanged");
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        new Rounds(2, 2, true),
                                        2,
                                        Choice.REWORK,
                                        "  ",
                                        NOTES.findings(),
                                        false,
                                        true))
                .as("no words")
                .hasMessage("ReworkNeedsWords");
        final Rounds most = new Rounds(Integer.MAX_VALUE, Integer.MAX_VALUE, true);
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        most,
                                        Integer.MAX_VALUE,
                                        Choice.ONE_MORE_ROUND,
                                        "",
                                        List.of(),
                                        false,
                                        true))
                .as("no grant past the largest count")
                .hasMessage("ReadingRoundChanged");
    }

    @Test
    void aReadingWhoseFindingsCouldNotBeReadRefusesAReworkEvenWithWords() {
        // Harm: a rework started with nothing to work from.
        final Rounds stopped = new Rounds(0, 2, true);
        assertThatThrownBy(
                        () ->
                                ReadingCycle.choose(
                                        stopped,
                                        0,
                                        Choice.REWORK,
                                        "Fix it anyway.",
                                        List.of(),
                                        true,
                                        true))
                .as("no findings to rework")
                .hasMessage("ReworkNeedsFindings");
        assertThat(
                        ReadingCycle.choose(
                                stopped, 0, Choice.ONE_MORE_ROUND, "", List.of(), true, true))
                .as("it is read again, with no round counted")
                .isEqualTo(new Counted(new Rounds(0, 2, false), Next.READ));
    }

    @Test
    void oneMoreRoundReworksTheBlockingFindingsWhereTheRulesNameARework() {
        // Harm: one more round reads the same work again and finds the same again.
        final Rounds stopped = new Rounds(2, 2, true);
        assertThat(
                        ReadingCycle.choose(
                                stopped,
                                2,
                                Choice.ONE_MORE_ROUND,
                                "",
                                BLOCKING.findings(),
                                false,
                                true))
                .as("reworked, and its reading allowed")
                .isEqualTo(new Counted(new Rounds(2, 3, false), Next.REWORK));
        assertThat(
                        ReadingCycle.choose(
                                        stopped,
                                        2,
                                        Choice.ONE_MORE_ROUND,
                                        "",
                                        BLOCKING.findings(),
                                        false,
                                        false)
                                .next())
                .as("read again where no rework can be made")
                .isEqualTo(Next.READ);
    }
}
