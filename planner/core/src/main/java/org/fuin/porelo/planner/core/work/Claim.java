package org.fuin.porelo.planner.core.work;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The planner's own take of an offer's issues on the board: each issue it moved to its working
 * state with the state it came from, whether Porelo's Start was sent since, whether the issues are
 * owed back to where they came from, and what tells the take's own move of each issue apart from a
 * later one. Only an issue this names is the offer's own; one found in the working state without it
 * was taken by someone else.
 *
 * @param from each issue the take moved, with the state it came from, in the order moved
 * @param startSent whether Porelo's Start was sent for the offer after the take stood
 * @param owedBack whether the issues are owed back to the states they came from, until written
 * @param marks for each issue the take moved whose store tells it, the mark of that move: an issue
 *     whose mark differs now was moved again since, by a person or another planner, and is no
 *     longer the take's; an issue with no mark has nothing to tell it by
 */
public record Claim(
        Map<String, String> from, boolean startSent, boolean owedBack, Map<String, String> marks) {

    /**
     * Keeps the issues in the order they were moved, immutable, refuses an empty take and a mark of
     * an issue the take did not move.
     */
    public Claim {
        if (from.isEmpty()) {
            throw new IllegalArgumentException("A claim names at least one issue.");
        }
        from = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(from));
        marks = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(marks));
        if (!from.keySet().containsAll(marks.keySet())) {
            throw new IllegalArgumentException("A claim marks only the issues it moved.");
        }
    }

    /**
     * A take with no marks.
     *
     * @param from each issue moved, with the state it came from
     * @param startSent whether its Start was sent
     * @param owedBack whether it is owed back
     */
    public Claim(final Map<String, String> from, final boolean startSent, final boolean owedBack) {
        this(from, startSent, owedBack, Map.of());
    }

    /**
     * A take that stood just now, before its Start was sent.
     *
     * @param from each issue moved, with the state it came from
     * @return the claim
     */
    public static Claim taken(final Map<String, String> from) {
        return new Claim(from, false, false);
    }

    /**
     * @param marked the mark of each issue's move that its store tells
     * @return the same take with those marks
     */
    public Claim marked(final Map<String, String> marked) {
        return new Claim(from, startSent, owedBack, marked);
    }

    /**
     * @return the same take with its Start sent
     */
    public Claim sent() {
        return new Claim(from, true, owedBack, marks);
    }

    /**
     * @return the same take with no Start sent, as after a Start that made no task
     */
    public Claim unsent() {
        return new Claim(from, false, owedBack, marks);
    }

    /**
     * @return the same take, owed back to where its issues came from
     */
    public Claim owed() {
        return new Claim(from, startSent, true, marks);
    }

    /**
     * @param issue an issue's id
     * @return whether the take moved the issue
     */
    public boolean holds(final String issue) {
        return from.containsKey(issue);
    }

    /**
     * Whether the take still holds the issue as it stands: it moved it, and the issue was not moved
     * again since, as its mark tells where the store keeps one.
     *
     * @param issue an issue's id
     * @param now the mark of the issue as it stands now, or null where its store tells none
     * @return whether the take holds it now
     */
    public boolean stands(final String issue, final @Nullable String now) {
        final String mark = marks.get(issue);
        return holds(issue) && (mark == null || mark.equals(now));
    }
}
