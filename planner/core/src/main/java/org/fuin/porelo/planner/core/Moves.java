package org.fuin.porelo.planner.core;

import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * Checks a batch of moves against the board a window shows and answers what saving them writes: all
 * of them, or a refusal and nothing.
 */
public final class Moves {

    /** The closed state that is not completed work. */

    /** The most code points a move's reason holds. */
    public static final int MOST_REASON = Writes.Reason.MOST;

    private Moves() {}

    /**
     * One move as the window sends it. An open story follows its issues: it is moved to close it,
     * through a waiting state's box, which carries its issues standing before that state in the
     * workflow, or, with no issue left to follow, to its own state before building; a closed story
     * is reopened only into the first state, carrying none of its issues.
     *
     * @param story whether it moves a story rather than an issue
     * @param id the story's or the issue's id
     * @param to the state it moves to
     * @param reason the person's one sentence why the item is closed, trimmed, or null for none; a
     *     blank one counts as none
     */
    public record Move(boolean story, String id, String to, @Nullable String reason) {

        /** Trims the reason; a blank one is none. */
        public Move {
            reason = reason == null || reason.isBlank() ? null : reason.strip();
        }

        /**
         * One plain move.
         *
         * @param story whether it moves a story rather than an issue
         * @param id the story's or the issue's id
         * @param to the state it moves to
         */
        public Move(final boolean story, final String id, final String to) {
            this(story, id, to, null);
        }
    }

    /** Answers whether this planner's work record holds a run over an issue or its stories. */
    @FunctionalInterface
    public interface Runs {

        /**
         * Answers whether a run works the issue, by itself or through a story that holds it.
         *
         * @param issue the issue's id
         * @param stories the stories holding the issue, directly or as a sub-issue
         * @return whether the work record holds such a run
         */
        boolean over(String issue, Set<String> stories);
    }

