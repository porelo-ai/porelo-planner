package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * Judges many issues and stories moved to their states in one call: each move the rules allow is
 * kept and saved with the others in one save, each the rules refuse is dropped with its refusal.
 * The rules are those of {@link Moves}.
 */
public final class MoveIssues {

    /** What became of one move. */
    public enum Outcome {
        /** The move stands in the save. */
        SAVED,
        /** The issue stood in the state already, with no reason to write. */
        UNCHANGED,
        /** The rules refuse the move. */
        REFUSED
    }

    /**
     * One issue or story asked to move, through the states an issue passes on its way, in order.
     *
     * @param issue the issue's or the story's id
     * @param to the state it moves to
     * @param reason the person's one sentence why the issue is closed, or null for none; it goes
     *     with the last step alone
     * @param through the states the issue passes before {@code to}, in order, each saved as a move
     *     of its own; empty for a move of one step
     * @param from the state the caller saw the issue in, or null when it moves from any; an issue
     *     in any other state is refused as changed, a state it would pass included; the target is
     *     no change for a move of one step, and one for a move through states, which would take the
     *     issue back
     */
    public record Ask(
            String issue,
            String to,
            @Nullable String reason,
            List<String> through,
            @Nullable String from) {

        /** Counts a blank reason as none, as a move does, and copies the states passed. */
        public Ask {
            reason = reason == null || reason.isBlank() ? null : reason.strip();
            through = List.copyOf(through);
        }

        /**
         * An issue asked to move from whatever state it is in.
         *
         * @param issue the issue's or the story's id
         * @param to the state it moves to
         * @param reason the person's one sentence why the issue is closed, or null for none
         * @param through the states the issue passes before {@code to}, in order
         */
        public Ask(
                final String issue,
                final String to,
                final @Nullable String reason,
                final List<String> through) {
            this(issue, to, reason, through, null);
        }

        /**
         * One issue asked to move in one step.
         *
         * @param issue the issue's id
         * @param to the state it moves to
         * @param reason the person's one sentence why the issue is closed, or null for none
         */
        public Ask(final String issue, final String to, final @Nullable String reason) {
            this(issue, to, reason, List.of());
        }
    }

    /**
     * The answer for one move.
     *
     * @param issue the issue's id
     * @param outcome what became of the move
     * @param state the issue's state after the save, or null when the move is refused
     * @param refusal why the move is refused, a {@link Moves.Refused} or a {@link WorkRefusal}, or
     *     null when it is not
     */
    public record Item(
            String issue,
            Outcome outcome,
            @Nullable String state,
            @Nullable RuntimeException refusal) {}

    /**
     * A batch judged on one board.
     *
     * @param items the answer for each move, in the order asked
     * @param moves the moves the save carries
     * @param planned what saving those moves writes
     * @param preview what the save checks the board's targets by, or null when no move is carried
     */
    public record Judged(
            List<Item> items,
            List<Moves.Move> moves,
            Moves.Planned planned,
            @Nullable MovePreview preview) {

        /** Copies the lists. */
        public Judged {
            items = List.copyOf(items);
            moves = List.copyOf(moves);
        }

        /**
         * Answers whether anything is to be written.
         *
         * @return whether a save is needed
         */
        public boolean saves() {
            return !planned.none();
        }
    }

    private static final Moves.Planned NOTHING =
            new Moves.Planned(Map.of(), Map.of(), List.of(), Map.of(), Map.of());

    private MoveIssues() {}

