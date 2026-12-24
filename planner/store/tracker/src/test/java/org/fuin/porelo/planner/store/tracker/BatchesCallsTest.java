package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * What a save costs the tracker once its commands are batches: a plain move one execute and no
 * read, a rule on issues the board does not hold one read before it, and a story of forty issues
 * one execute of batches that stand on their own.
 */
class BatchesCallsTest {

    private final BatchesRig rig = new BatchesRig();

    private final CountingTracker counting = new CountingTracker(rig.tracker);

    /** Plans the commands, reads what their rules need in one view, then executes once. */
    private void save(final BatchesRig.Plans plans, final Command... commands) {
        final Map<String, List<String>> planned = new LinkedHashMap<>();
        final List<Recheck> rechecks = new ArrayList<>();
        for (final Command command : commands) {
            rechecks.add(command.recheck());
            if (command instanceof Command.SetBlockers set) {
                planned.put(set.issue(), set.blockedBy());
            }
        }
        RuleReads.view(rechecks, plans.seen, planned, plans.board()).ifPresent(counting::read);
        final List<Batch> batches = new ArrayList<>();
        plans.plan(commands).batches().forEach(each -> batches.add(each.batch()));
        counting.execute(batches, TrackerLimits.WRITE_WITHIN);
    }

    // Harm: a plain move that reads before it writes costs a request the person waits for.
    @Test
    void aPlainMoveIsOneExecuteOfOneBatchAndNoRead() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");

        save(new BatchesRig.Plans(rig, x), BatchesRig.move(x.value(), "Doing"));

        assertThat(counting.reads()).as("nothing is read").isEmpty();
        assertThat(counting.executes()).as("one execute").hasSize(1);
        assertThat(counting.executes().getFirst()).as("of one batch").hasSize(1);
    }

    // Harm: a save whose rules name several issues the board does not hold reads each of them
    // apart, one request per issue.
    @Test
    void theIssuesASavesRulesNeedThatTheBoardDoesNotHoldAreReadTogetherInOneRead() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        final IssueRef y = rig.tracker.seed("Y", "Backlog");
        final IssueRef off1 = rig.tracker.seed("Off one", null);
        final IssueRef off2 = rig.tracker.seed("Off two", null);
        final IssueRef off3 = rig.tracker.seed("Off three", null);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, x, y);

        save(
                plans,
                BatchesRig.moveReading(x.value(), "Doing", x.value(), off1.value()),
                BatchesRig.moveReading(y.value(), "Doing", y.value(), off2.value(), off3.value()));

        assertThat(counting.reads(View.Issues.class))
                .as("one read of issues for every rule of the save")
                .hasSize(1);
        assertThat(counting.reads(View.Issues.class).getFirst().refs())
                .as("the issues off the board among those read")
                .contains(off1, off2, off3);
        assertThat(counting.reads()).as("no other read").hasSize(1);
        assertThat(counting.executes()).as("one execute after it").hasSize(1);
    }

    // Harm: forty closes of a story's issues sent as one batch stand or fall together and go one
    // after the other, so one stale issue stops them all.
    @Test
    void aStoryOfFortyIssuesIsOneExecuteOfFortyBatchesThatStandAlone() {
        final List<IssueRef> refs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            refs.add(rig.tracker.seed("Issue " + i, "Doing"));
        }
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, refs.toArray(IssueRef[]::new));
        final List<Command> closes = new ArrayList<>();
        for (final IssueRef ref : refs) {
            closes.add(
                    new Command.Write(
                            "done-" + ref.value(),
                            ref.value(),
                            new Writes(Map.of(ref.value(), "Done"), Map.of(), Map.of(), Map.of()),
                            Basis.none(),
                            Recheck.none()));
        }

        save(plans, closes.toArray(Command[]::new));

        assertThat(counting.reads()).as("nothing is read").isEmpty();
        assertThat(counting.executes()).as("one execute").hasSize(1);
        assertThat(counting.executes().getFirst()).as("a batch for each issue").hasSize(40);
        for (final Batch batch : counting.executes().getFirst()) {
            assertThat(Set.copyOf(BatchesRig.expected(batch).keySet()))
                    .as("each batch expects its own issue alone")
                    .hasSize(1);
        }
    }
}
