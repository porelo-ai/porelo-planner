package org.fuin.porelo.planner.store.tracker;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.issues.FieldNames;

/**
 * An item's field values as a write compares them, the same for the board's read and for the
 * tracker's answer: only the board's fields and Priority, and a number in one form however the
 * tracker wrote it.
 */
final class TrackerFieldValues {

    private TrackerFieldValues() {}

    /**
     * The values compared.
     *
     * @param values the values by field name
     * @param board the names of the board's fields
     * @return the board's fields and Priority, Title left out, each number in its board form
     */
    static Map<String, String> compared(final Map<String, String> values, final Set<String> board) {
        final Map<String, String> kept = new LinkedHashMap<>();
        values.forEach(
                (name, value) -> {
                    if (!FieldNames.TITLE.equals(name)
                            && (board.contains(name) || FieldNames.PRIORITY.equals(name))) {
                        kept.put(name, canonical(value));
                    }
                });
        return Map.copyOf(kept);
    }

    /** A number in the form the board reads it, whole without a fraction; any other text as is. */
    static String canonical(final String value) {
        try {
            final double parsed = Double.parseDouble(value.strip());
            return Double.isFinite(parsed) ? IssuesBoardWriter.numberText(parsed) : value;
        } catch (final NumberFormatException e) {
            return value;
        }
    }
}
