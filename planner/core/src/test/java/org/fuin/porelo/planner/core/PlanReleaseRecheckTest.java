package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/**
 * A release whose mark the tracker refuses as changed is judged again on the whole board read after
 * it, so another planner's mark set first is named as the plan holding the issue.
 */
class PlanReleaseRecheckTest {

    /** The mark another planner sets first. */
    private static final String OTHER = "host-2/plan-9";

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final FakePlanCodec codec = new FakePlanCodec();

    private int drawn;

    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    new PlannedRecord(f.record, codec, clock),
                    clock,
                    told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new org.fuin.porelo.planner.core.plan.PlanSchedule(
                                    f.store::board, Map::of),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            new Supplier<>() {

                                @Override
                                public String get() {
                                    return "plan-" + ++drawn;
                                }
                            },
                            told::add,
                            "host-1"));

    /** ST1 with AA1 and AA2, both in Backlog with an estimate, on measured states. */
    PlanReleaseRecheckTest() {
        final Board source = f.store.current;
        final Issue first = estimated(source.issue("AA1").orElseThrow());
        final Issue second =
                estimated(
                        new Issue(
                                "AA2",
                                "alpha",
                                "Second",
                                "Backlog",
                                null,
                                List.of(),
                                null,
                                null,
                                "**What must be true.** Preserve work."));
        final Workflow workflow = source.workflow();
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        workflow.states(),
                                        workflow.phases(),
                                        workflow.closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(workflow.working(), workflow.review()),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null)),
                        List.of(first, second),
                        source.repositories());
    }

    @Test
    void aMarkRefusedWhileTheBoardHeldIsStaleIsJudgedOnTheWholeBoardReadAfter() {
        // Harm: the store's board still shows the issue free, so the person is told only that it
        // changed, and learns which plan took it only on opening the draft again.
        final StoreException.Changed changed = new StoreException.Changed(List.of("AA2"));
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    throw changed;
                };
        f.store.onRefresh = marked("AA2", OTHER);

        final Throwable refused = released();

        assertThat(refused)
                .as("the open check, not the change")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("DraftNotReady");
                            assertThat(refusal.parameters().toString())
                                    .contains("HELD_BY_PLAN", "AA2", "plan-9");
                        });
        assertThat(refused.getCause()).as("the refusal kept as its cause").isSameAs(changed);
        assertThat(f.store.refreshes).as("judged on a whole read").isPositive();
    }

    @Test
    void aMarkWrittenBeforeTheRefusalIsClearedAndTheOtherPlansMarkStands() {
        // Harm: the release's own mark stays on an issue it never runs, or its clearing writes over
        // the mark of the plan that holds the other issue.
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    // The first issue's mark stands, the second was marked by another planner.
                    f.store.current = marked("AA1", "host-1/plan-1").apply(f.store.current);
                    f.store.current = marked("AA2", OTHER).apply(f.store.current);
                    throw new StoreException.Changed(List.of("AA2"));
                };

        final Throwable refused = released();

        assertThat(refused).as("the open check").isInstanceOf(WorkRefusal.class);
        assertThat(((WorkRefusal) refused).parameters().toString())
                .as("only the other plan's issue is held")
                .contains("AA2", "plan-9")
                .doesNotContain("AA1");
        assertThat(f.store.current.issue("AA1").orElseThrow().plan())
                .as("its own mark cleared")
                .isNullOrEmpty();
        assertThat(f.store.current.issue("AA2").orElseThrow().plan())
                .as("the other plan's mark stands")
                .isEqualTo(OTHER);
    }

    @Test
    void aWholeReadThatFailsKeepsTheRefusalWithTheFailureAdded() {
        // Harm: a board that cannot be read hides why the release was refused.
        final StoreException.Changed changed = new StoreException.Changed(List.of("AA2"));
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    throw changed;
                };
        final StoreException.Unreachable unread =
                new StoreException.Unreachable("alpha", "timed out");
        f.store.onRefresh =
                board -> {
                    throw unread;
                };

        final Throwable refused = released();

        assertThat(refused).as("the refusal as it was").isSameAs(changed);
        assertThat(refused.getSuppressed()).as("with the failure").contains(unread);
    }

    /** Releases ST1's two issues, answering what the release threw. */
    private Throwable released() {
        final PlanReleases.Draft draft =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA1", "ST1"),
                                                new Scope.Entry("AA2", "ST1"))),
                                "project");
        assertThat(draft.checks()).as("a draft that may be released").isEmpty();
        final String id = draft.plan().id();
        final List<Throwable> thrown = new ArrayList<>();
        assertThatThrownBy(
                        () ->
                                run.releases()
                                        .release(
                                                Objects.requireNonNull(run.plans(id), "the draft"),
                                                draft.plan().revision(),
                                                new org.fuin.porelo.planner.core.plan.PlanDrafts
                                                        .Given(
                                                        draft.plan().bounds().end(),
                                                        org.fuin.porelo.planner.core.plan.PlanRules
                                                                .TOKENS),
                                                "project"))
                .as("the release refused")
                .satisfies(thrown::add);
        return thrown.getFirst();
    }

    /** The board with the issue's Plan field set as given. */
    private static UnaryOperator<Board> marked(final String id, final String mark) {
        return board ->
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream()
                                .map(i -> i.id().equals(id) ? i.withPlan(mark) : i)
                                .toList(),
                        board.repositories());
    }

    /** The issue with an estimate, as a draft asks of each issue it releases. */
    private static Issue estimated(final Issue issue) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                issue.parent(),
                issue.link(),
                issue.text(),
                issue.worker(),
                issue.risk(),
                2.0,
                issue.minutes(),
                issue.priority(),
                issue.warnings(),
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created());
    }
}
