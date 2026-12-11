package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.jspecify.annotations.Nullable;

/**
 * The holds on the account's starts, the agents' usage limits and the deputy's state, read from one
 * answer of Porelo's list. Only an empty list says none; an answer that names no list, a list in
 * another form or no answer at all is a hold, every agent's limit reached and no live deputy.
 */
public final class StartsHoldsOverCalls implements StartsHolds {

    /** How long the list may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    private final BooleanSupplier mock;

    /**
     * What the last answer said of the agents' limits and the deputy, set as one value, so a pass
     * never reads one from an answer and the other from the next.
     */
    private record Account(PlanHolds.Usage usage, boolean deputyLive) {}

    private static final Account UNREAD = new Account(new PlanHolds.Usage.Unreadable(), false);

    private volatile Account account = UNREAD;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public StartsHoldsOverCalls(final PoreloCalls calls) {
        this(calls, () -> false);
    }

    /**
     * Reads over porelod's socket, outside the mock mode, which holds nothing.
     *
     * @param calls the calls to porelod
     * @param mock whether the planner serves the mock board, which reads no limit or deputy
     */
    public StartsHoldsOverCalls(final PoreloCalls calls, final BooleanSupplier mock) {
        this.calls = calls;
        this.mock = mock;
    }

    @Override
    public Held read() {
        final Map<String, Object> answer;
        try {
            answer = calls.call("List", Map.of(), LIMIT);
        } catch (final RuntimeException unread) {
            // Anything that breaks inside the call is no answer either, so the starter asks again.
            account = UNREAD;
            return new Held.NotReadable();
        }
        account = new Account(usage(answer.get("usageReached")), deputyLive(answer.get("deputy")));
        return held(answer.get("startsHeld"));
    }

    @Override
    public PlanHolds.Usage usage() {
        return mock.getAsBoolean() ? PlanHolds.Usage.NONE : account.usage();
    }

    @Override
    public boolean deputyLive() {
        return mock.getAsBoolean() || account.deputyLive();
    }

    /**
     * Reads the agents' usage limits as Porelo's List and Watch both give them. Only an empty list
     * says none; no list, a list in another form or an entry without its agent or provider is not
     * readable, which keeps every agent.
     *
     * @param listed the answer's {@code usageReached}
     * @return what it says
     */
    public static PlanHolds.Usage usage(final @Nullable Object listed) {
        if (!(listed instanceof List<?> entries)) {
            return new PlanHolds.Usage.Unreadable();
        }
        final List<PlanHolds.Limit> limits = new ArrayList<>();
        for (final Object each : entries) {
            if (!(each instanceof Map<?, ?> entry)
                    || !(entry.get("agent") instanceof String agent)
                    || agent.isBlank()
                    || !(entry.get("provider") instanceof String provider)) {
                return new PlanHolds.Usage.Unreadable();
            }
            final @Nullable Object until = entry.get("until");
            if (until != null && !(until instanceof String)) {
                return new PlanHolds.Usage.Unreadable();
            }
            limits.add(new PlanHolds.Limit(agent, provider, until == null ? null : instant(until)));
        }
        return new PlanHolds.Usage.Read(limits);
    }

    /**
     * Reads the deputy's state as Porelo's List and Watch both give it: live where it is LIVE, or
     * NONE as no deputy is set up; DOWN, no deputy member, one in another form or a state not known
     * is not live.
     *
     * @param deputy the answer's {@code deputy}
     * @return whether the deputy holds nothing back
     */
    public static boolean deputyLive(final @Nullable Object deputy) {
        return deputy instanceof Map<?, ?> given
                && given.get("state") instanceof String state
                && (state.equals("LIVE") || state.equals("NONE"));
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
