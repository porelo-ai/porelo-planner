package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The start of an assistant of the person, as the work record keeps it.
 *
 * @param at when it was started
 * @param story the story whose pre-analysis it is for, or null for an assistant of no story
 */
public record BoardStart(Instant at, @Nullable String story) {

    /** Refuses a start without its time. */
    public BoardStart {
        Objects.requireNonNull(at, "at");
    }
}
