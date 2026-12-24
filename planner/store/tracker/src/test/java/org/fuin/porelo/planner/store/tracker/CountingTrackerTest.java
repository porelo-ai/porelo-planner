package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.junit.jupiter.api.Test;

/** The counting tracker reports what was asked of the tracker it wraps, exactly and in order. */
class CountingTrackerTest {

    private final MemoryTracker memory = new MemoryTracker(List.of("Todo", "Doing"));
    private final CountingTracker tracker = new CountingTracker(memory);

    private static Batch moveBatch(final String id, final IssueRef ref, final String column) {
        return new Batch(
                new BatchId(id),
                List.of(new Command.MoveTo(new CommandId("c-" + id), ref, column)));
    }

    // Harm: a count that misses a read, or counts one twice, makes every claim about an operation's
    // cost wrong.
    @Test
    void aScriptedSequenceIsReportedExactly() {
        final IssueRef ref = memory.seed("Plan", "Todo");
        final View.WholeBoard whole = new View.WholeBoard();
        final View.Issues issues = new View.Issues(ref);
        final Batch first = moveBatch("b1", ref, "Doing");
        final Batch second = moveBatch("b2", ref, "Todo");
        final Batch third = moveBatch("b3", ref, "Doing");

        final ChangeToken token = tracker.read(whole).token();
        tracker.read(issues);
        tracker.read(issues);
        final List<BatchResult> results =
                tracker.execute(List.of(first, second), TrackerLimits.WRITE_WITHIN);
        tracker.execute(third, TrackerLimits.WRITE_WITHIN);
        final View.ChangedSince since = new View.ChangedSince(token);
        tracker.read(since);

        assertThat(tracker.reads())
                .as("every read, in order")
                .containsExactly(whole, issues, issues, since);
        assertThat(tracker.reads(View.Issues.class))
                .as("the reads of one kind")
                .containsExactly(issues, issues);
        assertThat(tracker.reads(View.WholeBoard.class)).as("one whole board").hasSize(1);
        assertThat(tracker.reads(View.Unlisted.class)).as("no unlisted read").isEmpty();
        assertThat(tracker.executes())
                .as("two calls, the first with two batches, the second with one")
                .containsExactly(List.of(first, second), List.of(third));
        assertThat(results).as("the answers of the wrapped tracker pass through").hasSize(2);
        assertThat(memory.read(new View.Issues(ref)).issue(ref).orElseThrow().column())
                .as("the wrapped tracker did the writes")
                .isEqualTo("Doing");
    }

    // Harm: a read made through the default method with no progress is counted twice, once by
    // each overload.
    @Test
    void aReadWithoutProgressAndAnExecuteOfOneBatchAreCountedOnce() {
        final IssueRef ref = memory.seed("Plan", "Todo");

        tracker.read(new View.BoardSchema());
        tracker.execute(moveBatch("b1", ref, "Doing"), TrackerLimits.WRITE_WITHIN);

        assertThat(tracker.reads()).as("one read").hasSize(1);
        assertThat(tracker.executes()).as("one call").hasSize(1);
        assertThat(tracker.executes().getFirst()).as("with one batch").hasSize(1);
    }

    // Harm: a count that survives into the next operation makes it look dearer than it was.
    @Test
    void resetForgetsEveryReadAndCall() {
        final IssueRef ref = memory.seed("Plan", "Todo");
        tracker.read(new View.WholeBoard());
        tracker.execute(moveBatch("b1", ref, "Doing"), TrackerLimits.WRITE_WITHIN);

        tracker.reset();

        assertThat(tracker.reads()).as("no read").isEmpty();
        assertThat(tracker.executes()).as("no call").isEmpty();
    }

    // Harm: a read that failed goes uncounted, so a retry loop looks free.
    @Test
    void aReadThatFailsIsCountedAndItsExceptionPasses() {
        final Failure down = new Failure.Unreachable("down");
        memory.failNextRead(down);

        assertThatThrownBy(() -> tracker.read(new View.BoardSchema()))
                .as("the failure of the wrapped tracker passes")
                .isInstanceOf(TrackerException.class);

        assertThat(tracker.reads()).as("the read was made").hasSize(1);
    }
}
