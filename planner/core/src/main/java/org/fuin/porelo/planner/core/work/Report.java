package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.NextStep;
import org.jspecify.annotations.Nullable;

/**
 * A report carries no ownership or state; both come from the saved offer. Only ENDED carries {@code
 * ended}, only LANDED carries {@code landed}, never empty, and only REFUSED carries {@code refusal}
 * and an empty {@code container}, since Porelo started no container.
 *
 * @param since when Porelo's record says the task started, null where the report names no such time
 */
public record Report(
        String offer,
        Event event,
        String container,
        String machine,
        @Nullable Ended ended,
        List<NextStep.Landing> landed,
        @Nullable StartRefusal refusal,
        @Nullable Instant since) {

    /** Keeps the landings as they were reported. */
    public Report {
        landed = List.copyOf(landed);
    }

    /** A report that names no start time. */
    public Report(
            final String offer,
            final Event event,
            final String container,
            final String machine,
            final @Nullable Ended ended,
            final List<NextStep.Landing> landed,
            final @Nullable StartRefusal refusal) {
        this(offer, event, container, machine, ended, landed, refusal, null);
    }

    /** A report that names no refusal. */
    public Report(
            final String offer,
            final Event event,
            final String container,
            final String machine,
            final @Nullable Ended ended,
            final List<NextStep.Landing> landed) {
        this(offer, event, container, machine, ended, landed, null);
    }

    /** A report that names no landing. */
    public Report(
            final String offer,
            final Event event,
            final String container,
            final String machine,
            final @Nullable Ended ended) {
        this(offer, event, container, machine, ended, List.of());
    }

    /** The report of a Start Porelo refused. */
    public static Report refused(
            final String offer, final String machine, final StartRefusal refusal) {
        return new Report(offer, Event.REFUSED, "", machine, null, List.of(), refusal);
    }
}
