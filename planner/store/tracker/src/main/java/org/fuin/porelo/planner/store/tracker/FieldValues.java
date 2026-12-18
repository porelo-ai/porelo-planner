package org.fuin.porelo.planner.store.tracker;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.jspecify.annotations.Nullable;

/**
 * Compares a board's field values. A tracker may answer a choice as plain text while it does not
 * know the field's definition yet, as it does for an organization's own issue field, and as a
 * choice later: both name the same value.
 */
final class FieldValues {

    private FieldValues() {}

    /**
     * Whether two values are the same, a choice and a text by their words.
     *
     * @param one a value, or null for none
     * @param other another, or null for none
     * @return true when they are the same value
     */
    static boolean same(final @Nullable FieldValue one, final @Nullable FieldValue other) {
        return Objects.equals(plain(one), plain(other));
    }

    /**
     * Whether two issues hold the same fields with the same values.
     *
     * @param some an issue's fields
     * @param others another's
     * @return true when they do
     */
    static boolean same(
            final Map<FieldName, FieldValue> some, final Map<FieldName, FieldValue> others) {
        return plain(some).equals(plain(others));
    }

    /**
     * {@return the words of a choice or a text; null for none and for any other kind}
     *
     * @param value the value
     */
    static @Nullable String words(final @Nullable FieldValue value) {
        return plain(value) instanceof FieldValue.Text text ? text.value() : null;
    }

    private static @Nullable FieldValue plain(final @Nullable FieldValue value) {
        return value instanceof FieldValue.Option option
                ? new FieldValue.Text(option.name())
                : value;
    }

    private static Map<FieldName, FieldValue> plain(final Map<FieldName, FieldValue> fields) {
        final Map<FieldName, FieldValue> plain = new LinkedHashMap<>();
        fields.forEach((name, value) -> plain.put(name, Objects.requireNonNull(plain(value))));
        return plain;
    }
}
