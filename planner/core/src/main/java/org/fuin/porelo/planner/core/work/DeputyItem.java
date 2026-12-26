package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * What the record keeps of an issue of a plan for the plan's deputy: the state in which it asks,
 * how often each answer was given, and the last answer. The plan's events are trimmed, so neither
 * the counts nor the last answer is read from them.
 *
 * @param asked the record's generation in which the issue last asked the person, 0 for one that has
 *     asked since before this was kept
 * @param given how often the deputy gave each answer, by the answer's word
 * @param last the last answer, or null for none
 */
public record DeputyItem(long asked, Map<String, Integer> given, @Nullable Last last) {

    /** An issue nobody answered that has asked since before this was kept. */
    public static final DeputyItem NONE = new DeputyItem(0, Map.of(), null);

    /** Keeps the counts. */
    public DeputyItem {
        given = java.util.Collections.unmodifiableMap(new TreeMap<>(given));
    }

    /**
     * The last answer.
     *
     * @param answer the answer's word
     * @param at when it was given, an ISO-8601 instant
     * @param reason the words given for it
     * @param askedFor the reason the issue had asked for
     * @param role the role of the deputy's task, or null for the person's answer
     * @param offer the offer the deputy's task worked for, or null for the person's answer
     * @param seenIssue the issue's version the answer named
     * @param seenItem the item's mark the answer named
     * @param revision the plan's revision that holds it, 0 where the plan missed the event
     * @param stands whether it still stands: the issue has not asked anew since
     */
    public record Last(
            String answer,
            String at,
            String reason,
            String askedFor,
            @Nullable String role,
            @Nullable String offer,
            String seenIssue,
            String seenItem,
            long revision,
            boolean stands) {

        /** A task names its role and its offer, the person neither. */
        public Last {
            if ((role == null) != (offer == null)) {
                throw new IllegalArgumentException("A deputy's answer names its role and offer");
            }
        }

        /**
         * The same answer under the plan's revision that holds it.
         *
         * @param number the revision
         * @return the answer
         */
        public Last at(final long number) {
            return new Last(
                    answer, at, reason, askedFor, role, offer, seenIssue, seenItem, number, stands);
        }

        /** The same answer once the issue asked anew. */
        Last over() {
            return new Last(
                    answer, at, reason, askedFor, role, offer, seenIssue, seenItem, revision,
                    false);
        }
    }

    /**
     * The key of an issue of a plan.
     *
     * @param plan the plan's id
     * @param issue the issue's id
     * @return the key
     */
    public static String key(final String plan, final String issue) {
        return plan + "/" + issue;
    }

    /**
     * The plan an entry's key names.
     *
     * @param key the key
     * @return the plan's id
     */
    public static String plan(final String key) {
        return key.substring(0, key.indexOf('/'));
    }

    /**
     * The answer a write gives an issue.
     *
     * @param key the issue's key
     * @param before the record before the write
     * @param after the record as written
     * @return the answer, or null where the write gives it none
     */
    public static @Nullable Last given(
            final String key, final Snapshot before, final Snapshot after) {
        final DeputyItem now = after.deputy().get(key);
        final Last last = now == null ? null : now.last();
        final Last was = before.deputy().getOrDefault(key, NONE).last();
        return last == null || !last.stands() || last.equals(was) ? null : last;
    }

    /**
     * The mark of the state in which the issue asks, new each time it asks anew or a task of it
     * moved on.
     *
     * @return the mark
     */
    public String mark() {
        return Long.toString(asked);
    }

    /**
     * How often the deputy gave an answer.
     *
     * @param answer the answer's word
     * @return the count
     */
    public int count(final String answer) {
        return given.getOrDefault(answer, 0);
    }

    /**
     * The item once its issue asks anew: the last answer stands no more, the counts stay.
     *
     * @param generation the record's generation it asks in
     * @return the item
     */
    public DeputyItem asking(final long generation) {
        return new DeputyItem(generation, given, last == null ? null : last.over());
    }

    /**
     * The item under a new mark, its last answer standing as it did: a task of the issue moved on
     * while it asks for what it asked before.
     *
     * @param generation the record's generation the task moved on in
     * @return the item
     */
    public DeputyItem marked(final long generation) {
        return new DeputyItem(generation, given, last);
    }

    /**
     * The item with an answer given; only a deputy's is counted.
     *
     * @param answer the answer
     * @return the item
     */
    public DeputyItem answered(final Last answer) {
        final Map<String, Integer> counts = new TreeMap<>(given);
        if (answer.role() != null) {
            counts.merge(answer.answer(), 1, Math::addExact);
        }
        return new DeputyItem(asked, counts, answer);
    }

    /**
     * The item with its last answer under the plan's revision that holds it.
     *
     * @param revision the revision
     * @return the item
     */
    public DeputyItem at(final long revision) {
        return new DeputyItem(asked, given, last == null ? null : last.at(revision));
    }

    /**
     * Checks an entry as the record keeps it.
     *
     * @param key the entry's key
     * @param item the entry
     * @throws RuntimeException when a part fails its check
     */
    public static void checked(final String key, final DeputyItem item) {
        final int slash = key.indexOf('/');
        if (slash < 0 || !PlanIds.valid(key.substring(0, slash))) {
            throw new IllegalArgumentException("a deputy's item names no plan");
        }
        Ids.issue(key.substring(slash + 1));
        if (item.asked() < 0 || item.given().values().stream().anyMatch(count -> count < 1)) {
            throw new IllegalArgumentException("a deputy's item fails its check");
        }
        final Last last = item.last();
        if (last != null) {
            Instant.parse(last.at());
            final String offer = last.offer();
            if (last.answer().isBlank()
                    || last.reason().isBlank()
                    || last.askedFor().isBlank()
                    || last.revision() < 0
                    || offer != null
                            && !PlanTaskKeys.DEPUTY.names(key.substring(0, slash), offer)
                            && !UUID.fromString(offer).toString().equals(offer)) {
                throw new IllegalArgumentException("a deputy's answer fails its check");
            }
        }
    }
}