    /**
     * What a checked batch writes.
     *
     * @param issues each issue's new state, by id
     * @param stories each story the batch closes or reopens, with the state it is moved to, by id
     * @param moved the issues the batch moved, each once, as the window expects them in its answer
     * @param issueReasons the reasons kept with the issues the batch closes, by id
     * @param storyReasons the reasons kept with the stories the batch moves into a closed state, by
     *     id
     * @param priorities each story raised because an issue the batch gives back to the work stands
     *     above it, with its new priority, by id
     */
    public record Planned(
            Map<String, String> issues,
            Map<String, String> stories,
            List<String> moved,
            Map<String, Writes.Reason> issueReasons,
            Map<String, Writes.Reason> storyReasons,
            Map<String, String> priorities) {

        /**
         * A plan that raises no story.
         *
         * @param issues each issue's new state, by id
         * @param stories each story's new state, by id
         * @param moved the issues moved
         * @param issueReasons the reasons kept with the issues
         * @param storyReasons the reasons kept with the stories
         */
        public Planned(
                final Map<String, String> issues,
                final Map<String, String> stories,
                final List<String> moved,
                final Map<String, Writes.Reason> issueReasons,
                final Map<String, Writes.Reason> storyReasons) {
            this(issues, stories, moved, issueReasons, storyReasons, Map.of());
        }

        /** Copies the maps and lists and keeps their order. */
        public Planned {
            issues = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(issues));
            stories = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(stories));
            moved = List.copyOf(moved);
            issueReasons = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(issueReasons));
            storyReasons = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(storyReasons));
            priorities = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(priorities));
        }

        /**
         * Answers whether saving changes nothing: no state is written and no reason kept.
         *
         * @return whether there is nothing to save
         */
        public boolean none() {
            return issues.isEmpty()
                    && stories.isEmpty()
                    && issueReasons.isEmpty()
                    && storyReasons.isEmpty()
                    && priorities.isEmpty();
        }

        /**
         * Answers the writes that save the batch.
         *
         * @return the writes
         */
        public Writes writes() {
            return new Writes(issues, stories, Map.of(), priorities, issueReasons, storyReasons);
        }
    }

    /** A batch refused, with the name and the parameters the window reads. */
    public static final class Refused extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String name;

        private final Map<String, String> parameters;

        /**
         * Makes a refusal.
         *
         * @param name the refusal's name
         * @param detail the words the window shows
         * @param parameters its parameters, in order
         */
        public Refused(
                final String name, final String detail, final Map<String, String> parameters) {
            super(detail);
            this.name = name;
            this.parameters =
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        }

        /**
         * Answers the refusal's name.
         *
         * @return the name
         */
        public String name() {
            return name;
        }

        /**
         * Answers the refusal's parameters.
         *
         * @return the parameters, in order
         */
        public Map<String, String> parameters() {
            return parameters;
        }
    }

    /**
     * Checks a batch of moves.
     *
     * @param board the board the window shows; its work rules name the states entered only by work
     * @param moves the moves, in the order sent
     * @param runs answers the runs of this planner over an issue an agent works
     * @return what saving the batch writes
     * @throws Refused when any move is refused; nothing is written then
     */
    public static Planned check(final Board board, final List<Move> moves, final Runs runs) {
        return plan(board, moves, runs).planned();
    }

    /**
     * Answers what a batch of moves would do and what it can do harm by, writing nothing.
     *
     * @param board the board the window shows
     * @param moves the moves, in the order sent
     * @param running answers the work running over the items the batch touches
     * @param runs answers the runs of this planner over an issue an agent works
     * @return the preview
     * @throws Refused when the save would refuse the batch
     */
    public static MovePreview preview(
            final Board board,
            final List<Move> moves,
            final MovePreview.Running running,
            final Runs runs) {
        return MovePreview.of(board, moves, plan(board, moves, runs), running);
    }

    /**
     * The issues a batch touches: each issue moved by itself, and each issue of a story moved with
     * every sub-issue of it, as a run's ownership reads them.
     *
     * @param board the board
     * @param moves the moves
     * @return the issues' ids
     */
    public static Set<String> touched(final Board board, final List<Move> moves) {
        final Set<String> affected = new LinkedHashSet<>();
        for (final Move move : moves) {
            if (!move.story()) {
                affected.add(move.id());
                continue;
            }
            final Story story = board.story(move.id()).orElse(null);
            if (story == null) {
                continue;
            }
            affected.addAll(story.issues());
            final BoardIndex index = BoardIndex.of(board);
            final Set<Issue> below = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            story.issues().forEach(parent -> below.addAll(index.children(parent)));
            below.stream().sorted(index.issueOrder()).forEach(issue -> affected.add(issue.id()));
        }
        return affected;
    }

    /**
     * The stories whose running work a batch moves under: each story it moves, and each story
     * holding an issue it moves by itself, directly or as a sub-issue, as a run's ownership reads
     * them.
     *
     * @param board the board
     * @param moves the moves
     * @return the stories' ids
     */
    public static Set<String> stories(final Board board, final List<Move> moves) {
        final Set<String> stories = new LinkedHashSet<>();
        for (final Move move : moves) {
            if (move.story()) {
                stories.add(move.id());
                continue;
            }
            final Set<String> lineage = new HashSet<>();
            @Nullable String id = move.id();
            while (id != null && lineage.add(id)) {
                id = parentOf(board, id);
            }
            final BoardIndex index = BoardIndex.of(board);
            final Set<Story> holders = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            lineage.forEach(each -> holders.addAll(index.stories(each)));
            holders.stream().sorted(index.storyOrder()).forEach(story -> stories.add(story.id()));
        }
        return stories;
    }

    /**
     * A checked batch with what its preview reads: the planned writes, each issue's state after the
     * batch and the issues each story's move carried.
     */
    record Plan(Planned planned, Map<String, String> states, Map<String, List<String>> along) {}

    private static Plan plan(final Board board, final List<Move> moves, final Runs runs) {
        final Workflow workflow = board.workflow();
        if (!board.work().faults().isEmpty()) {
            // A working state whose rule could not be read would be entered without its work.
            final String reason =
                    "The work rules have faults: " + String.join("; ", board.work().faults());
            throw new Refused("MoveNotAllowed", reason, item("", "", "", reason));
        }
        final Set<String> working = board.work().rules().keySet();
        final Set<String> seen = new HashSet<>();
        for (final Move move : moves) {
            checkOne(board, working, move, seen, runs);
        }
        final Map<String, String> states = new LinkedHashMap<>();
        // An issue held back, or in a state the workflow does not know, is moved only by its own
        // move, never carried along or chosen as a story's earliest.
        board.issues().stream()
                .filter(issue -> placed(board, issue))
                .forEach(issue -> states.put(issue.id(), issue.state()));
        final Map<String, String> onBoard = Map.copyOf(states);
        final Map<String, String> issues = new LinkedHashMap<>();
        final Set<String> moved = new LinkedHashSet<>();
        final Map<String, List<String>> along = new LinkedHashMap<>();
        final Map<String, Writes.Reason> reasons = new LinkedHashMap<>();
        final Map<String, Writes.Reason> storyReasons = new LinkedHashMap<>();
        // Story moves first, so an issue's own move in the same batch wins, as the window shows it.
        for (final Move move : moves) {
            if (move.story()) {
                // A story reopened carries none: it follows its issues again. Taken by a waiting
                // state's box, it carries the work standing before that state in the workflow, so
                // it
                // stands there by its issues too; moved to its own state, it carries none. Closed
                // as done, it finishes the work that reached the person's test; rejected, all its
                // open work.
                final List<String> carried;
                if (!workflow.closed().contains(move.to())) {
                    carried =
                            throughBox(board, move)
                                    ? entering(
                                            workflow,
                                            board,
                                            story(board, move.id()),
                                            move.to(),
                                            states)
                                    : List.of();
                } else if (completed(workflow, move.to())) {
                    carried = finished(board, story(board, move.id()), move.to(), onBoard, states);
                } else {
                    carried = stillOpen(workflow, board, story(board, move.id()), states);
                }
                along.put(move.id(), carried);
                for (final String id : carried) {
                    states.put(id, move.to());
                    issues.put(id, move.to());
                    moved.add(id);
                    final String reason = move.reason();
                    if (reason != null) {
                        reasons.put(id, new Writes.Reason(move.to(), reason));
                    }
                }
                final String reason = move.reason();
                if (reason != null && move.to().equals(story(board, move.id()).state())) {
                    // The same move sent again, the story standing in its target already: an
                    // issue of it standing there too keeps the reason, so a save whose comment
                    // failed after the close writes it now; the store writes a comment it finds
                    // standing only once. On a first move, only the issues it closes keep one.
                    for (final String id :
                            known(
                                    withSubIssues(board, story(board, move.id()).issues()),
                                    onBoard)) {
                        if (move.to().equals(onBoard.get(id))) {
                            reasons.putIfAbsent(id, new Writes.Reason(move.to(), reason));
                        }
                    }
                }
                if (reason != null) {
                    // Also when it stands there already: a save whose comment failed is sent again.
                    storyReasons.put(move.id(), new Writes.Reason(move.to(), reason));
                }
            }
        }
        for (final Move move : moves) {
            if (!move.story()) {
                states.put(move.id(), move.to());
                issues.put(move.id(), move.to());
                moved.add(move.id());
                // An issue's own move wins entirely, a story's reason too.
                reasons.remove(move.id());
                final String reason = move.reason();
                if (reason != null) {
                    reasons.put(move.id(), new Writes.Reason(move.to(), reason));
                }
            }
        }
        for (final Move move : moves) {
            if (move.story() && completed(workflow, move.to())) {
                checkCarriedParents(board, move, along.getOrDefault(move.id(), List.of()), states);
            }
        }
        checkParents(board, workflow, states, moved);
        for (final Move move : moves) {
            if (move.story() && completed(workflow, move.to())) {
                checkCompleted(board, story(board, move.id()), move.to(), states, true);
            }
        }
        // A story's own write is its close or its reopen; one standing in its target already
        // writes nothing.
        final Map<String, String> stories = new LinkedHashMap<>();
        for (final Move move : moves) {
            if (move.story() && !move.to().equals(story(board, move.id()).state())) {
                stories.put(move.id(), move.to());
            }
        }
        // Only a changed head is written; the window still hears of every issue it moved. An issue
        // whose tracker's open or closed state disagrees with its state keeps a move into the
        // state it shows, which closes or reopens it there.
        board.issues()
                .forEach(
                        issue -> {
                            if (issue.state().equals(issues.get(issue.id()))
                                    && !issue.disagreesWithTracker()) {
                                issues.remove(issue.id());
                            }
                        });
        return new Plan(
                new Planned(
                        issues,
                        stories,
                        List.copyOf(moved),
                        reasons,
                        storyReasons,
                        raised(board, issues)),
                states,
                along);
    }

    /**
     * The stories an issue given back to the work leaves below it, raised in the same save.
     *
     * @throws Refused {@code MoveNotAllowed} when a story to raise cannot be set
     */
    private static Map<String, String> raised(final Board board, final Map<String, String> issues) {
        if (issues.isEmpty()) {
            return Map.of();
        }
        final Board after = StoryRules.withStates(board, issues);
        final Map<String, String> raised =
                StoryRules.raisedBy(board, after, StoryRules.opened(board, after));
        for (final Map.Entry<String, String> story : raised.entrySet()) {
            Priorities.check(board, story.getKey(), story.getValue(), false);
        }
        return raised;
    }

    private static void checkOne(
            final Board board,
            final Set<String> working,
            final Move move,
            final Set<String> seen,
            final Runs runs) {
        final String kind = move.story() ? "story" : "issue";
        if (move.id().isEmpty() || !seen.add(kind + " " + move.id())) {
            throw new Refused(
                    "MoveNotAllowed",
                    "Each move must name exactly one item, once.",
                    item(move.id(), "", move.to(), "Each move must name exactly one item, once."));
        }
        final Optional<String> held = board.holdsMove(move.id());
        if (held.isPresent()) {
            throw new Refused(
                    "MoveNotAllowed", held.get(), item(move.id(), "", move.to(), held.get()));
        }
        final String from;
        boolean manual = false;
        if (move.story()) {
            from =
                    board.story(move.id())
                            .orElseThrow(
                                    () ->
                                            new Refused(
                                                    "NoSuchStory",
                                                    "There is no story " + move.id() + ".",
                                                    Map.of("story", move.id())))
                            .state();
        } else {
            final Issue issue =
                    board.issue(move.id())
                            .orElseThrow(
                                    () ->
                                            new Refused(
                                                    "NoSuchIssue",
                                                    "There is no issue " + move.id() + ".",
                                                    Map.of("issue", move.id())));
            from = issue.state();
            manual = issue.worker() == Worker.MANUAL;
        }
        if (move.story()
                && from.equals(move.to())
                && !board.workflow().closed().contains(from)
                && board.workflow().states().contains(from)) {
            // An open story moved to the state it stands in is no move: nothing is judged but a
            // reason, which only a close takes, and the answer is that nothing changed.
            checkReason(board.workflow(), move, from);
            return;
        }
        // A closed story's reopen enters the first state whatever its kind, as the Reopen box does;
        // it carries none of its issues, so no work is entered without its run.
        final boolean reopen =
                move.story()
                        && board.workflow().closed().contains(from)
                        && move.to().equals(board.workflow().states().get(0));
        if (working.contains(move.to()) && !manual && !reopen) {
            checkWorkElsewhere(board, move, runs);
        }
        if (!board.workflow().states().contains(move.to())) {
            throw notConfigured(move.id(), from, move.to());
        }
        // Checked after the destination itself, so a story dropped on a working state still reads
        // as entered only by its work.
        final Workflow workflow = board.workflow();
        final boolean fromClosed = workflow.closed().contains(from);
        final boolean toClosed = workflow.closed().contains(move.to());
        if (move.story()
                && fromClosed
                && !toClosed
                && !move.to().equals(workflow.states().get(0))) {
            final String reason =
                    "A closed story is reopened only into " + workflow.states().get(0) + ".";
            throw new Refused("MoveNotAllowed", reason, item(move.id(), from, move.to(), reason));
        }
        if (move.story()
                && !fromClosed
                && !toClosed
                && board.noIssueLeft(move.id())
                && workflow.beforeBuilding(move.to())) {
            // No issue left to follow, none or only rejected ones: the story stands in its own
            // state, which may be any before building, so the board and its tracker agree.
            checkReason(workflow, move, from);
            return;
        }
        if (move.story()
                && (!fromClosed && !toClosed && !workflow.boxTakes(from, move.to())
                        || fromClosed && toClosed && !from.equals(move.to()))) {
            // Otherwise a story is moved only through a box, by its reopen or by starting its work;
            // a closed story moved to its own state writes nothing.
            final String reason =
                    "An open story follows its issues; it is moved only through a box, or reopened"
                            + " once closed.";
            throw new Refused("MoveNotAllowed", reason, item(move.id(), from, move.to(), reason));
        }
        checkReason(board.workflow(), move, from);
    }

    /**
     * A reason is one plain sentence, kept only with a move that closes its item: never on a move
     * into an open state, or on an issue standing in its target already, so no reason is ever
     * dropped unsaid.
     */
    private static void checkReason(final Workflow workflow, final Move move, final String from) {
        final String given = move.reason();
        if (given == null) {
            return;
        }
        final String reason;
        final String refused = Writes.Reason.refusal(given);
        if (refused != null) {
            reason = refused;
        } else if (!workflow.closed().contains(move.to())) {
            reason = "A reason is taken only with a move into a closed state.";
        } else if (!move.story() && from.equals(move.to())) {
            reason =
                    "It is in that state already; a reason goes only with the move that closes it.";
        } else {
            return;
        }
        throw new Refused("MoveNotAllowed", reason, item(move.id(), from, move.to(), reason));
    }

    /**
     * An agent's issue enters a working state by hand only as work started elsewhere, while no run
     * of this planner works it or its story, so a hand move never stands beside a task of a run; a
     * story enters one only by starting its work.
     */
    private static void checkWorkElsewhere(final Board board, final Move move, final Runs runs) {
        final String reason;
        if (move.story()) {
            reason =
                    move.to()
                            + " is entered only by starting its work; a story is never moved there"
                            + " by hand.";
        } else if (runs.over(move.id(), stories(board, List.of(move)))) {
            reason =
                    move.to()
                            + " is entered only by its work while a run of this planner works the"
                            + " issue or its story.";
        } else {
            return;
        }
        final Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("item", move.id());
        parameters.put("to", move.to());
        throw new Refused("EnteredOnlyByWork", reason, parameters);
    }

    /**
     * After the batch, no parent the batch moves stands in a closed state while a sub-issue of it
     * is open, nor any parent of a sub-issue it moves; a closed parent over open work elsewhere on
     * the board refuses no move that leaves both alone.
     */
    private static void checkParents(
            final Board board,
            final Workflow workflow,
            final Map<String, String> states,
            final Set<String> moved) {
        final Map<String, @Nullable String> parents = new LinkedHashMap<>();
        board.issues().forEach(issue -> parents.put(issue.id(), issue.parent()));
        for (final Map.Entry<String, @Nullable String> sub : parents.entrySet()) {
            final String parent = sub.getValue();
            final String state = states.get(sub.getKey());
            final String parentState = parent == null ? null : states.get(parent);
            if (parent != null
                    && (moved.contains(parent) || moved.contains(sub.getKey()))
                    && state != null
                    && parentState != null
                    && workflow.closed().contains(parentState)
                    && !workflow.closed().contains(state)) {
                final String reason =
                        "Its sub-issue "
                                + sub.getKey()
                                + " stands in "
                                + state
                                + ", which is not closed.";
                throw new Refused(
                        "MoveNotAllowed",
                        reason,
                        item(
                                parent,
                                of(board.issue(parent).map(Issue::state)),
                                parentState,
                                reason));
            }
        }
    }

    /**
     * Whether a state completes the work: the workflow's first closed state; a later one closes as
     * not planned, whatever it is named.
     */
    static boolean completed(final Workflow workflow, final String state) {
        return workflow.closed().indexOf(state) == 0;
    }

    /** Whether a state closes as not planned: a closed state after the first. */
    private static boolean rejecting(final Workflow workflow, final @Nullable String state) {
        return state != null && workflow.closed().indexOf(state) > 0;
    }

    /**
     * A story is completed only once each of its issues stands closed or in the state the last work
     * of the rules leads to, where finished work waits for the person's test; one whose store could
     * not name every issue of it never is, since an issue left out may still be open.
     */
    private static void checkCompleted(
            final Board board,
            final Story story,
            final String to,
            final Map<String, String> states,
            final boolean afterMoves) {
        if (!story.issuesWhole()) {
            final String reason =
                    "Not every issue of it is on the board, so whether all are done cannot be told.";
            throw new Refused(
                    "MoveNotAllowed", reason, item(story.id(), story.state(), to, reason));
        }
        // An issue in doubt counts as open: finishing over it would close work no one can see. One
        // held by its state alone is judged once the batch's own moves are known, in the state
        // a move of the batch gives it; without one it stays in doubt.
        for (final String id : withSubIssues(board, story.issues())) {
            final Optional<String> held = board.holdsEdit(id);
            final boolean stateAlone = board.holdsMove(id).isEmpty();
            if (held.isPresent() && !(stateAlone && (!afterMoves || states.containsKey(id)))) {
                throw new Refused(
                        "MoveNotAllowed",
                        held.get(),
                        item(story.id(), story.state(), to, held.get()));
            }
        }
        final Optional<String> done = lastDone(board);
        final Set<String> finished = new HashSet<>(board.workflow().closed());
        done.ifPresent(finished::add);
        final List<String> open =
                known(withSubIssues(board, story.issues()), states).stream()
                        .filter(id -> !finished.contains(states.get(id)))
                        .toList();
        if (!open.isEmpty()) {
            final String reason =
                    "Its issues "
                            + open.stream()
                                    .map(id -> id + ":" + states.get(id))
                                    .collect(Collectors.joining(", "))
                            + done.map(state -> " stand neither in " + state + " nor closed.")
                                    .orElse(" are not closed.");
            throw new Refused(
                    "MoveNotAllowed", reason, item(story.id(), story.state(), to, reason));
        }
    }

    /**
     * The issues a story's move to a completed state finishes with it: each of its issues and their
     * sub-issues standing in the last done state on the board before any other move of the batch,
     * and not taken elsewhere by an earlier story move of it, so only work that reached the
     * person's test is finished, whatever order the moves come in.
     */
    private static List<String> finished(
            final Board board,
            final Story story,
            final String to,
            final Map<String, String> onBoard,
            final Map<String, String> states) {
        checkCompleted(board, story, to, onBoard, false);
        final Optional<String> done = lastDone(board);
        if (done.isEmpty()) {
            return List.of();
        }
        return known(withSubIssues(board, story.issues()), onBoard).stream()
                .filter(id -> done.get().equals(onBoard.get(id)))
                .filter(id -> done.get().equals(states.get(id)))
                .toList();
    }

    /**
     * Refuses a story's move that finishes an issue whose parent the batch leaves rejected, so work
     * under a rejected issue is never finished as accepted, the parent's own move included.
     */
    private static void checkCarriedParents(
            final Board board,
            final Move move,
            final List<String> carried,
            final Map<String, String> states) {
        for (final String id : carried) {
            final @Nullable String parent = board.issue(id).map(Issue::parent).orElse(null);
            final @Nullable String parentState = parent == null ? null : states.get(parent);
            if (move.to().equals(states.get(id))
                    && parent != null
                    && rejecting(board.workflow(), parentState)) {
                final Story story = story(board, move.id());
                final String reason =
                        "Its issue "
                                + id
                                + " would be finished under "
                                + parent
                                + ", which is "
                                + parentState
                                + ".";
                throw new Refused(
                        "MoveNotAllowed",
                        reason,
                        item(story.id(), story.state(), move.to(), reason));
            }
        }
    }

    /** The state the last work of the rules leads to, where finished work waits for its test. */
    private static Optional<String> lastDone(final Board board) {
        return board.work().rules().values().stream()
                .map(WorkRule::done)
                .max(Comparator.comparingInt(board.workflow().states()::indexOf));
    }

    /**
     * A story's issues followed by their sub-issues at any depth, so open work under one counts.
     */
    private static List<String> withSubIssues(final Board board, final List<String> issues) {
        final Set<String> all = new LinkedHashSet<>(issues);
        final BoardIndex index = BoardIndex.of(board);
        // Only an issue below one of them can join, so the passes read those alone: each id once,
        // at the place of its first issue, under the parent of its last, in the board's order.
        final Set<String> below = new HashSet<>();
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(all);
        while (!pending.isEmpty()) {
            for (final Issue child : index.children(pending.remove())) {
                if (below.add(child.id())) {
                    pending.add(child.id());
                }
            }
        }
        final List<Issue> firsts =
                below.stream()
                        .map(id -> index.issues(id).getFirst())
                        .sorted(index.issueOrder())
                        .toList();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (final Issue first : firsts) {
                final String parent = index.issues(first.id()).getLast().parent();
                if (parent != null && all.contains(parent) && all.add(first.id())) {
                    grew = true;
                }
            }
        }
        return List.copyOf(all);
    }

    /** An issue's parent on the board. */
    private static @Nullable String parentOf(final Board board, final String id) {
        return board.issue(id).map(Issue::parent).orElse(null);
    }

    /**
     * The open issues a story's rejection closes with it: each of its issues and their sub-issues
     * at any depth that stands in an open state of the workflow, so no open work is left under a
     * rejected story.
     */
    private static List<String> stillOpen(
            final Workflow workflow,
            final Board board,
            final Story story,
            final Map<String, String> states) {
        return known(withSubIssues(board, story.issues()), states).stream()
                .filter(
                        id ->
                                workflow.states().contains(states.get(id))
                                        && !workflow.closed().contains(states.get(id)))
                .toList();
    }

    /**
     * Whether an open story's move into an open state goes through that state's box rather than to
     * its own state with no issue left to follow, which carries none.
     */
    private static boolean throughBox(final Board board, final Move move) {
        final Workflow workflow = board.workflow();
        final String from = story(board, move.id()).state();
        return !workflow.closed().contains(from)
                && !(board.noIssueLeft(move.id()) && workflow.beforeBuilding(move.to()))
                && workflow.boxTakes(from, move.to());
    }

    /**
     * The issues a story taken by a waiting state's box carries into it: each of its issues and
     * their sub-issues standing in an open state before it in the workflow's order.
     *
     * @throws Refused {@code MoveNotAllowed} when one of them is held, so none is moved silently
     *     past its hold
     */
    private static List<String> entering(
            final Workflow workflow,
            final Board board,
            final Story story,
            final String to,
            final Map<String, String> states) {
        final List<String> before =
                workflow.states().subList(0, Math.max(0, workflow.states().indexOf(to))).stream()
                        .filter(state -> !workflow.closed().contains(state))
                        .toList();
        for (final String id : withSubIssues(board, story.issues())) {
            final Optional<Issue> issue = board.issue(id);
            final Optional<String> held = board.holdsEdit(id);
            if (issue.isPresent() && before.contains(issue.get().state()) && held.isPresent()) {
                throw new Refused(
                        "MoveNotAllowed",
                        held.get(),
                        item(story.id(), story.state(), to, held.get()));
            }
        }
        return known(withSubIssues(board, story.issues()), states).stream()
                .filter(id -> before.contains(states.get(id)))
                .toList();
    }

    /** Those of the issues the states name, in their order. */
    private static List<String> known(final List<String> issues, final Map<String, String> states) {
        return issues.stream().filter(states::containsKey).toList();
    }

    /** A story the batch names, which its first check found on the board. */
    private static Story story(final Board board, final String id) {
        return board.story(id).orElseThrow();
    }

    /**
     * Whether a story's move may carry the issue or judge its fit by it: no move or edit of it is
     * held back, and its state is one of the workflow's. An issue its tracker has closed under an
     * open state is judged by that state, so a story's close sets it right as its own move does.
     */
    static boolean placed(final Board board, final Issue issue) {
        return board.workflow().states().contains(issue.state())
                && board.holdsEdit(issue.id()).isEmpty();
    }

    private static String of(final Optional<String> value) {
        return value.orElse("");
    }

    /**
     * The refusal of a move to a state the workflow does not name.
     *
     * @param id the item's id
     * @param from the state it stands in
     * @param to the state asked for
     * @return the refusal
     */
    public static Refused notConfigured(final String id, final String from, final String to) {
        final String reason = "The destination must be a configured waiting or closed state.";
        return new Refused("StateNotAllowed", reason, item(id, from, to, reason));
    }

    static Map<String, String> item(
            final String id, final String from, final String to, final String reason) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("item", id);
        parameters.put("from", from);
        parameters.put("to", to);
        parameters.put("reason", reason);
        return parameters;
    }
}
