package org.fuin.porelo.planner.core.features;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What one project's record says of its plans at one look, as far as a feature's need depends on
 * it.
 *
 * @param running how many plans run
 * @param unread how many plans could not be read, which may run
 * @param working how many tasks of plans are at work
 * @param over the keys of the offers of plans whose task is over, or whose start was sent with
 *     nothing heard of it: each counts while Porelo may still hold its task
 * @param end when the first running plan ends by its time, or null while none runs
 * @param homeserver false only where it is known that the homeserver is not installed
 */
public record PlansNow(
        int running,
        int unread,
        int working,
        List<String> over,
        @Nullable Instant end,
        boolean homeserver) {

    /** A project without any plan. */
    public static final PlansNow NONE = new PlansNow(0, 0, 0, List.of(), null, true);

    /** A project whose record could not be read: a plan of it may run. */
    public static final PlansNow UNREADABLE = new PlansNow(0, 1, 0, List.of(), null, true);

    /** Keeps the keys as they are. */
    public PlansNow {
        over = List.copyOf(over);
    }

    /**
     * Reads the facts from a project's plans and its work record.
     *
     * @param plans the plans that could be read
     * @param unread how many could not
     * @param work the work record
     * @param homeserver false only where it is known that the homeserver is not installed
     * @return the facts
     */
    public static PlansNow of(
            final List<Plan> plans,
            final int unread,
            final Snapshot work,
            final boolean homeserver) {
        int running = 0;
        @Nullable Instant end = null;
        for (final Plan plan : plans) {
            if (plan.running()) {
                running++;
                final Instant its = plan.bounds().end();
                end = end == null || its.isBefore(end) ? its : end;
            }
        }
        int working = 0;
        final List<String> over = new ArrayList<>();
        for (final Run run : work.runs().values()) {
            if (run.plan() == null) {
                continue;
            }
            for (final Offer offer : run.offers()) {
                final @Nullable Claim claim = offer.claim();
                if (offer.status().equals("STARTED")) {
                    working++;
                } else if (offer.task() != null || (claim != null && claim.startSent())) {
                    // A build carried void into a later run keeps its task, so the state alone
                    // does not tell.
                    over.add(offer.id());
                }
            }
        }
        return new PlansNow(running, unread, working, over, end, homeserver);
    }
}
