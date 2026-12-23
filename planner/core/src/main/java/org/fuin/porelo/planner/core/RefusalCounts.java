package org.fuin.porelo.planner.core;

import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/** Counts the refused starts of each issue of a plan from what a write changes in its run. */
final class RefusalCounts {

    private RefusalCounts() {}

    /**
     * The counts once a run is written: an offer still offered that is refused now and was not
     * before counts one for each of its issues, so a refusal read or written again counts nothing;
     * an offer started now clears the count of its issues. What Porelo did not refuse counts
     * nothing: an offer that ended without a start, one the planner itself did not start and one
     * whose start's end is unknown; nor does a run of no plan.
     *
     * @param counts the counts so far
     * @param before the run as it stood, or null for a new one
     * @param run the run as written
     * @return the counts
     */
    static Map<String, RefusedStarts> after(
            final Map<String, RefusedStarts> counts, final @Nullable Run before, final Run run) {
        final String plan = run.plan();
        if (plan == null || before == null) {
            return counts;
        }
        final Map<String, Offer> stood = new HashMap<>();
        before.offers().forEach(offer -> stood.put(offer.id(), offer));
        final Map<String, RefusedStarts> after = new HashMap<>(counts);
        for (final Offer offer : run.offers()) {
            final Offer was = stood.get(offer.id());
            if (was == null) {
                continue;
            }
            if (offer.status().equals("STARTED") && !was.status().equals("STARTED")) {
                offer.binding().issues().forEach(after::remove);
            } else if (offer.status().equals("OFFERED")
                    && ofPorelo(offer.startRefusal())
                    && !ofPorelo(was.startRefusal())) {
                offer.binding()
                        .issues()
                        .forEach(issue -> after.compute(issue, (id, kept) -> more(plan, kept)));
            }
        }
        return after;
    }

    private static boolean ofPorelo(final @Nullable StartRefusal refusal) {
        return refusal != null
                && !refusal.name().equals(OfferStarts.NOT_STARTED)
                && !refusal.name().equals(OfferStarts.START_UNKNOWN);
    }

    private static RefusedStarts more(final String plan, final @Nullable RefusedStarts kept) {
        return new RefusedStarts(
                plan, kept != null && kept.plan().equals(plan) ? kept.count() + 1 : 1);
    }
}