    /**
     * Judges the moves: the whole batch is checked, and a move named by a refusal is dropped and
     * the rest checked again, until the rest stand; a refusal naming no move of the batch refuses
     * all that are left. A move over running work is refused, since no person confirms it here.
     *
     * @param board the board the moves are judged on
     * @param asks the moves, in the order sent
     * @param keepsReasons whether the store keeps a reason with a closed issue
     * @param running answers the runs with tasks at work over what a move touches
     * @param runs answers the runs of this planner over an issue an agent works
     * @return what each move came to and what saving the rest writes
     */
    public static Judged judge(
            final Board board,
            final List<Ask> asks,
            final boolean keepsReasons,
            final MovePreview.Running running,
            final Moves.Runs runs) {
        final @Nullable RuntimeException[] refusals = new RuntimeException[asks.size()];
        final Set<String> once = new HashSet<>();
        final Set<String> twice = new HashSet<>();
        for (final Ask ask : asks) {
            if (!once.add(ask.issue())) {
                twice.add(ask.issue());
            }
        }
        final List<Integer> passing = new ArrayList<>();
        for (int i = 0; i < asks.size(); i++) {
            final Ask ask = asks.get(i);
            if (twice.contains(ask.issue())) {
                refusals[i] = notAllowed(board, ask, "Each move must name exactly one item, once.");
            } else if (movedSince(board, ask)) {
                refusals[i] = new StoreException.Changed(List.of(ask.issue()));
            } else if (Moves.completed(board.workflow(), ask.to())) {
                refusals[i] =
                        notAllowed(
                                board,
                                ask,
                                "Only the person sets "
                                        + ask.to()
                                        + ", in the window; an agent's call never does.");
            } else if (ask.reason() != null && !keepsReasons) {
                refusals[i] = notAllowed(board, ask, "this store keeps no reason");
            } else if (!ask.through().isEmpty() && story(board, ask)) {
                refusals[i] = notAllowed(board, ask, "A story passes no states on its way.");
            } else if (!ask.through().isEmpty()) {
                passing.add(i);
            }
        }
        stages(board, asks, passing, refusals, runs);
        // A move through stages is judged in the batch by its last step, from the last state it
        // passes, so a target the rules allow only from that stage is not refused as a jump.
        final Map<String, String> lastSteps = new LinkedHashMap<>();
        for (int i = 0; i < asks.size(); i++) {
            final Ask ask = asks.get(i);
            if (refusals[i] == null && !ask.through().isEmpty()) {
                lastSteps.put(ask.issue(), ask.through().getLast());
            }
        }
        final Board judgedOn = moved(board, lastSteps);
        Moves.Planned planned = NOTHING;
        List<Moves.Move> moves = List.of();
        while (true) {
            final List<Integer> live = live(refusals);
            moves = live.stream().map(i -> move(board, asks.get(i))).toList();
            if (moves.isEmpty()) {
                planned = NOTHING;
                break;
            }
            try {
                planned = Moves.check(judgedOn, moves, runs);
            } catch (final Moves.Refused refused) {
                final int at = named(live, asks, refused);
                if (at < 0) {
                    live.forEach(i -> refusals[i] = refused);
                    moves = List.of();
                    planned = NOTHING;
                    break;
                }
                refusals[at] = refused;
                continue;
            }
            if (!runningOver(judgedOn, live, moves, refusals, running)) {
                break;
            }
        }
        return answer(board, asks, refusals, moves, planned, running, runs);
    }

    private static Judged answer(
            final Board board,
            final List<Ask> asks,
            final @Nullable RuntimeException[] refusals,
            final List<Moves.Move> moves,
            final Moves.Planned planned,
            final MovePreview.Running running,
            final Moves.Runs runs) {
        final List<Item> items = new ArrayList<>();
        for (int i = 0; i < asks.size(); i++) {
            final Ask ask = asks.get(i);
            if (refusals[i] != null) {
                items.add(new Item(ask.issue(), Outcome.REFUSED, null, refusals[i]));
            } else if (story(board, ask)
                    ? planned.stories().containsKey(ask.issue())
                            || planned.storyReasons().containsKey(ask.issue())
                            || carried(board, ask.issue(), planned)
                    : planned.issues().containsKey(ask.issue())
                            || planned.issueReasons().containsKey(ask.issue())) {
                items.add(new Item(ask.issue(), Outcome.SAVED, ask.to(), null));
            } else {
                final String state = stateOf(board, ask.issue()).orElse(ask.to());
                items.add(new Item(ask.issue(), Outcome.UNCHANGED, state, null));
            }
        }
        final MovePreview preview =
                planned.none() ? null : Moves.preview(board, moves, running, runs);
        return new Judged(items, moves, planned, preview);
    }

