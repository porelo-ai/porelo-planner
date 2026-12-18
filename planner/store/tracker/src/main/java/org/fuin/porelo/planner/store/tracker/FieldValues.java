package org.fuin.porelo.planner.store.tracker;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.jspecify.annotations.Nullable;

/**
 * Compares a board's field values. A tracker may answer any value as plain text while it does not
 * know the field's definition yet, as it does for an organization's own issue field, and in the
 * field's own kind later: both are the same value.
 */
final class FieldValues {

    private FieldValues() {}

    /**
     * Whether two values are the same: a text and a value of another kind by what the text says in
     * that kind, two numbers by their size.
     *
     * @param one a value, or null for none
     * @param other another, or null for none
     * @return true when they are the same value
     */
    static boolean same(final @Nullable FieldValue one, final @Nullable FieldValue other) {
        if (one instanceof FieldValue.Text text && other != null) {
            return says(text.value(), other);
        }
        if (other instanceof FieldValue.Text text && one != null) {
            return says(text.value(), one);
        }
        if (one instanceof FieldValue.Number some && other instanceof FieldValue.Number others) {
            return some.value().compareTo(others.value()) == 0;
        }
        return Objects.equals(one, other);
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
        return some.keySet().equals(others.keySet())
                && some.entrySet().stream()
                        .allMatch(field -> same(field.getValue(), others.get(field.getKey())));
    }

    /**
     * {@return the words of a choice or a text; null for none and for any other kind}
     *
     * @param value the value
     */
    static @Nullable String words(final @Nullable FieldValue value) {
        return switch (value) {
            case FieldValue.Text text -> text.value();
            case FieldValue.Option option -> option.name();
            case null, default -> null;
        };
    }

    /** Whether a text names the value given, in that value's kind. */
    private static boolean says(final String text, final FieldValue value) {
        return switch (value) {
            case FieldValue.Text other -> text.equals(other.value());
            case FieldValue.Option option -> text.equals(option.name());
            case FieldValue.Iteration iteration -> text.equals(iteration.title());
            case FieldValue.Date date -> text.equals(date.value().toString());
            case FieldValue.Number number -> {
                try {
                    yield new BigDecimal(text).compareTo(number.value()) == 0;
                } catch (final NumberFormatException noNumber) {
                    yield false;
                }
            }
        };
    }
}
