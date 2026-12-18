package org.fuin.porelo.planner.store;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The states a story or an issue moves through, in their order, and the phases that group them on
 * the board.
 *
 * @param states every state, in the workflow's order
 * @param phases the phases, each naming states of {@code states}
 * @param closed the states that close a story or an issue, in the workflow's order
 * @param measured the states moving into which needs a stage record, in the workflow's order; an
 *     open story's state is derived from them
 * @param boxes the label of each waiting or closed state the board takes a story's drop on, by
 *     state, in the workflow's order. The board offers a waiting or closed state only through its
 *     box; the planner itself requires a box only for an open story's move into a waiting state,
 *     and closes a story into a closed state without one.
 * @param working the states marked as working, which work is done in, in the workflow's order
 * @param review the one state marked as waiting for the person's review, or null for a workflow
 *     made without marks, which no project's file gives
 */
public record Workflow(
        List<String> states,
        List<Phase> phases,
        List<String> closed,
        List<String> measured,
        Map<String, String> boxes,
        List<String> working,
        @Nullable String review) {

    /** The most code points a box's label holds. */
    public static final int MOST_BOX = 40;

    /**
     * A workflow that marks no state as working or as waiting for review.
     *
     * @param states every state, in the workflow's order
     * @param phases the phases, each naming states of {@code states}
     * @param closed the states that close a story or an issue, in the workflow's order
     * @param measured the states moving into which needs a stage record, in the workflow's order
     * @param boxes the label of each state the board takes a story's drop on, by state
     */
    public Workflow(
            final List<String> states,
            final List<Phase> phases,
            final List<String> closed,
            final List<String> measured,
            final Map<String, String> boxes) {
        this(states, phases, closed, measured, boxes, List.of(), null);
    }

    /**
     * A workflow whose states take no drop through a box.
     *
     * @param states every state, in the workflow's order
     * @param phases the phases, each naming states of {@code states}
     * @param closed the states that close a story or an issue, in the workflow's order
     * @param measured the states moving into which needs a stage record, in the workflow's order
     */
    public Workflow(
            final List<String> states,
            final List<Phase> phases,
            final List<String> closed,
            final List<String> measured) {
        this(states, phases, closed, measured, Map.of());
    }

    /**
     * A workflow that measures no state, so no story's state is derived from its issues.
     *
     * @param states every state, in the workflow's order
     * @param phases the phases, each naming states of {@code states}
     * @param closed the states that close a story or an issue, in the workflow's order
     */
    public Workflow(
            final List<String> states, final List<Phase> phases, final List<String> closed) {
        this(states, phases, closed, List.of(), Map.of());
    }

    /**
     * Copies the lists and refuses a state named twice, a phase naming an unknown state, an unknown
     * closed state, a box on an unknown state, and a working or review state that is unknown,
     * closed or marked as both.
     */
    public Workflow {
        states = List.copyOf(states);
        phases = List.copyOf(phases);
        closed = List.copyOf(closed);
        measured = List.copyOf(measured);
        final Map<String, String> ordered = new LinkedHashMap<>();
        // A workflow read from a file written before boxes were kept names none.
        final Map<String, String> given = boxes == null ? Map.of() : boxes;
        for (final String state : states) {
            final String box = given.get(state);
            if (box != null) {
                ordered.put(state, box);
            }
        }
        for (final String box : ordered.values()) {
            if (box.codePointCount(0, box.length()) > MOST_BOX) {
                throw new IllegalArgumentException(
                        "A workflow's box label holds more than "
                                + MOST_BOX
                                + " characters: "
                                + box);
            }
        }
        if (ordered.size() != given.size()) {
            throw new IllegalArgumentException(
                    "A workflow names a box on a state it does not name: " + given.keySet());
        }
        boxes = java.util.Collections.unmodifiableMap(ordered);
        if (!states.containsAll(closed)) {
            throw new IllegalArgumentException(
                    "A workflow closes states it does not name: " + closed);
        }
        if (!states.containsAll(measured)) {
            throw new IllegalArgumentException(
                    "A workflow measures states it does not name: " + measured);
        }
        if (!states.containsAll(working)) {
            throw new IllegalArgumentException(
                    "A workflow marks states as working it does not name: " + working);
        }
        working = states.stream().filter(List.copyOf(working)::contains).toList();
        if (review != null && (!states.contains(review) || working.contains(review))) {
            throw new IllegalArgumentException(
                    "A workflow's review state is one of its states and no working state: "
                            + review);
        }
        if (working.stream().anyMatch(closed::contains)
                || review != null && closed.contains(review)) {
            throw new IllegalArgumentException(
                    "A workflow marks a closed state as working or as review: " + closed);
        }
        if (states.isEmpty()) {
            throw new IllegalArgumentException("A workflow must name at least one state");
        }
        if (new HashSet<>(states).size() != states.size()) {
            throw new IllegalArgumentException("A workflow names a state twice: " + states);
        }
        for (final Phase phase : phases) {
            for (final String state : phase.states()) {
                if (!states.contains(state)) {
                    throw new IllegalArgumentException(
                            "Phase '" + phase.name() + "' names an unknown state '" + state + "'");
                }
            }
        }
    }

    /**
     * This workflow with its states marked.
     *
     * @param workingStates the states to mark as working
     * @param reviewState the state to mark as waiting for the person's review, or null for none
     * @return the marked workflow
     */
    public Workflow marked(final List<String> workingStates, final @Nullable String reviewState) {
        return new Workflow(states, phases, closed, measured, boxes, workingStates, reviewState);
    }

    /**
     * Whether an open story standing in {@code from} enters the waiting state {@code to} through
     * its box: one standing in a state before it in the workflow's order, in any phase. A closed
     * state's box, which takes any open story, is the board's alone; the planner closes a story
     * without one.
     *
     * @param from the state the story stands in
     * @param to the waiting state whose box it is dropped on
     * @return true when the box takes it
     */
    public boolean boxTakes(final String from, final String to) {
        return boxes.containsKey(to)
                && !closed.contains(from)
                && !closed.contains(to)
                && states.contains(from)
                && states.indexOf(from) < states.indexOf(to);
    }

    /**
     * Whether a move into an open state reopens an issue its tracker has closed: it does out of a
     * closed state, out of a state this workflow lacks, and into the state the issue shows already;
     * a move from one open state to another leaves it closed, so a close made there is never undone
     * unseen. The one rule the writer and the merge of a moved command share.
     *
     * @param from the state the issue shows, the first state for one without a {@code Status}
     * @param to the open state moved into
     * @return true when the move reopens
     */
    public boolean reopens(final String from, final String to) {
        return closed.contains(from) || !states.contains(from) || from.equals(to);
    }

    /**
     * Whether a state of this workflow comes before building: before F, the first open measured
     * state in the workflow's order, where a story starts to be built.
     *
     * @param state the state asked about
     * @return true for an open state of the workflow ahead of F; false for any other, and for every
     *     state of a workflow that measures no open state
     */
    public boolean beforeBuilding(final String state) {
        if (closed.contains(state)) {
            return false;
        }
        final int at = states.indexOf(state);
        for (int first = 0; first < states.size(); first++) {
            final String each = states.get(first);
            if (!closed.contains(each) && measured.contains(each)) {
                return at >= 0 && at < first;
            }
        }
        return false;
    }

    /**
     * The state an open story with no issue left to tell one stands in, the one rule every store
     * reads it by: its own state when its issue list is whole and the state comes before building,
     * otherwise the first state, told with {@link Warning#noState()} when the list is in doubt or
     * its own state names another.
     *
     * @param given the state the story itself states, or null or empty when it states none
     * @param whole whether the story's issue list is whole: no reference dropped, no issue outside
     *     the workflow or the board, no id held twice
     * @param warnings takes the warning the reading adds
     * @return the story's state
     */
    public String ownState(
            final @Nullable String given, final boolean whole, final List<Warning> warnings) {
        if (given != null && keepsOwnState(given, whole)) {
            return given;
        }
        final String first = states.get(0);
        // An empty stated state is a state named, not none: it is told as any other that differs.
        if (!whole || (given != null && !given.equals(first))) {
            warnings.add(Warning.noState());
        }
        return first;
    }

    /**
     * Whether {@link #ownState} keeps the state a story states itself: its list is whole and the
     * state comes before building. The one place that condition is written.
     *
     * @param given the state the story states, or null when it states none
     * @param whole whether the story's issue list is whole
     * @return true when the story stands in the state it states
     */
    public boolean keepsOwnState(final @Nullable String given, final boolean whole) {
        return whole && given != null && beforeBuilding(given);
    }

    /**
     * A named group of states, shown as one column of the board.
     *
     * @param name the phase's name
     * @param states the states it groups
     */
    public record Phase(String name, List<String> states) {

        /** Copies the states. */
        public Phase {
            states = List.copyOf(states);
        }
    }
}
