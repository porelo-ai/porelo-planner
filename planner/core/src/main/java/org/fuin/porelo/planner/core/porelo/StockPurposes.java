package org.fuin.porelo.planner.core.porelo;

import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/** The purposes of the key stocks the planner draws from; the prefix names the program. */
public final class StockPurposes {

    private static final String PLAN = "planner/";
    private static final String PRESS = "planner/press/";
    private static final String ANALYSIS = "planner/analysis/";

    private StockPurposes() {}

    /**
     * The stock of a released plan, which all its runs draw from, or of a run in no plan.
     *
     * @param id the id of a released plan, or the planner's id of an ordered run that has a stock
     *     of its own; both are made unique
     * @return the purpose of its stock
     * @throws IllegalArgumentException where the id is blank or holds a slash, so none is named
     *     like a press
     */
    public static String plan(final String id) {
        return PLAN + name(id);
    }

    /**
     * The stock a run's tasks draw from: the one of the plan it was released in, which all runs of
     * that plan share, or its own for a run in no plan.
     *
     * @param run the run
     * @return the purpose of the stock
     */
    public static String of(final Run run) {
        final @Nullable String plan = run.plan();
        return plan(plan == null ? run.id() : plan);
    }

    /**
     * @param offer the id of an offer the person pressed a start for
     * @return the purpose of its stock
     * @throws IllegalArgumentException where the id is blank or holds a slash
     */
    public static String press(final String offer) {
        return PRESS + name(offer);
    }

    /**
     * @param analysis the id of an analysis, whose agents draw from a stock of its own
     * @return the purpose of its stock
     * @throws IllegalArgumentException where the id is blank or holds a slash
     */
    public static String analysis(final String analysis) {
        return ANALYSIS + name(analysis);
    }

    private static String name(final String id) {
        if (id.isBlank() || id.indexOf('/') >= 0) {
            throw new IllegalArgumentException("A stock is named by one id, not " + id);
        }
        return id;
    }
}
