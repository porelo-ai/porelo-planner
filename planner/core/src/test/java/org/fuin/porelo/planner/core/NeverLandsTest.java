package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecord.End;
import org.fuin.porelo.planner.core.work.Ended;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Which ended offers can no longer land, so the follower stops reading for them. */
class NeverLandsTest {

    private static final Instant START = Instant.parse("2026-11-10T08:00:00Z");

    private static final Instant SINCE = START.minusSeconds(300);

    private static final NextStep.Landing LANDING =
            new NextStep.Landing("porelo/t1", "refs/porelo/landed/t1/b", "origin/landed/t1/b", "a");

    private static TaskRecord record(final End end, final List<NextStep.Landing> landed) {
        return record(end, landed, Role.Workspace.OWN);
    }

    private static TaskRecord record(
            final End end,
            final List<NextStep.Landing> landed,
            final Role.@Nullable Workspace workspace) {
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
                        workspace,
                        null,
                        null,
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
            assertThat(NeverLands.why(record(end, null), Roles.AUTHOR, SINCE, START))
                    .as("a record that ended %s leaves nothing to land", end)
                    .isNotNull()
                    .contains(end.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    // Harm: a task with no gate of its own that ended done keeps every read wide for ever.
    @Test
    void aTaskWithoutAGateOfItsOwnThatEndedDoneWithNoLandingNeverLands() {
        for (final Role.Workspace workspace :
                List.of(
                        Role.Workspace.FOREIGN,
                        Role.Workspace.READ_ONLY,
                        Role.Workspace.ALL_REPOSITORIES,
                        Role.Workspace.NONE)) {
            assertThat(
                            NeverLands.why(
                                    record(End.DONE, List.of(), workspace),
                                    Roles.AUTHOR,
                                    SINCE,
                                    START))
                    .as("a %s task has no push of its own to land", workspace)
                    .isNotNull();
        }
    }

    // Harm: an author's push still waiting at its gate after its readers ended is settled as never
    // landing, and its
    // landing is never taken.
    @Test
    void aTaskWithAGateOfItsOwnThatEndedDoneWithNothingLandedYetStillMayLand() {
        assertThat(
                        NeverLands.why(
                                record(End.DONE, List.of(), Role.Workspace.OWN),
                                Roles.AUTHOR,
                                SINCE,
                                START))
                .as("its push may wait at its gate, place or no place")
                .isNull();
        assertThat(NeverLands.why(record(End.DONE, List.of(), null), Roles.AUTHOR, SINCE, START))
                .as("a record that names no workspace may have a gate")
                .isNull();
    }

    // Harm: a reader that ended keeps its plan's keys and every later read of Porelo's records
    // waiting for a landing it has no right to push for.
    @Test
    void aReaderInAWorkspaceOfItsOwnThatEndedDoneNeverLandsForItHoldsNoPush() {
        assertThat(
                        NeverLands.why(
                                record(End.DONE, List.of(), Role.Workspace.OWN),
                                Roles.READER,
                                SINCE,
                                START))
                .as("no right to push, so nothing waits at its gate")
                .isNotNull();
    }

    // Harm: an end not yet written into the record is taken for one that never lands.
    @Test
    void anOfferWhoseRecordHoldsNoClosingYetStillMayLand() {
        assertThat(NeverLands.why(record(End.DONE, null), Roles.AUTHOR, SINCE, START))
                .as("the closing is written after the end")
                .isNull();
    }

    // Harm: a landing already written is taken for none and its readers never come.
    @Test
    void anOfferWhoseRecordNamesALandingNeverCallsItSettled() {
        assertThat(NeverLands.why(record(End.DONE, List.of(LANDING)), Roles.AUTHOR, SINCE, START))
                .as("the landing is the end of the wait")
                .isNull();
    }

    // Harm: a record Porelo no longer keeps holds the read window open for as long as we run.
    @Test
    void anOfferWhoseRecordIsMissingFromAReadCoveringItsStartIsGone() {
        assertThat(NeverLands.why(null, Roles.AUTHOR, SINCE, START))
                .as("a read from before the start that holds no record")
                .isNotNull();
    }

    // Harm: a read that began after the offer's start cannot tell gone from not yet in the read.
    @Test
    void aReadThatDoesNotCoverTheOffersStartSettlesNothing() {
        assertThat(NeverLands.why(null, Roles.AUTHOR, START.plusSeconds(1), START))
                .as("a record missing from a read that began later says nothing")
                .isNull();
    }
}
