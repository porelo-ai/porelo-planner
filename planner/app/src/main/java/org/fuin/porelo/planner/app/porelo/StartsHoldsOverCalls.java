package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.jspecify.annotations.Nullable;

/**
 * The holds on the account's starts, read from Porelo's list. Only an empty list says none; an
 * answer that names no list, a list in another form or no answer at all is a hold.
 */
public final class StartsHoldsOverCalls implements StartsHolds {

    /** How long the list may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public StartsHoldsOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Held read() {
        final Map<String, Object> answer;
        try {
            answer = calls.call("List", Map.of(), LIMIT);
        } catch (final RuntimeException unread) {
            // Anything that breaks inside the call is no answer either, so the starter asks again.
            return new Held.NotReadable();
        }
        return held(answer.get("startsHeld"));
    }

    /**
     * Reads the holds as Porelo's List and Watch both give them. Only an empty list says none; no
     * list, a list in another form or an entry that is no hold is not readable, which holds.
     *
     * @param listed the answer's {@code startsHeld}
     * @return what it says
     */
    public static Held held(final @Nullable Object listed) {
        if (!(listed instanceof List<?> entries)) {
            return new Held.NotReadable();
        }
        final List<Hold> holds = new ArrayList<>();
        for (final Object each : entries) {
            final @Nullable Hold hold = hold(each);
            if (hold == null) {
                return new Held.NotReadable();
            }
            holds.add(hold);
        }
        return holds.isEmpty() ? new Held.None() : new Held.Standing(holds);
    }

    /**
     * Reads one hold; a kind not known is kept by its word.
     *
     * @param entry one entry of a list of holds
     * @return the hold, or null where the entry is none
     */
    public static @Nullable Hold hold(final @Nullable Object entry) {
        if (!(entry instanceof Map<?, ?> hold)
                || !(hold.get("kind") instanceof String kind)
                || !(hold.get("id") instanceof String id)) {
            return null;
        }
        final List<String> reasons = new ArrayList<>();
        final Object given = hold.get("reasons");
        if (given instanceof List<?> listed) {
            for (final Object reason : listed) {
                if (!(reason instanceof String word)) {
                    return null;
                }
                reasons.add(word);
            }
        } else if (given != null) {
            return null;
        }
        return new Hold(
                kind,
                id,
                instant(hold.get("since")),
                hold.get("by") instanceof String by ? by : null,
                reasons);
    }

    private static @Nullable Instant instant(final @Nullable Object value) {
        try {
            return Instant.parse(String.valueOf(value));
        } catch (final DateTimeParseException unread) {
            return null;
        }
    }
}
