package org.fuin.porelo.planner.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.work.Offered;
import org.jspecify.annotations.Nullable;

/** Hands the offers a person ordered to the planner's own start, and tells what became of each. */
interface OfferHandover {

    /** A planner that starts nothing: every offer is only starting. */
    OfferHandover NONE =
            new OfferHandover() {
                @Override
                public Map<String, StartResult> order(
                        final String project, final List<Offered> offers) {
                    final Map<String, StartResult> starting = new LinkedHashMap<>();
                    offers.forEach(
                            offer -> starting.put(offer.offer(), new StartResult.Starting()));
                    return starting;
                }

                @Override
                public StartResult discussion(final String project, final Offered offer) {
                    return new StartResult.Starting();
                }

                @Override
                public void changed(final String project) {}
            };

    /**
     * Starts the offers of an order the person gave, once their record is saved, and waits for the
     * first pass over them. An offer that is not unattended runs with the person, who pressed for
     * it by ordering it.
     *
     * @param project the project's name
     * @param offers the order's offers
     * @return what became of each offer's start, by its id
     */
    Map<String, StartResult> order(String project, List<Offered> offers);

    /**
     * Starts the task that discusses an idea, once its offer is followed, and waits for the first
     * pass over it. The person pressed for it by asking for the discussion.
     *
     * @param project the project's name
     * @param offer the discussion's offer
     * @return what became of its start
     */
    StartResult discussion(String project, Offered offer);

    /**
     * Tells that the project's runs changed in a way no report tells, such as a stop, so a pass
     * looks at them.
     *
     * @param project the project's name
     */
    void changed(String project);

    /**
     * What the project's running plan decided at its last pass: the groups it holds back and why it
     * starts nothing.
     *
     * @param project the project's name
     * @return the decision, or null where no plan ran at that pass or none was made
     */
    default PlacedOffers.@Nullable Decision placed(final String project) {
        return null;
    }
}
