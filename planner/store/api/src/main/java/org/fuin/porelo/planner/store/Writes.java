package org.fuin.porelo.planner.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What one save writes to the store: each issue's new state, worker and plan, and each story's
 * close, reopen and priority.
 *
 * @param issues the issues' new states, by id
 * @param stories the stories moved, by id: into a closed state to close them, into an open one to
 *     reopen them, after which they follow their issues again
 * @param workers the issues' new workers, by id
 * @param priorities the stories' new priorities, by id, each one of {@link Story#PRIORITIES}
 * @param issueReasons the person's reasons kept with the issues the save closes, by id; an issue
 *     standing closed already keeps one too, so a comment that failed is written when the same move
 *     is sent again
 * @param storyReasons the person's reasons kept with the stories the save shows closed, by id
 * @param landings where the tracker's open or closed state of an issue stands once its move is
 *     written, by id, for each move whose effect on it its new state alone does not show; none for
 *     a save judged before it was kept
 * @param plans the text each issue's {@code Plan} field is set to, by id: the plan that holds the
 *     issue, or empty to clear the field
 */
public record Writes(
        Map<String, String> issues,
        Map<String, String> stories,
        Map<String, Worker> workers,
        Map<String, String> priorities,
        Map<String, Reason> issueReasons,
        Map<String, Reason> storyReasons,
        Map<String, Landing> landings,
        Map<String, String> plans) {

    /**
     * Where an issue's open or closed state on its tracker stands once a move is written, which its
     * new state alone does not show: a move from one open state to another leaves an issue its
     * tracker closed as it is, while any other move into an open state reopens it.
     *
     * @param open whether the issue is open
     * @param notPlanned whether a closed issue closed as not planned, never with {@code open}
     */
    public record Landing(boolean open, boolean notPlanned) {

        /** Checks that only a closed issue is not planned. */
        public Landing {
            if (open && notPlanned) {
                throw new IllegalArgumentException("An open issue is never not planned.");
            }
        }
    }

    /**
     * The person's one sentence why an item is closed, kept with it.
     *
     * @param state the closed state the item is moved to
     * @param text the sentence, trimmed
     */
    public record Reason(String state, String text) {

        /** The most code points a reason holds. */
        public static final int MOST = 280;

        /**
         * Checks the text again where it is kept, whatever checked it before.
         *
         * @throws IllegalArgumentException for a blank state or a text {@link #refusal(String)}
         *     refuses
         */
        public Reason {
            if (state.isBlank()) {
                throw new IllegalArgumentException("A reason names the state it closes into.");
            }
            final String refused = refusal(text);
            if (refused != null) {
                throw new IllegalArgumentException(refused);
            }
        }

        /**
         * Answers why a text is no reason, or null when it is one: one trimmed, non-blank sentence
         * of at most {@link #MOST} code points, holding no character that hides or turns what a
         * reader sees.
         *
         * @param text the text, as it would be kept
         * @return the words of the refusal, or null
         */
        public static @Nullable String refusal(final String text) {
            if (text.isBlank() || !text.equals(text.strip())) {
                return "A reason is one trimmed sentence.";
            }
            if (text.codePointCount(0, text.length()) > MOST) {
                return "A reason holds at most " + MOST + " characters.";
            }
            if (text.codePoints().anyMatch(Reason::unshown)) {
                return "A reason holds no control, format, line or paragraph separator, private,"
                        + " unassigned or blank-looking character.";
            }
            return null;
        }

        /**
         * Whether a character is one a reason may not hold: a control, format, surrogate,
         * unassigned or private-use character, a line or paragraph separator, or one that shows as
         * blank without being a space.
         *
         * @param c the code point
         * @return whether it is refused
         */
        public static boolean unshown(final int c) {
            return switch (Character.getType(c)) {
                case Character.CONTROL,
                        Character.FORMAT,
                        Character.SURROGATE,
                        Character.UNASSIGNED,
                        Character.PRIVATE_USE,
                        Character.LINE_SEPARATOR,
                        Character.PARAGRAPH_SEPARATOR ->
                        true;
                default -> c == 0x2800 || c == 0x3164 || c == 0x115F;
            };
        }
    }

    /**
     * Checks the ids and the priorities and copies the maps and the list, keeping their order.
     *
     * @throws IllegalArgumentException for a priority none of {@link Story#PRIORITIES}, a reason
     *     for an issue whose state this save does not write, or a plan's text with blanks at its
     *     ends or a line break
     */
    public Writes {
        issues.keySet().forEach(Ids::issue);
        stories.keySet().forEach(Ids::story);
        issues = Collections.unmodifiableMap(new LinkedHashMap<>(issues));
        stories = Collections.unmodifiableMap(new LinkedHashMap<>(stories));
        workers.keySet().forEach(Ids::issue);
        workers = Collections.unmodifiableMap(new LinkedHashMap<>(workers));
        priorities.forEach(
                (id, priority) -> {
                    Ids.story(id);
                    if (!Story.PRIORITIES.contains(priority)) {
                        throw new IllegalArgumentException(
                                "The priority of " + id + " is none of " + Story.PRIORITIES + ".");
                    }
                });
        priorities = Collections.unmodifiableMap(new LinkedHashMap<>(priorities));
        issueReasons.keySet().forEach(Ids::issue);
        storyReasons.keySet().forEach(Ids::story);
        issueReasons = Collections.unmodifiableMap(new LinkedHashMap<>(issueReasons));
        storyReasons = Collections.unmodifiableMap(new LinkedHashMap<>(storyReasons));
        landings.keySet().forEach(Ids::issue);
        landings = Collections.unmodifiableMap(new LinkedHashMap<>(landings));
        plans.forEach(
                (id, text) -> {
                    Ids.issue(id);
                    if (!text.equals(text.strip()) || text.lines().count() > 1) {
                        throw new IllegalArgumentException(
                                "The plan of " + id + " is no trimmed text on one line.");
                    }
                });
        plans = Collections.unmodifiableMap(new LinkedHashMap<>(plans));
    }

    /**
     * Writes that set no plan.
     *
     * @param issues the issues' new states, by id
     * @param stories the stories moved, by id
     * @param workers the issues' new workers, by id
     * @param priorities the stories' new priorities, by id, each one of {@link Story#PRIORITIES}
     * @param issueReasons the reasons kept with the issues the save closes, by id
     * @param storyReasons the reasons kept with the stories the save shows closed, by id
     * @param landings where the tracker's open or closed state of an issue stands once its move is
     *     written, by id
     */
    public Writes(
            final Map<String, String> issues,
            final Map<String, String> stories,
            final Map<String, Worker> workers,
            final Map<String, String> priorities,
            final Map<String, Reason> issueReasons,
            final Map<String, Reason> storyReasons,
            final Map<String, Landing> landings) {
        this(issues, stories, workers, priorities, issueReasons, storyReasons, landings, Map.of());
    }

    /**
     * Writes that set the {@code Plan} field of issues alone.
     *
     * @param plans the text each issue's field is set to, by id, empty to clear it
     * @return the writes
     */
    public static Writes plans(final Map<String, String> plans) {
        return new Writes(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), plans);
    }

    /**
     * Writes that keep no landing.
     *
     * @param issues the issues' new states, by id
     * @param stories the stories moved, by id
     * @param workers the issues' new workers, by id
     * @param priorities the stories' new priorities, by id, each one of {@link Story#PRIORITIES}
     * @param issueReasons the reasons kept with the issues the save closes, by id
     * @param storyReasons the reasons kept with the stories the save shows closed, by id
     */
    public Writes(
            final Map<String, String> issues,
            final Map<String, String> stories,
            final Map<String, Worker> workers,
            final Map<String, String> priorities,
            final Map<String, Reason> issueReasons,
            final Map<String, Reason> storyReasons) {
        this(issues, stories, workers, priorities, issueReasons, storyReasons, Map.of());
    }

    /**
     * These writes with each issue move's landing on the board they were judged on: where its
     * tracker's open or closed state stands once the move is written. A move gets one when the
     * issue's tracker disagrees with its state, or when it moves from one closed state to another,
     * since the new state alone does not show those.
     *
     * @param board the board the writes were judged on
     * @return the writes with their landings
     */
    public Writes landed(final Board board) {
        final Workflow workflow = board.workflow();
        final Map<String, Landing> landed = new LinkedHashMap<>(landings);
        issues.forEach(
                (id, to) ->
                        board.issue(id)
                                .filter(
                                        issue ->
                                                issue.disagreesWithTracker()
                                                        || workflow.closed()
                                                                .contains(issue.state()))
                                .ifPresent(
                                        issue -> {
                                            final boolean closed = workflow.closed().contains(to);
                                            final boolean stays =
                                                    !closed
                                                            && issue.closedOnTracker()
                                                            && !workflow.reopens(issue.state(), to);
                                            landed.put(
                                                    id,
                                                    new Landing(
                                                            !closed && !stays,
                                                            closed
                                                                    && workflow.closed().indexOf(to)
                                                                            > 0));
                                        }));
        return new Writes(
                issues, stories, workers, priorities, issueReasons, storyReasons, landed, plans);
    }

    /**
     * Writes that keep no reason.
     *
     * @param issues the issues' new states, by id
     * @param stories the stories moved, by id
     * @param workers the issues' new workers, by id
     * @param priorities the stories' new priorities, by id, each one of {@link Story#PRIORITIES}
     */
    public Writes(
            final Map<String, String> issues,
            final Map<String, String> stories,
            final Map<String, Worker> workers,
            final Map<String, String> priorities) {
        this(issues, stories, workers, priorities, Map.of(), Map.of());
    }

    /**
     * Answers whether the writes keep a reason.
     *
     * @return whether any item gets one
     */
    public boolean reasons() {
        return !issueReasons.isEmpty() || !storyReasons.isEmpty();
    }

    /**
     * Answers the items whose own stored state the writes change: each issue and story they move,
     * give a worker, a priority, a reason or a plan.
     *
     * @return the ids, sorted
     */
    public java.util.Set<String> targets() {
        final java.util.Set<String> targets = new java.util.TreeSet<>();
        targets.addAll(issues.keySet());
        targets.addAll(stories.keySet());
        targets.addAll(workers.keySet());
        targets.addAll(priorities.keySet());
        targets.addAll(issueReasons.keySet());
        targets.addAll(storyReasons.keySet());
        targets.addAll(plans.keySet());
        return Collections.unmodifiableSet(targets);
    }

    /**
     * Answers the part of the writes that changes one item alone: its state, worker, priority,
     * reason and plan, as these writes hold them.
     *
     * @param target the issue's or story's id
     * @return the writes of that item, none when these writes leave it alone
     */
    public Writes only(final String target) {
        return new Writes(
                one(issues, target),
                one(stories, target),
                one(workers, target),
                one(priorities, target),
                one(issueReasons, target),
                one(storyReasons, target),
                one(landings, target),
                one(plans, target));
    }

    private static <V> Map<String, V> one(final Map<String, V> map, final String target) {
        final V value = map.get(target);
        return value == null ? Map.of() : Map.of(target, value);
    }

    /**
     * Writes that set no priority.
     *
     * @param issues the issues' new states, by id
     * @param stories the stories moved, by id
     * @param workers the issues' new workers, by id
     */
    public Writes(
            final Map<String, String> issues,
            final Map<String, String> stories,
            final Map<String, Worker> workers) {
        this(issues, stories, workers, Map.of());
    }

    /**
     * Writes that set no worker.
     *
     * @param issues the issues' new states, by id
     * @param stories the stories moved, by id
     */
    public Writes(final Map<String, String> issues, final Map<String, String> stories) {
        this(issues, stories, Map.of());
    }

    /**
     * Answers whether the writes change nothing.
     *
     * @return whether there is nothing to write
     */
    public boolean none() {
        return issues.isEmpty()
                && stories.isEmpty()
                && workers.isEmpty()
                && priorities.isEmpty()
                && plans.isEmpty()
                && !reasons();
    }
}