    /** Refuses each live move a run with tasks at work owns, and answers whether any was. */
    private static boolean runningOver(
            final Board board,
            final List<Integer> live,
            final List<Moves.Move> moves,
            final @Nullable RuntimeException[] refusals,
            final MovePreview.Running running) {
        boolean refused = false;
        for (int at = 0; at < live.size(); at++) {
            final List<Moves.Move> one = List.of(moves.get(at));
            final List<MovePreview.Owned> owned =
                    running.over(Moves.touched(board, one), Moves.stories(board, one));
            if (!owned.isEmpty()) {
                refusals[live.get(at)] =
                        WorkRefusal.workRunning(owned.getFirst().story(), owned.getFirst().tasks());
                refused = true;
            }
        }
        return refused;
    }

    /**
     * Judges the moves through stages with each other: each refused one is dropped, the first at a
     * time, and the rest judged again without it, until the rest stand.
     */
    private static void stages(
            final Board board,
            final List<Ask> asks,
            final List<Integer> passing,
            final @Nullable RuntimeException[] refusals,
            final Moves.Runs runs) {
        boolean again = true;
        while (again) {
            again = false;
            final List<Ask> live =
                    passing.stream().filter(i -> refusals[i] == null).map(asks::get).toList();
            for (final int i : passing) {
                if (refusals[i] != null) {
                    continue;
                }
                final Ask ask = asks.get(i);
                final @Nullable RuntimeException refused = steps(board, ask, live, runs);
                if (refused != null) {
                    refusals[i] = refused;
                    again = true;
                    break;
                }
            }
        }
    }

    /**
     * Judges each stage of a move through stages as the stages are saved: step by step for the
     * whole batch, each step's moves grouped by the state they go into, in the order the states are
     * first named, each group as one batch of its own on the board the groups before it leave; so a
     * stage the rules refuse refuses the whole move with that step named. The targets are judged
     * together by {@link #judge}, after every stage. No closed state is passed on the way and none
     * is named twice.
     *
     * @param all every move through stages of the batch that stands, this one among them, in the
     *     order sent
     * @return the first stage's refusal, or null when every stage stands
     */
    private static @Nullable RuntimeException steps(
            final Board board, final Ask ask, final List<Ask> all, final Moves.Runs runs) {
        final @Nullable Issue issue = board.issue(ask.issue()).orElse(null);
        if (issue == null) {
            // The batch's own check refuses an issue the board lacks.
            return null;
        }
        final Set<String> passed = new HashSet<>(List.of(issue.state(), ask.to()));
        for (final String state : ask.through()) {
            if (board.workflow().closed().contains(state)) {
                return notAllowed(board, ask, "An issue passes no closed state on its way.");
            }
            if (!passed.add(state)) {
                return notAllowed(
                        board,
                        ask,
                        "Each state passed must be named once, and neither the issue's own state"
                                + " nor its target.");
            }
        }
        Board at = board;
        for (int step = 0; step < ask.through().size(); step++) {
            final Map<String, List<Ask>> into = new LinkedHashMap<>();
            for (final Ask each : all) {
                if (step < each.through().size()) {
                    into.computeIfAbsent(each.through().get(step), state -> new ArrayList<>())
                            .add(each);
                }
            }
            for (final Map.Entry<String, List<Ask>> group : into.entrySet()) {
                final String state = group.getKey();
                final List<Ask> members = new ArrayList<>(group.getValue());
                while (!members.isEmpty()) {
                    try {
                        Moves.check(
                                at,
                                members.stream()
                                        .map(
                                                each ->
                                                        new Moves.Move(
                                                                false, each.issue(), state, null))
                                        .toList(),
                                runs);
                        break;
                    } catch (final Moves.Refused refused) {
                        final int named =
                                named(
                                        java.util.stream.IntStream.range(0, members.size())
                                                .boxed()
                                                .toList(),
                                        members,
                                        refused);
                        final boolean mine =
                                members.stream().anyMatch(each -> each.issue().equals(ask.issue()));
                        if (named < 0) {
                            if (mine) {
                                return refused;
                            }
                            members.clear();
                        } else if (members.get(named).issue().equals(ask.issue())) {
                            return refused;
                        } else {
                            // Another move's own judgment refuses it; the rest stand without it.
                            members.remove(named);
                        }
                    }
                }
                final Map<String, String> entered = new LinkedHashMap<>();
                members.forEach(each -> entered.put(each.issue(), state));
                at = moved(at, entered);
            }
        }
        return null;
    }

