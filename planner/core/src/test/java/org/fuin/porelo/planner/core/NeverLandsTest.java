package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecord.End;
import org.fuin.porelo.planner.core.work.Ended;
import org.junit.jupiter.api.Test;

/** Which ended offers can no longer land, so the follower stops reading for them. */
class NeverLandsTest {

    private static final Instant START = Instant.parse("2026-11-10T08:00:00Z");

    private static final Instant SINCE = START.minusSeconds(300);

    private static final NextStep.Landing LANDING =
            new NextStep.Landing("porelo/t1", "refs/porelo/landed/t1/b", "origin/landed/t1/b", "a");

    private static TaskRecord record(final End end, final List<NextStep.Landing> landed) {
        final TaskRecord bare =
                new TaskRecord(
                        "t1",
                        "t1",
                        "example",
                        null,
                        List.of(),
                        START,
                        START.plusSeconds(60),
                        end,
                        List.of(),
                        "key");
        return landed == null
                ? bare
                : bare.withClosing(
                        new TaskRecord.Closing(
                                new Ended(
                                        START.plusSeconds(60).toString(),
                                        end == End.DONE,
                                        "",
                                        "answer",
                                        0),
                                landed));
    }

    // Harm: an ended offer whose task failed keeps every later read of Porelo's records wide.
    @Test
    void anOfferWhoseRecordEndedOtherThanDoneNeverLandsAndSaysWhy() {
        for (final End end : List.of(End.FAILED, End.STOPPED, End.REMOVED)) {
            assertThat(NeverLands.why(record(end, null), true, SINCE, START))
                    .as("a record that ended %s leaves nothing to land", end)
                    .isNotNull()
                    .contains(end.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    // Harm: work that waits at the gate is dropped from the read, so its landing is never taken.
    @Test
    void anOfferWhoseWorkWaitsAtTheGateStillMayLand() {
        assertThat(NeverLands.why(record(End.DONE, List.of()), true, SINCE, START))
                .as("a push kept at the gate lands when the person approves it")
                .isNull();
    }

    // Harm: an offer that ended done with nothing at the gate keeps every read wide for ever.
    @Test
    void anOfferThatEndedDoneWithNoLandingAndNothingAtTheGateNeverLands() {
        assertThat(NeverLands.why(record(End.DONE, List.of()), false, SINCE, START))
                .as("a closing naming no landing and no push waiting")
                .isNotNull();
    }

    // Harm: an end not yet written into the record is taken for one that never lands.
    @Test
    void anOfferWhoseRecordHoldsNoClosingYetStillMayLand() {
        assertThat(NeverLands.why(record(End.DONE, null), false, SINCE, START))
                .as("the closing is written after the end")
                .isNull();
    }

    // Harm: a landing already written is taken for none and its readers never come.
    @Test
    void anOfferWhoseRecordNamesALandingNeverCallsItSettled() {
        assertThat(NeverLands.why(record(End.DONE, List.of(LANDING)), false, SINCE, START))
                .as("the landing is the end of the wait")
                .isNull();
    }

    // Harm: a record Porelo no longer keeps holds the read window open for as long as we run.
    @Test
    void anOfferWhoseRecordIsMissingFromAReadCoveringItsStartIsGone() {
        assertThat(NeverLands.why(null, true, SINCE, START))
                .as("a read from before the start that holds no record")
                .isNotNull();
    }

    // Harm: a read that began after the offer's start cannot tell gone from not yet in the read.
    @Test
    void aReadThatDoesNotCoverTheOffersStartSettlesNothing() {
        assertThat(NeverLands.why(null, true, START.plusSeconds(1), START))
                .as("a record missing from a read that began later says nothing")
                .isNull();
    }
}
