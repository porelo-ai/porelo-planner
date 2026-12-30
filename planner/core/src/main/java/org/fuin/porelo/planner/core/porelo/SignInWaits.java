package org.fuin.porelo.planner.core.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * The starts Porelo refused as their agent is not signed in, and when each is tried again. A wait
 * is kept by what its start orders, so one refusal speaks for every start that orders the same. Not
 * safe for use by several threads at once.
 */
public final class SignInWaits {

    private final SignInAsks asks;

    private final Clock clock;

    private final Map<List<String>, Wait> waits = new HashMap<>();

    /** What was refused in this pass, so Porelo need not be asked for it again. */
    private final Set<List<String>> refusedNow = new HashSet<>();

    /** Porelo's answer in this pass, or null before it was asked. */
    private SignInLooks.@Nullable Look look;

    /** One wait. */
    private static final class Wait {
        private final String agent;
        private Instant refusedAt;
        private Duration pause;

        /** What Porelo said last of the agent, or null before it did. */
        private SignInLooks.@Nullable State said;

        /** Whether the next refusal begins the pauses anew. */
        private boolean anew;

        private Wait(final String agent, final Instant refusedAt, final Duration pause) {
            this.agent = agent;
            this.refusedAt = refusedAt;
            this.pause = pause;
        }

        private Standing standing() {
            return new Standing(agent, said != null && said != SignInLooks.State.SIGNED_OUT);
        }
    }

    /**
     * Begins without a wait.
     *
     * @param asks what says how the agents are signed in, and the pauses
     * @param clock the time source
     */
    public SignInWaits(final SignInAsks asks, final Clock clock) {
        this.asks = asks;
        this.clock = clock;
    }

    /**
     * What keeps a start back.
     *
     * @param agent the agent to sign in
     * @param tried whether the start goes out again after a pause though nobody signs in, as Porelo
     *     does not call the agent signed out
     */
    public record Standing(String agent, boolean tried) {}

    /** Begins a pass, in which Porelo is asked at most once. */
    public void pass() {
        look = null;
        refusedNow.clear();
    }

    /**
     * Whether Porelo has to be asked before {@link #standing} can tell of a start.
     *
     * @param order what the start orders
     * @return whether it is asked for
     */
    public boolean wantsAnswer(final List<String> order) {
        return look == null && waits.containsKey(order) && !refusedNow.contains(order);
    }

    /**
     * Asks Porelo, which may take its time and changes nothing here.
     *
     * @return its answer, for {@link #answered}
     */
    public SignInLooks.Look ask() {
        return asks.looks().look();
    }

    /**
     * Takes Porelo's answer for this pass.
     *
     * @param answer the answer
     */
    public void answered(final SignInLooks.Look answer) {
        look = answer;
    }

    /**
     * What keeps a start back now. The wait stands until the start is answered otherwise, also
     * where this lets it go out.
     *
     * @param order what the start orders
     * @return the wait, or null where the start may go out
     */
    public @Nullable Standing standing(final List<String> order) {
        final @Nullable Wait wait = waits.get(order);
        if (wait == null) {
            return null;
        }
        if (refusedNow.contains(order) || !(look instanceof SignInLooks.Look.Answered answer)) {
            return wait.standing();
        }
        final SignInLooks.State said = answer.of(wait.agent);
        final SignInLooks.@Nullable State before = wait.said;
        wait.said = said;
        if (said == SignInLooks.State.SIGNED_OUT) {
            return wait.standing();
        }
        if (before != null && before != said) {
            wait.anew = true;
        }
        return wait.anew || !clock.instant().isBefore(wait.refusedAt.plus(wait.pause))
                ? null
                : wait.standing();
    }

    /**
     * Takes that Porelo refused a start as its agent is not signed in.
     *
     * @param order what the start orders
     * @param agent the agent Porelo named
     */
    public void refused(final List<String> order, final String agent) {
        final @Nullable Wait wait = waits.get(order);
        if (wait == null || !wait.agent.equals(agent)) {
            waits.put(order, new Wait(agent, clock.instant(), asks.first()));
        } else {
            wait.pause = wait.anew ? asks.first() : longer(wait.pause);
            wait.anew = false;
            wait.refusedAt = clock.instant();
        }
        refusedNow.add(order);
    }

    private Duration longer(final Duration pause) {
        final Duration doubled = pause.multipliedBy(2);
        return doubled.compareTo(asks.most()) < 0 ? doubled : asks.most();
    }

    /**
     * Forgets waits, such as one whose start was answered otherwise.
     *
     * @param orders whether to forget the wait of what a start orders
     */
    public void forget(final Predicate<List<String>> orders) {
        waits.keySet().removeIf(orders);
    }
}
