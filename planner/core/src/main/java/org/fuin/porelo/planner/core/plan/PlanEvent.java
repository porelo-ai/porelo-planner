package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * One change of the plan: ids of runs, offers, stories, issues and saves only, never anything bound
 * to an account.
 *
 * @param revision the event's revision, above 0, or 0 while the record has not numbered it
 * @param at when it was made
 * @param kind its kind
 * @param maker who made it
 * @param reason why, as a code and words
 * @param rule the work rule or right it was made under, or null where none applies
 * @param subject what it is about, by its id
 * @param change what changed, as members of strings, in their names' order
 */
public record PlanEvent(
        long revision,
        Instant at,
        EventKind kind,
        Maker maker,
        Reason reason,
        @Nullable String rule,
        String subject,
        Map<String, String> change) {

    /** Keeps the change in its names' order and refuses a revision below 1. */
    public PlanEvent {
        if (revision < 0) {
            throw new IllegalArgumentException("A revision is 0 while not numbered, else above 0");
        }
        if (subject.isBlank()) {
            throw new IllegalArgumentException("An event names its subject");
        }
        change = Collections.unmodifiableMap(new TreeMap<>(change));
    }

    /**
     * This event under another revision.
     *
     * @param number the revision
     * @return the event
     */
    public PlanEvent withRevision(final long number) {
        return new PlanEvent(number, at, kind, maker, reason, rule, subject, change);
    }
}
