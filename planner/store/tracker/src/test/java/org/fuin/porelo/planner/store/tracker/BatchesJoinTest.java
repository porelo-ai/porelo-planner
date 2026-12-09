package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.store.tracker.BatchesRig.move;
import static org.fuin.porelo.planner.store.tracker.BatchesRig.moveReading;
import static org.fuin.porelo.planner.store.tracker.BatchesRig.parts;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * Commands share a batch when a rule reads what another command writes and are one batch per item
 * otherwise; what the tracker then does with a stale item shows what the split is worth.
 */
class BatchesJoinTest {

    private final BatchesRig rig = new BatchesRig();

    /** What each move of the joined batch guards: its own parts and those the rule read. */
    private static Set<Part> moved() {
        return parts(
                Part.Own.COLUMN,
                Part.Own.OPEN,
                Part.Own.BLOCKED_BY,
                Part.Own.PARENT,
                Part.Own.CHILDREN,
                Part.Own.ON_BOARD);
    }

    private void blocks(final IssueRef blocked, final IssueRef blocker) {
        rig.tracker.asPerson(blocked, entry -> entry.blockedBy.add(blocker));
    }

    // Harm: a move allowed because a blocker stood in its column, saved in a batch of its own,
    // goes through after another command moved that blocker, which the rule had judged on.
    @Test
    void aRuleThatReadsWhatAnotherCommandWritesMakesOneBatch() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        blocks(a, b);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b);

        final Batches.Plan plan =
                plans.plan(moveReading(a.value(), "Done", a.value()), move(b.value(), "Done"));

        assertThat(plan.batches())
                .as("one batch holding both commands")
                .singleElement()
                .satisfies(
                        planned ->
                                assertThat(planned.commands())
                                        .as("the commands of the planner, in their order")
                                        .containsExactly("move-" + a, "move-" + b));
        assertThat(plan.batches().getFirst().batch().commands())
                .as("the commands of both moves")
                .hasSize(4);
        assertThat(BatchesRig.expected(plan.batches().getFirst().batch()))
                .as(
                        "each issue's written parts joined with the parts the rule read and what"
                                + " a move reads of its item")
                .containsOnly(Map.entry(a, moved()), Map.entry(b, moved()));
    }

    // Harm: a join where no rule reads what another writes ties unrelated items so that one
    // conflict stops the others.
    @Test
    void aRuleThatReadsNothingTheOtherWritesLeavesOneBatchPerItem() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        blocks(a, b);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b);
        final Command.Write ruleOnParent =
                new Command.Write(
                        "move-" + a,
                        a.value(),
                        moveReading(a.value(), "Done", a.value()).writes(),
                        Basis.none(),
                        new Recheck(Set.of(Recheck.Need.PARENT), Set.of(a.value()), d -> {}));

        final Batches.Plan plan = plans.plan(ruleOnParent, move(b.value(), "Done"));

        assertThat(plan.batches())
                .as("a rule that reads the parent alone does not read the blocker's column")
                .hasSize(2);
    }

    // Harm: a join that comes from a blocker link alone ties moves whose rules never look at the
    // blocker.
    @Test
    void movesOfItemsWithNoRuleBetweenThemAreOneBatchEach() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        blocks(a, b);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b, c);

        final Batches.Plan plan =
                plans.plan(
                        move(a.value(), "Done"), move(b.value(), "Done"), move(c.value(), "Done"));

        assertThat(plan.batches())
                .as("one batch per item, in the commands' order")
                .extracting(planned -> planned.commands())
                .containsExactly(List.of("move-" + a), List.of("move-" + b), List.of("move-" + c));
    }

    // Harm: two commands on one item in two batches, both expecting the version seen, make the
    // second conflict with the first.
    @Test
    void commandsOnOneItemShareABatch() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a);

        final Batches.Plan plan =
                plans.plan(move(a.value(), "Done"), BatchesRig.worker(a.value(), Worker.MANUAL));

        assertThat(plan.batches())
                .as("one batch for the one item")
                .singleElement()
                .satisfies(
                        planned ->
                                assertThat(planned.commands())
                                        .as("both commands")
                                        .containsExactly("move-" + a, "worker-" + a));
    }

    // Harm: a rule's read that stops at the first blocker misses the move of one further along the
    // chain.
    @Test
    void aJoinReachesAlongTheBlockerChain() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        final IssueRef d = rig.tracker.seed("D", "Doing");
        blocks(a, b);
        blocks(b, c);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b, c, d);

        final Batches.Plan plan =
                plans.plan(
                        moveReading(a.value(), "Done", a.value()),
                        move(c.value(), "Done"),
                        move(d.value(), "Done"));

        assertThat(plan.batches())
                .as("a and c together, d apart")
                .extracting(planned -> planned.commands())
                .containsExactly(List.of("move-" + a, "move-" + c), List.of("move-" + d));
    }

    // Harm: an item that changed at the tracker stops the saves of other items, or one that is
    // stale is written over.
    @Test
    void aStaleItemConflictsAloneAndTheOthersAreWritten() {
        final IssueRef a = rig.tracker.seed("A", "Backlog");
        final IssueRef b = rig.tracker.seed("B", "Backlog");
        final IssueRef c = rig.tracker.seed("C", "Backlog");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b, c);
        final Batches.Plan plan =
                plans.plan(
                        move(a.value(), "Doing"),
                        move(b.value(), "Doing"),
                        move(c.value(), "Doing"));
        rig.tracker.asPerson(b, entry -> entry.column = "Doing");

        final List<BatchResult> results =
                rig.tracker.execute(plan.batches().stream().map(Batches.Planned::batch).toList());

        assertThat(results.get(0)).as("a written").isInstanceOf(BatchResult.Written.class);
        assertThat(results.get(2)).as("c written").isInstanceOf(BatchResult.Written.class);
        assertThat(results.get(1))
                .as("b conflicts on the column")
                .isInstanceOfSatisfying(
                        BatchResult.Conflict.class,
                        conflict ->
                                assertThat(conflict.changed())
                                        .containsExactly(Map.entry(b, Set.of(Part.Own.COLUMN))));
        assertThat(BatchesRig.issue(rig.tracker, a).column()).as("a moved").isEqualTo("Doing");
        assertThat(BatchesRig.issue(rig.tracker, c).column()).as("c moved").isEqualTo("Doing");
    }

    // Harm: a change of a part the command does not write and no rule read is a conflict, which
    // stops a save for what it never touched.
    @Test
    void aChangeOfAnotherPartMergesIntoTheMove() {
        final IssueRef a = rig.tracker.seed("A", "Backlog");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a);
        final Batch batch = BatchesRig.only(plans.plan(move(a.value(), "Doing")));
        rig.tracker.asPerson(a, entry -> entry.title = "Renamed at the tracker");

        final BatchResult result = rig.tracker.execute(batch);

        assertThat(result).as("written").isInstanceOf(BatchResult.Written.class);
        assertThat(BatchesRig.issue(rig.tracker, a).title())
                .as("the person's title stands")
                .isEqualTo("Renamed at the tracker");
        assertThat(BatchesRig.issue(rig.tracker, a).column()).as("moved").isEqualTo("Doing");
    }

    // Harm: a joined batch that writes the part of it that is not stale breaks the one-batch rule
    // that a rule's judgment stands or falls whole.
    @Test
    void aJoinedBatchWithOneStaleItemWritesNothing() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        blocks(a, b);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b);
        final Batch batch =
                BatchesRig.only(
                        plans.plan(
                                moveReading(a.value(), "Done", a.value()),
                                move(b.value(), "Done")));
        rig.tracker.asPerson(b, entry -> entry.column = "Backlog");

        final BatchResult result = rig.tracker.execute(batch);

        assertThat(result).as("a conflict").isInstanceOf(BatchResult.Conflict.class);
        assertThat(BatchesRig.issue(rig.tracker, a).open()).as("a untouched").isTrue();
        assertThat(BatchesRig.issue(rig.tracker, b).open()).as("b untouched").isTrue();
    }

    // Harm: a section written over a body a person edited meanwhile loses the person's words.
    @Test
    void aStaleBodyConflictsASectionEdit() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a);
        final Batch batch =
                BatchesRig.only(
                        plans.plan(
                                new Command.SetText(
                                        "text",
                                        a.value(),
                                        new TextEdit(
                                                TextEdit.Kind.ISSUE,
                                                null,
                                                Map.of(TextEdit.Part.PLAN, "Do it."),
                                                Set.of()),
                                        Basis.none(),
                                        Recheck.none())));
        rig.tracker.asPerson(a, entry -> entry.body = "Edited by a person.");

        final BatchResult result = rig.tracker.execute(batch);

        assertThat(result)
                .as("a conflict on the body")
                .isInstanceOfSatisfying(
                        BatchResult.Conflict.class,
                        conflict ->
                                assertThat(conflict.changed())
                                        .containsExactly(Map.entry(a, Set.of(Part.Own.BODY))));
        assertThat(BatchesRig.issue(rig.tracker, a).body())
                .as("the person's body stands")
                .isEqualTo("Edited by a person.");
    }

    // Harm: an expectation that names the board's order makes a person's reordering a conflict,
    // whatever command carried it.
    @Test
    void noExpectationOfAnyBatchNamesTheBoardOrder() {
        final IssueRef a = rig.tracker.seed("A", "Backlog");
        final IssueRef b = rig.tracker.seed("B", "Backlog");
        blocks(a, b);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b);

        final Batches.Plan plan =
                plans.plan(
                        moveReading(a.value(), "Doing", a.value()),
                        new Command.SetFields(
                                "fields",
                                b.value(),
                                new Fields(
                                        Set.of(Fields.Field.RANK, Fields.Field.SIZE),
                                        "S",
                                        null,
                                        null,
                                        2),
                                Basis.none(),
                                Recheck.none()),
                        BatchesRig.worker(b.value(), Worker.AGENT));

        final List<Part> named =
                plan.batches().stream()
                        .flatMap(planned -> planned.batch().expectations().stream())
                        .map(Expectation::parts)
                        .flatMap(Set::stream)
                        .toList();
        assertThat(named).as("some parts are expected").isNotEmpty();
        assertThat(named)
                .as("neither the order as a part nor the rank as a field")
                .doesNotContain(Part.Own.RANK, new Part.BoardField(new FieldName("Rank")));
    }

    private IssueRef storyHolding(final IssueRef... issues) {
        final IssueRef story = rig.story("S");
        for (final IssueRef issue : issues) {
            rig.tracker.asPerson(issue, entry -> entry.parent = story);
            rig.tracker.asPerson(story, entry -> entry.children.add(issue));
        }
        return story;
    }

    private static Command.SetFields priority(final IssueRef issue, final String priority) {
        return new Command.SetFields(
                "priority-" + issue,
                issue.value(),
                new Fields(Set.of(Fields.Field.PRIORITY), null, null, priority, null),
                Basis.none(),
                Recheck.none());
    }

    private static Command.Write raise(final IssueRef story, final String priority) {
        return new Command.Write(
                "raise-" + story,
                story.value(),
                new Writes(Map.of(), Map.of(), Map.of(), Map.of(story.value(), priority)),
                Basis.none(),
                Recheck.none());
    }

    // Harm: a story is raised for an issue whose own priority a person's change refused, and
    // stands above its issues for no reason.
    @Test
    void aRaiseStandsOrFallsWithTheIssueThatAsksForIt() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef story = storyHolding(x);
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, x, story);
        final Batches.Plan plan = plans.plan(priority(x, "High"), raise(story, "High"));
        rig.tracker.asPerson(
                x,
                entry ->
                        entry.fields.put(
                                new FieldName("Priority"),
                                new org.fuin.porelo.issues.api.model.FieldValue.Option("Low")));

        rig.tracker.execute(plan.batches().stream().map(Batches.Planned::batch).toList());

        assertThat(BatchesRig.issue(rig.tracker, story).fields().get(new FieldName("Priority")))
                .as("the story is not raised for an issue whose priority was refused")
                .isNotEqualTo(new org.fuin.porelo.issues.api.model.FieldValue.Option("High"));
        assertThat(plan.batches())
                .as("the raise in the batch of the issue that asks for it, after its write")
                .singleElement()
                .satisfies(
                        planned ->
                                assertThat(planned.commands())
                                        .as("the issue's write, then the raise")
                                        .containsExactly("priority-" + x, "raise-" + story));
    }

    // Harm: a later write of the same call on the story an issue was moved out of is refused as a
    // person's change, since the answer of the move left that story out and its version stayed old.
    @Test
    void theStoryAnIssueLeavesIsAnsweredSoALaterWriteOnItStands() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef y = rig.tracker.seed("Y", "Doing");
        final IssueRef left = storyHolding(x);
        final IssueRef joined = rig.story("T");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, x, y, left, joined);

        final List<BatchResult> first =
                rig.tracker.execute(
                        plans
                                .plan(
                                        new Command.SetStoryIssues(
                                                "join",
                                                joined.value(),
                                                List.of(x.value()),
                                                Basis.none(),
                                                Recheck.none()))
                                .batches()
                                .stream()
                                .map(Batches.Planned::batch)
                                .toList());
        final Map<String, org.fuin.porelo.issues.api.model.Issue> laid =
                new java.util.LinkedHashMap<>();
        plans.seen.ids().forEach(id -> laid.put(id, plans.seen.issue(id)));
        first.forEach(
                result ->
                        ((BatchResult.Written) result)
                                .issues()
                                .forEach(issue -> laid.put(issue.ref().value(), issue)));
        final Seen after = new Seen(laid);
        final Batches.Plan second =
                rig.batches(after)
                        .plan(
                                List.of(
                                        new Command.SetStoryIssues(
                                                "back",
                                                left.value(),
                                                List.of(y.value()),
                                                Basis.none(),
                                                Recheck.none())),
                                BatchesRig.board(after),
                                Map.of());

        final List<BatchResult> results =
                rig.tracker.execute(second.batches().stream().map(Batches.Planned::batch).toList());

        assertThat(results)
                .as("the later write judged on what the call's own move left, not refused for it")
                .allSatisfy(result -> assertThat(result).isInstanceOf(BatchResult.Written.class));
        assertThat(BatchesRig.issue(rig.tracker, left).children())
                .as("the story the issue left holds the new one")
                .containsExactly(y);
    }

    // Harm: one save's rule that names several issues whose blockers it sets ties them in one
    // batch, so a person's change to one issue's blockers refuses the blockers of the others.
    @Test
    void blockersPlannedForSeveralIssuesStandApartWhenTheRuleReadsThePlanNotTheTracker() {
        final IssueRef a = rig.tracker.seed("A", "Backlog");
        final IssueRef b = rig.tracker.seed("B", "Backlog");
        final IssueRef c = rig.tracker.seed("C", "Backlog");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, a, b, c);
        final Recheck rule =
                new Recheck(
                        Set.of(Recheck.Need.BLOCKERS),
                        Set.of(a.value(), b.value()),
                        dependencies -> {});

        final Batches.Plan plan =
                plans.plan(
                        new Command.SetBlockers(
                                "blockers-" + a, a.value(), List.of(c.value()), Basis.none(), rule),
                        new Command.SetBlockers(
                                "blockers-" + b,
                                b.value(),
                                List.of(c.value()),
                                Basis.none(),
                                Recheck.none()));

        assertThat(plan.batches())
                .as("one batch for each issue whose blockers are set")
                .extracting(planned -> planned.commands())
                .containsExactly(List.of("blockers-" + a), List.of("blockers-" + b));
    }
}