    /**
     * The board with issues in other states, as a step of a move leaves them: one copy of the board
     * for the whole step, never one per issue moved.
     *
     * @param board the board
     * @param states each moved issue's new state, by id; none leaves the board as it is
     * @return the board after the step
     */
    private static Board moved(final Board board, final Map<String, String> states) {
        if (states.isEmpty()) {
            return board;
        }
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable String state = states.get(issue.id());
                                    return state == null ? issue : issue.withState(state);
                                })
                        .toList(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
    }

    private static List<Integer> live(final @Nullable RuntimeException[] refusals) {
        final List<Integer> live = new ArrayList<>();
        for (int i = 0; i < refusals.length; i++) {
            if (refusals[i] == null) {
                live.add(i);
            }
        }
        return live;
    }

    /** The index of the ask a refusal names among the live ones, or -1 for none. */
    private static int named(
            final List<Integer> live, final List<Ask> asks, final Moves.Refused refused) {
        @Nullable String item = refused.parameters().get("item");
        if (item == null) {
            item = refused.parameters().get("issue");
        }
        if (item == null) {
            item = refused.parameters().get("story");
        }
        for (final int i : live) {
            if (asks.get(i).issue().equals(item)) {
                return i;
            }
        }
        return -1;
    }

    /** Whether the save moves an issue of the story along, though the story stands already. */
    private static boolean carried(
            final Board board, final String story, final Moves.Planned planned) {
        return board.story(story).orElseThrow().issues().stream()
                .anyMatch(planned.issues()::containsKey);
    }

    /** A move of a story when the board holds a story of the id, of an issue otherwise. */
    private static Moves.Move move(final Board board, final Ask ask) {
        return new Moves.Move(story(board, ask), ask.issue(), ask.to(), ask.reason());
    }

    /**
     * Whether the issue stands in a state the caller did not see it in. A state it would pass
     * counts: someone else put it there, since a call's own stages are never judged by the state
     * seen before them. The target counts only where stages would take the issue back from it.
     */
    private static boolean movedSince(final Board board, final Ask ask) {
        final String from = ask.from();
        if (from == null) {
            return false;
        }
        final String now = stateOf(board, ask.issue()).orElse(null);
        return now != null
                && !now.equals(from)
                && (!now.equals(ask.to()) || !ask.through().isEmpty());
    }

    private static boolean story(final Board board, final Ask ask) {
        return board.story(ask.issue()).isPresent();
    }

    private static java.util.Optional<String> stateOf(final Board board, final String id) {
        return board.story(id)
                .map(org.fuin.porelo.planner.store.Story::state)
                .or(() -> board.issue(id).map(Issue::state));
    }

    private static Moves.Refused notAllowed(final Board board, final Ask ask, final String reason) {
        final String from = stateOf(board, ask.issue()).orElse("");
        return new Moves.Refused(
                "MoveNotAllowed", reason, Moves.item(ask.issue(), from, ask.to(), reason));
    }
}
