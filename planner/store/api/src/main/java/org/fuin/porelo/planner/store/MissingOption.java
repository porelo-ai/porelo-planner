package org.fuin.porelo.planner.store;

/**
 * The words of a board's fault for an option a field of the tracker's project lacks, in one place,
 * so whoever needs the option finds its fault among the board's.
 */
public final class MissingOption {

    /** The field that holds an item's state. */
    private static final String STATUS = "Status";

    private MissingOption() {}

    /**
     * Words the fault.
     *
     * @param field the field's name
     * @param option the option it lacks
     * @return the fault
     */
    public static String fault(final String field, final String option) {
        return "The project's field " + field + " has no option " + option;
    }

    /**
     * Words the fault of a state no item can be moved into, as the field of the states lacks it.
     *
     * @param state the state
     * @return the fault
     */
    public static String ofState(final String state) {
        return fault(STATUS, state);
    }
}
