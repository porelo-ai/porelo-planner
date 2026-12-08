package org.fuin.porelo.planner.core.porelo;

/** The purposes of the key stocks the planner draws from; the prefix names the program. */
public final class StockPurposes {

    private static final String PLAN = "planner/";
    private static final String PRESS = "planner/press/";

    private StockPurposes() {}

    /**
     * @param run the planner's id of an ordered run
     * @return the purpose of its stock
     * @throws IllegalArgumentException where the id is blank or holds a slash, so no run is named
     *     like a press
     */
    public static String plan(final String run) {
        return PLAN + name(run);
    }

    /**
     * @param offer the id of an offer the person pressed a start for
     * @return the purpose of its stock
     * @throws IllegalArgumentException where the id is blank or holds a slash
     */
    public static String press(final String offer) {
        return PRESS + name(offer);
    }

    private static String name(final String id) {
        if (id.isBlank() || id.indexOf('/') >= 0) {
            throw new IllegalArgumentException("A stock is named by one id, not " + id);
        }
        return id;
    }
}
