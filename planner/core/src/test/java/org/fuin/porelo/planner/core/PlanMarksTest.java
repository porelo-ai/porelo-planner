package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A released plan holds the {@code Plan} field of each of its issues, written before it runs; an
 * ended plan frees its issues not built, and never touches another plan's field.
 */
class PlanMarksTest {

    private static final Instant T0 = Instant.parse("2026-12-17T08:00:00Z");

    private static final String HOST = "host-1";

    private static final String MARK = HOST + "/plan-2";

    /** Review, the state after building, is R; Implementing is where building starts. */
    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of(
                                    "Backlog",
                                    "Implementing",
                                    "Review",
                                    "Rework",
                                    "Finishing",
                                    "Done",
                                    "Rejected"),
                            List.of(),
                            List.of("Done", "Rejected"),
                            List.of("Implementing", "Review", "Finishing"))
                    .marked(List.of("Implementing"), "Review");

    /**
     * The store: it answers the board held, which a test sets, and from its second read on the
     * later board where one is set.
     */
    private static final class HeldStore implements PlanningStore {

        Board board;

        @Nullable Board later;

        /** How often the board was read. */
        int reads;

        HeldStore(final Board board) {
            this.board = board;
        }

        @Override
        public Board board() {
            reads++;
            final @Nullable Board next = later;
            return reads > 1 && next != null ? next : board;
        }

        @Override
        public Board refresh() {
            return board;
        }
    }

    /** The queue: it keeps each group and answers the outcomes given, in order, else done. */
    private static final class Groups implements CommandQueue {

        final List<CommandGroup> taken = new ArrayList<>();

        final Deque<CommandOutcome> answers = new ArrayDeque<>();

        /** What it knows of a group; as a queue that keeps none unless a test says so. */
        Known known = new Known.Untold();

        /** Whether each group has ended and nothing of it is sent any more. */
        boolean ends;

        @Override
        public Known known(final String group) {
            return known;
        }

        @Override
        public boolean ends(final String group) {
            return ends;
        }

        /** Whether a person's save made before waits, which nothing made later may pass. */
        boolean behind;

        /** The places given and not closed. */
        int open;

        @Override
        public org.fuin.porelo.planner.store.SaveTurns turns() {
            return names -> {
                open++;
                return new org.fuin.porelo.planner.store.SaveTurns.Turn() {
                    @Override
                    public void await() {
                        throw new AssertionError("a pass over the notes waits for nobody");
                    }

                    @Override
                    public boolean start(final org.fuin.porelo.planner.store.SaveOrder.Names now) {
                        return !behind;
                    }

                    @Override
                    public void pause() {}

                    @Override
                    public void close() {
                        open--;
                    }
                };
            };
        }

        /** Runs as a group is taken, before anything of it is written. */
        Runnable onTaken = () -> {};

        @Override
        public CommandOutcome submit(final CommandGroup group) {
            onTaken.run();
            taken.add(group);
            final CommandOutcome given = answers.poll();
            return given != null ? given : new CommandOutcome.Done(null, Map.of());
        }

        /** The Plan field's text each group writes, by issue, one map per group. */
        List<Map<String, String>> plans() {
            final List<Map<String, String>> plans = new ArrayList<>();
            for (final CommandGroup group : taken) {
                final Map<String, String> one = new java.util.LinkedHashMap<>();
                for (final Command command : group.commands()) {
                    one.putAll(((Command.Write) command).writes().plans());
                }
                plans.add(one);
            }
            return plans;
        }
    }

    private final List<String> told = new ArrayList<>();

    /** The project's work record, which outlives a planner that stops. */
    private final WorkRunSupport.Memory record = new WorkRunSupport.Memory();

    /** The plan the record's log holds, null where it names none. */
    private @Nullable Plan recorded = plan("plan-2", PlanState.DRAFT, "AA1", "AA2");

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                List.of(
                        new Story(
                                "ST1",
                                "One",
                                "Backlog",
                                "High",
                                null,
                                List.of("AA1", "AA2", "AA3", "AA4", "AA5"),
                                "",
                                null)),
                List.of(issues));
    }

    private static Issue issue(final String id, final String state, final @Nullable String plan) {
        return new Issue(
                        id,
                        "alpha",
                        "An issue",
                        state,
                        "M",
                        List.of(),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        30.0,
                        null)
                .withPlan(plan);
    }

    private static Plan plan(final String id, final PlanState state, final String... issues) {
        final List<Scope.Entry> entries = new ArrayList<>();
        for (final String issue : issues) {
            entries.add(new Scope.Entry(issue, "ST1"));
        }
        return new Plan(
                id,
                state,
                1,
                T0,
                new Scope(entries),
                Bounds.of(T0.plusSeconds(12 * 3600), 1),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                state == PlanState.ENDED ? PlanReasons.ENDED_BY_PERSON : null);
    }

    private PlanMarks marks(final HeldStore store, final Groups queue) {
        return new PlanMarks(store, record, queue, () -> HOST, id -> recorded, told::add);
    }

    @Test
    void aReleaseWritesTheMarkOnEachIssueBeforeThePlanRuns() {
        // Harm: a plan runs on issues whose field is still empty, so another planner drafts and
        // starts the same issues beside it.
        final Board board = board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", MARK));
        final HeldStore store = new HeldStore(board);
        final Groups queue = new Groups();
        final List<Integer> groupsAtRelease = new ArrayList<>();

        final String released =
                marks(store, queue)
                        .released(
                                plan("plan-2", PlanState.DRAFT, "AA1", "AA2"),
                                board,
                                () -> {
                                    groupsAtRelease.add(queue.taken.size());
                                    return "released";
                                });

        assertThat(released).isEqualTo("released");
        assertThat(groupsAtRelease).as("the mark is written before the release").containsExactly(1);
        assertThat(queue.plans())
                .as("one group, the issue showing the mark already left alone")
                .containsExactly(Map.of("AA1", MARK));
        final Command.Write write = (Command.Write) queue.taken.getFirst().commands().getFirst();
        assertThat(write.basis().of("AA1"))
                .as("checked against the board the release was judged on")
                .isEqualTo(board.issue("AA1").orElseThrow().version());
    }

    @Test
    void aMarkRefusedLeavesTheDraftUnreleased() {
        // Harm: a plan runs although another planner took one of its issues between the read and
        // the write, so both build it.
        final Board board = board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", null));
        final HeldStore store = new HeldStore(board);
        final Groups queue = new Groups();
        final List<Command> none = List.of();
        queue.answers.add(
                new CommandOutcome.Refused(
                        new Command.Write(
                                "g/0",
                                "AA1",
                                org.fuin.porelo.planner.store.Writes.plans(Map.of("AA1", MARK)),
                                org.fuin.porelo.planner.store.Basis.of(board),
                                org.fuin.porelo.planner.store.Recheck.none()),
                        new StoreException.Changed(List.of("AA1")),
                        false,
                        none,
                        none));
        final AtomicInteger releases = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                marks(store, queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1", "AA2"),
                                                board,
                                                releases::incrementAndGet))
                .isInstanceOf(StoreException.Changed.class);

        assertThat(releases).as("the draft is not released").hasValue(0);
        assertThat(queue.taken)
                .as("nothing shows the mark on the board read, so nothing is cleared")
                .hasSize(1);
    }

    @Test
    void aReleaseRefusedAfterTheMarksClearsThemAgain() {
        // Harm: a draft that never ran holds its issues on every planner until a person clears
        // the field by hand.
        final Board board = board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", null));
        final Board marked = board(issue("AA1", "Backlog", MARK), issue("AA2", "Backlog", MARK));
        final HeldStore store = new HeldStore(board);
        final Groups queue = new Groups();
        queue.answers.add(new CommandOutcome.Done(marked, Map.of()));

        assertThatThrownBy(
                        () ->
                                marks(store, queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1", "AA2"),
                                                board,
                                                () -> {
                                                    throw WorkRefusal.planChanged("demo");
                                                }))
                .isInstanceOf(WorkRefusal.class);

        assertThat(queue.plans())
                .as("the marks, then their clear on the board they left")
                .containsExactly(Map.of("AA1", MARK, "AA2", MARK), Map.of("AA1", "", "AA2", ""));
    }

    @Test
    void anotherPlansMarkIsNeverWrittenOver() {
        // Harm: a release takes an issue another plan, of this host or another, holds.
        final Board board =
                board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", "host-9/plan-7"));
        final Groups queue = new Groups();
        final AtomicInteger releases = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                marks(new HeldStore(board), queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1", "AA2"),
                                                board,
                                                releases::incrementAndGet))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("AA2")
                .hasMessageContaining("host-9/plan-7");

        assertThat(queue.taken).as("nothing written").isEmpty();
        assertThat(releases).hasValue(0);
    }

    @Test
    void aHostIdThatCannotBeReadReleasesNothing() {
        // Harm: a plan released under no host id, whose field no planner can tell as its own.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        final PlanMarks marks =
                new PlanMarks(
                        new HeldStore(board),
                        record,
                        queue,
                        () -> {
                            throw new IllegalStateException("The host id cannot be read.");
                        },
                        id -> recorded,
                        told::add);
        final AtomicInteger releases = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                marks.released(
                                        plan("plan-2", PlanState.DRAFT, "AA1"),
                                        board,
                                        releases::incrementAndGet))
                .isInstanceOf(IllegalStateException.class);
        assertThat(marks.clearEnded(plans("plan-2", () -> plan("plan-2", PlanState.ENDED, "AA1"))))
                .as("no field is cleared under an unknown host")
                .isEmpty();

        assertThat(queue.taken).isEmpty();
        assertThat(releases).hasValue(0);
        assertThat(told).as("told, never silent").hasSize(1);
    }

    @Test
    void anEndedPlanFreesItsIssuesNotBuiltAndABuiltIssueKeepsItsField() {
        // Harm: an ended plan's issues stay held on every planner, or a built issue loses the
        // record of the plan that built it.
        final Board board =
                board(
                        issue("AA1", "Backlog", MARK),
                        issue("AA2", "Implementing", MARK),
                        issue("AA3", "Review", MARK),
                        issue("AA4", "Done", MARK),
                        issue("AA5", "Rejected", MARK));
        final Groups queue = new Groups();

        final List<String> cleared =
                marks(new HeldStore(board), queue)
                        .clearEnded(
                                plans(
                                        "plan-2",
                                        () ->
                                                plan(
                                                        "plan-2",
                                                        PlanState.ENDED,
                                                        "AA1",
                                                        "AA2",
                                                        "AA3",
                                                        "AA4",
                                                        "AA5")));

        assertThat(cleared).containsExactly("AA1", "AA2", "AA5");
        assertThat(queue.plans()).containsExactly(Map.of("AA1", "", "AA2", "", "AA5", ""));
    }

    @Test
    void anEndedPlanFreesAnIssueSentBackToReworkAndKeepsItsFieldOnOnePastReview() {
        // Harm: the mark of a plan that is over hides from a draft that nobody works its blocker.
        final Board board = board(issue("AA1", "Rework", MARK), issue("AA2", "Finishing", MARK));

        final List<String> cleared =
                marks(new HeldStore(board), new Groups())
                        .clearEnded(
                                plans(
                                        "plan-2",
                                        () -> plan("plan-2", PlanState.ENDED, "AA1", "AA2")));

        assertThat(cleared).containsExactly("AA1");
    }

    @Test
    void aFieldOfARunningPlanOrDraftOrAnotherHostOrPlanStays() {
        // Harm: a clear frees the issues of a plan that still runs, of a draft being released, or
        // an issue another planner or another plan took since, which then is started twice.
        final Board board =
                board(
                        issue("AA1", "Backlog", HOST + "/plan-3"),
                        issue("AA2", "Backlog", HOST + "/plan-4"),
                        issue("AA3", "Backlog", "host-9/plan-2"),
                        issue("AA4", "Backlog", HOST + "/plan-6"),
                        issue("AA5", "Backlog", HOST + "/plan-5"));
        final Groups queue = new Groups();
        final Map<String, Supplier<@Nullable Plan>> plans = new LinkedHashMap<>();
        plans.put("plan-3", () -> plan("plan-3", PlanState.RUNNING, "AA1"));
        plans.put("plan-4", () -> plan("plan-4", PlanState.DRAFT, "AA2"));
        plans.put("plan-2", () -> plan("plan-2", PlanState.ENDED, "AA3", "AA4"));
        plans.put(
                "plan-5",
                () -> {
                    throw new PlanStore.Unavailable("unread");
                });

        final List<String> cleared = marks(new HeldStore(board), queue).clearEnded(plans);

        assertThat(cleared).isEmpty();
        assertThat(queue.taken).as("nothing written").isEmpty();
        assertThat(told).as("an unread plan is told").hasSize(1);
    }

    @Test
    void anEndedPlanWhoseIssuesShowNoMarkOfItWritesNothing() {
        // Harm: each pass over the offers writes to the tracker though no field needs clearing.
        final Board board =
                board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", "host-9/plan-2"));
        final Groups queue = new Groups();

        final List<String> cleared =
                marks(new HeldStore(board), queue)
                        .clearEnded(
                                plans(
                                        "plan-2",
                                        () ->
                                                plan(
                                                        "plan-2",
                                                        PlanState.ENDED,
                                                        "AA1",
                                                        "AA2",
                                                        "ZZ9")));

        assertThat(cleared).isEmpty();
        assertThat(queue.taken).isEmpty();
    }

    @Test
    void noEndedPlanReadsNoBoardAndAClearedPlanIsNotLookedAtAgain() {
        // Harm: every pass over the offers reads the board, and tells a failing read, for plans
        // that ended long ago and whose fields were cleared.
        final HeldStore store = new HeldStore(board(issue("AA1", "Backlog", MARK)));
        final Groups queue = new Groups();
        final PlanMarks marks = marks(store, queue);

        final Map<String, Supplier<@Nullable Plan>> running =
                plans("plan-2", () -> plan("plan-2", PlanState.RUNNING, "AA1"));
        assertThat(marks.clearEnded(running)).isEmpty();
        assertThat(store.reads).as("no ended plan, no board read").isZero();

        final Map<String, Supplier<@Nullable Plan>> ended =
                plans("plan-2", () -> plan("plan-2", PlanState.ENDED, "AA1"));
        assertThat(marks.clearEnded(ended)).containsExactly("AA1");
        assertThat(marks.clearEnded(ended)).as("cleared once").isEmpty();

        assertThat(store.reads).as("the board is read for the first clear alone").isEqualTo(1);
        assertThat(queue.taken).as("written once").hasSize(1);
    }

    @Test
    void aClearHeldInPartAnswersTheIssuesTheBoardShowsClearedAndIsTriedAgain() {
        // Harm: a clear that stood in part reads as no clear at all, or is never tried again for
        // the issues left marked.
        final HeldStore store =
                new HeldStore(board(issue("AA1", "Backlog", MARK), issue("AA2", "Backlog", MARK)));
        store.later = board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", MARK));
        final Groups queue = new Groups();
        queue.answers.add(
                new CommandOutcome.Held(
                        List.of(), List.of(), "held for the owner account", true, Map.of(), null));
        final PlanMarks marks = marks(store, queue);
        final Map<String, Supplier<@Nullable Plan>> ended =
                plans("plan-2", () -> plan("plan-2", PlanState.ENDED, "AA1", "AA2"));

        assertThat(marks.clearEnded(ended)).as("the part that stands").containsExactly("AA1");
        assertThat(told).as("told, never silent").hasSize(1);

        assertThat(marks.clearEnded(ended)).as("the rest, tried again").containsExactly("AA2");
        assertThat(queue.plans().getLast()).isEqualTo(Map.of("AA2", ""));
    }

    /** A release of a draft that the planner's stop cuts off as given, its note left behind. */
    private void stopped(final PlanMarks marks, final Plan draft, final Board board) {
        assertThatThrownBy(
                        () ->
                                marks.released(
                                        draft,
                                        board,
                                        () -> {
                                            throw new AssertionError("stopped");
                                        }))
                .as("no refusal, so nothing of it is cleaned up")
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void theMarksAreNotedUnderTheirGroupBeforeTheFirstIsWrittenAndForgottenOnceThePlanRuns() {
        // Harm: a stop right after the write leaves marks no planner knows it wrote.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        final List<org.fuin.porelo.planner.core.work.Marking> noted = new ArrayList<>();
        queue.onTaken = () -> noted.addAll(record.value.markings().values());

        marks(new HeldStore(board), queue)
                .released(plan("plan-2", PlanState.DRAFT, "AA1"), board, () -> "released");

        assertThat(noted)
                .as("noted as the group is sent")
                .containsExactly(
                        new org.fuin.porelo.planner.core.work.Marking(
                                List.of(queue.taken.getFirst().id()), List.of("AA1")));
        assertThat(record.value.markings()).as("the plan runs").isEmpty();
    }

    @Test
    void marksThatCannotBeNotedAreNotWritten() {
        // Harm: marks stand that a stop would leave unknown.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        record.onLock =
                () -> {
                    throw WorkRefusal.recordUnavailable("demo", "The disk is full.");
                };

        assertThatThrownBy(
                        () ->
                                marks(new HeldStore(board), queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1"),
                                                board,
                                                () -> "released"))
                .isInstanceOf(WorkRefusal.class);

        assertThat(queue.taken).as("nothing written").isEmpty();
    }

    @Test
    void theNextStartClearsTheMarksOfAReleaseAStopCutOff() {
        // Harm: the draft's issues stay held on every planner until a person clears the field.
        final Board board = board(issue("AA1", "Backlog", null), issue("AA2", "Backlog", null));
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        stopped(
                marks(new HeldStore(board), queue),
                plan("plan-2", PlanState.DRAFT, "AA1", "AA2"),
                board);
        final Board after =
                board(issue("AA1", "Backlog", MARK), issue("AA2", "Backlog", "host-9/plan-7"));

        marks(new HeldStore(after), queue).settle();

        assertThat(queue.plans().getLast())
                .as("its own mark alone is cleared")
                .isEqualTo(Map.of("AA1", ""));
        assertThat(record.value.markings()).as("nothing is left to settle").isEmpty();
    }

    @Test
    void aNoteStaysWhileItsMarksMayStillBeWritten() {
        // Harm: a save that waited through the stop writes its marks after they were looked for,
        // and no note tells of them.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        stopped(marks(new HeldStore(board), queue), plan("plan-2", PlanState.DRAFT, "AA1"), board);

        marks(new HeldStore(board), queue).settle();

        assertThat(queue.taken).as("no mark stands, none is cleared").hasSize(1);
        assertThat(record.value.markings()).as("looked at again later").containsKey("plan-2");

        queue.known = new CommandQueue.Known.Written(List.of());
        marks(new HeldStore(board(issue("AA1", "Backlog", MARK))), queue).settle();

        assertThat(queue.plans().getLast()).as("the late mark").isEqualTo(Map.of("AA1", ""));
        assertThat(record.value.markings()).isEmpty();
    }

    @Test
    void aPlanThatRanBeforeTheStopKeepsItsMarks() {
        // Harm: a running plan loses its hold on its issues, and another planner starts them too.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        stopped(marks(new HeldStore(board), queue), plan("plan-2", PlanState.DRAFT, "AA1"), board);
        recorded = plan("plan-2", PlanState.RUNNING, "AA1");

        marks(new HeldStore(board(issue("AA1", "Backlog", MARK))), queue).settle();

        assertThat(queue.taken).as("nothing is cleared").hasSize(1);
        assertThat(record.value.markings()).as("the note is dropped").isEmpty();
    }

    @Test
    void marksOfAPlanThatCannotBeToldAreLeftAndTold() {
        // Harm: not knowing whether a plan runs is taken for knowing that it does not.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        stopped(marks(new HeldStore(board), queue), plan("plan-2", PlanState.DRAFT, "AA1"), board);
        recorded = null;

        marks(new HeldStore(board(issue("AA1", "Backlog", MARK))), queue).settle();

        assertThat(queue.taken).as("nothing is cleared").hasSize(1);
        assertThat(record.value.markings()).as("looked at again later").containsKey("plan-2");
        assertThat(told).as("told, never silent").hasSize(1);
    }

    @Test
    void aSecondMarkingOfADraftIsWrittenUnderAGroupOfItsOwn() {
        // Harm: the queue answers the second marking as the first one, already made, and the plan
        // runs on issues that carry no mark.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        final Plan draft = plan("plan-2", PlanState.DRAFT, "AA1");
        final PlanMarks marks = marks(new HeldStore(board), queue);
        queue.answers.add(new CommandOutcome.Done(board(issue("AA1", "Backlog", MARK)), Map.of()));
        assertThatThrownBy(
                        () ->
                                marks.released(
                                        draft,
                                        board,
                                        () -> {
                                            throw WorkRefusal.planChanged("demo");
                                        }))
                .isInstanceOf(WorkRefusal.class);

        marks.released(draft, board, () -> "released");

        assertThat(queue.plans())
                .as("marked, cleared, marked again")
                .containsExactly(Map.of("AA1", MARK), Map.of("AA1", ""), Map.of("AA1", MARK));
        assertThat(queue.taken.stream().map(CommandGroup::id).toList())
                .as("each under an id of its own")
                .doesNotHaveDuplicates();
    }

    @Test
    void aSecondReleaseOfADraftBesideTheFirstIsRefusedAndTouchesNoMark() {
        // Harm: the second one's failure clears the marks the first one's plan runs under.
        final Board board = board(issue("AA1", "Backlog", null));
        final Groups queue = new Groups();
        final Plan draft = plan("plan-2", PlanState.DRAFT, "AA1");
        final PlanMarks marks = marks(new HeldStore(board), queue);

        marks.released(
                draft,
                board,
                () -> {
                    assertThatThrownBy(() -> marks.released(draft, board, () -> "second"))
                            .isInstanceOf(StoreException.Busy.class);
                    marks.settle();
                    return "first";
                });

        assertThat(queue.plans()).as("the marks alone").containsExactly(Map.of("AA1", MARK));
    }

    /** A note of a release that added AA3 to the blockers of AA1, its groups ended. */
    private void noted() {
        record.value =
                record.value.withMarkings(
                        record.value.generation() + 1,
                        Map.of(
                                "plan-2",
                                new org.fuin.porelo.planner.core.work.Marking(
                                        List.of("00000000-0000-0000-0000-000000000001"),
                                        List.of("AA1"),
                                        Map.of("AA1", List.of("AA3")),
                                        null)));
    }

    /** AA1 with the blockers given, AA3 and AA4 beside it. */
    private static Board blocked(final String... blockers) {
        final Issue plain = issue("AA1", "Backlog", null);
        return board(
                new Issue(
                        plain.id(),
                        plain.repository(),
                        plain.title(),
                        plain.state(),
                        plain.size(),
                        List.of(blockers),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        30.0,
                        null),
                issue("AA3", "Backlog", null),
                issue("AA4", "Backlog", null));
    }

    private static List<List<String>> blockersWritten(final Groups queue) {
        return blockersWritten(queue, 0);
    }

    /** The blockers each group after the first ones writes. */
    private static List<List<String>> blockersWritten(final Groups queue, final int first) {
        return queue.taken.stream()
                .skip(first)
                .flatMap(group -> group.commands().stream())
                .map(command -> ((Command.SetBlockers) command).blockedBy())
                .toList();
    }

    @Test
    void aPlanThatEverRanKeepsItsBlockersAndADeletedDraftKeepsNone() {
        // Harm: the note of a plan that ran outlives a failed write, and its blockers go once the
        // plan ended; or those of a deleted draft hold their issue for good.
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        final Inputs needs =
                new Inputs(
                        List.of(),
                        Map.of(),
                        Map.of("AA1", List.of("AA3")),
                        Map.of(),
                        null,
                        Map.of());
        for (final Plan ran :
                List.of(
                        plan("plan-2", PlanState.RUNNING, "AA1"),
                        plan("plan-2", PlanState.ENDED, "AA1"))) {
            noted();
            recorded = with(ran, needs, ran.ended());

            marks(new HeldStore(blocked("AA3")), queue).settle();

            assertThat(queue.taken).as("nothing written, %s", ran.state()).isEmpty();
            assertThat(record.value.markings()).as("the note dropped").isEmpty();
        }
        noted();
        recorded = with(plan("plan-2", PlanState.ENDED, "AA1"), needs, PlanReasons.DRAFT_DELETED);

        marks(new HeldStore(blocked("AA3", "AA4")), queue).settle();

        assertThat(blockersWritten(queue))
                .as("the deleted draft's")
                .containsExactly(List.of("AA4"));
        assertThat(record.value.markings()).isEmpty();
    }

    private static Plan with(
            final Plan plan,
            final Inputs inputs,
            final org.fuin.porelo.planner.core.plan.@Nullable Reason ended) {
        return new Plan(
                plan.id(),
                plan.state(),
                plan.revision(),
                plan.started(),
                plan.scope(),
                plan.bounds(),
                inputs,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                ended);
    }

    @Test
    void aBlockerThePersonSetWhileTheMarksWereWrittenIsNotTheReleases() {
        // Harm: the refused release takes off a blocker it never wrote, and the person's issue
        // starts too early.
        final Board board = blocked();
        final Board marked = blocked("AA3");
        final HeldStore store = new HeldStore(marked);
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        queue.answers.add(new CommandOutcome.Done(marked, Map.of()));

        assertThatThrownBy(
                        () ->
                                marks(store, queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1"),
                                                board,
                                                Map.of("AA1", List.of("AA3")),
                                                () -> {
                                                    throw WorkRefusal.planChanged("demo");
                                                }))
                .isInstanceOf(WorkRefusal.class);

        assertThat(queue.taken)
                .as("the marks alone, no blocker set or taken off")
                .singleElement()
                .satisfies(
                        group ->
                                assertThat(group.commands())
                                        .hasOnlyElementsOfType(Command.Write.class));
        assertThat(record.value.markings()).isEmpty();
    }

    /** A release of plan-2 that would have AA1 wait for AA3, refused by one of its writes. */
    private void refusedRelease(final PlanMarks marks, final Board board, final String... by) {
        assertThatThrownBy(
                        () ->
                                marks.released(
                                        plan("plan-2", PlanState.DRAFT, "AA1"),
                                        board,
                                        Map.of("AA1", List.of(by)),
                                        () -> "released"))
                .isInstanceOf(StoreException.class);
    }

    private static CommandOutcome changed(final Command refused) {
        return new CommandOutcome.Refused(
                refused, new StoreException.Changed(List.of("AA1")), List.of(), List.of());
    }

    @Test
    void aBlockerThePersonSetStaysWhenTheMarksOfAReleaseAreRefused() {
        // Harm: the release never sent its blocker, yet its clean-up takes off the same one the
        // person set meanwhile, and the person's issue starts too early.
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        queue.answers.add(changed(new Command.Comment("c1", "AA1", "x")));

        refusedRelease(marks(new HeldStore(blocked("AA3")), queue), blocked(), "AA3");

        assertThat(queue.taken).as("the marks alone, no blocker taken off").hasSize(1);
        assertThat(record.value.markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void theBlockersOfAnEarlierAttemptAreStillTakenOffWhenTheMarksAreRefused() {
        // Harm: with this attempt's blocker the clean-up forgets what an earlier refused release
        // added, which then holds its issue for good.
        noted();
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        queue.answers.add(changed(new Command.Comment("c1", "AA1", "x")));

        refusedRelease(marks(new HeldStore(blocked("AA3", "AA4")), queue), blocked("AA3"), "AA4");

        assertThat(blockersWritten(queue, 1))
                .as("the earlier one goes, the person's stays")
                .containsExactly(List.of("AA4"));
        assertThat(record.value.markings()).isEmpty();
    }

    @Test
    void aBlockerThePersonSetStaysWhenAStopKeptTheReleasesFromTheQueue() {
        // Harm: the note tells the next start of a blocker that was never sent, and the start
        // takes off the same one the person set meanwhile.
        final Groups queue = new Groups();
        queue.onTaken =
                () -> {
                    if (!queue.taken.isEmpty()) {
                        throw new AssertionError("stopped before the queue took the blockers");
                    }
                };
        assertThatThrownBy(
                        () ->
                                marks(new HeldStore(blocked()), queue)
                                        .released(
                                                plan("plan-2", PlanState.DRAFT, "AA1"),
                                                blocked(),
                                                Map.of("AA1", List.of("AA3")),
                                                () -> "released"))
                .isInstanceOf(AssertionError.class);
        assertThat(record.value.markings()).as("noted").containsKey("plan-2");
        queue.onTaken = () -> {};
        queue.known = new CommandQueue.Known.NeverTaken();

        marks(new HeldStore(blocked("AA3")), queue).settle();

        assertThat(queue.taken).as("the marks alone, no blocker taken off").hasSize(1);
        assertThat(record.value.markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void aBlockerThePersonSetFirstStaysWhenTheReleasesIsRefusedAsChanged() {
        // Harm: the person sets the same blocker right before the release's is written; that one
        // is refused as changed, and the clean-up takes the person's off.
        final Groups queue = new Groups();
        queue.ends = true;
        queue.known = new CommandQueue.Known.Untold(List.of(), Map.of("AA1", List.of()));
        queue.answers.add(new CommandOutcome.Done(blocked(), Map.of()));
        queue.answers.add(changed(new Command.Comment("c1", "AA1", "x")));

        refusedRelease(marks(new HeldStore(blocked("AA3")), queue), blocked(), "AA3");

        assertThat(queue.taken).as("the marks and the refused blocker").hasSize(2);
        assertThat(record.value.markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void takingBlockersAwayNeverPassesASaveThePersonMadeBefore() {
        // Harm: the person's save of the same issue, made first, is refused as changed and held.
        noted();
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        queue.behind = true;
        final HeldStore store = new HeldStore(blocked("AA3"));

        marks(store, queue).settle();

        assertThat(queue.taken).as("while the person's save waits").isEmpty();
        assertThat(record.value.markings()).as("looked at again later").containsKey("plan-2");

        queue.behind = false;
        store.board = blocked("AA4", "AA3");
        marks(store, queue).settle();

        assertThat(blockersWritten(queue))
                .as("worked out on the board the person's save left")
                .containsExactly(List.of("AA4"));
        assertThat(queue.open).as("each place given up").isZero();
        assertThat(record.value.markings()).isEmpty();
    }

    @Test
    void aConflictWhileTakingBlockersAwayIsWorkedOutAnew() {
        // Harm: a person's write at the tracker between the read and the write leaves the refused
        // release's blocker for good, or is written over.
        noted();
        final Groups queue = new Groups();
        queue.known = new CommandQueue.Known.Written(List.of());
        final HeldStore store = new HeldStore(blocked("AA3"));
        queue.onTaken =
                () -> {
                    queue.onTaken = () -> {};
                    store.board = blocked("AA3", "AA4");
                    queue.answers.add(
                            new CommandOutcome.Refused(
                                    new Command.Comment("c", "AA1", "x"),
                                    new StoreException.Changed(List.of("AA1")),
                                    false,
                                    List.of(),
                                    List.of()));
                };

        marks(store, queue).settle();

        assertThat(blockersWritten(queue))
                .as("the second try on the board read anew")
                .isEqualTo(List.of(List.of(), List.of("AA4")));
        assertThat(record.value.markings()).isEmpty();
    }

    /** One plan, read as given. */
    private static Map<String, Supplier<@Nullable Plan>> plans(
            final String id, final Supplier<@Nullable Plan> read) {
        final Map<String, Supplier<@Nullable Plan>> plans = new LinkedHashMap<>();
        plans.put(id, read);
        return plans;
    }
}
