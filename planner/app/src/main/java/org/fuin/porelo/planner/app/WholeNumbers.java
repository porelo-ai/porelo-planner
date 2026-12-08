package org.fuin.porelo.planner.app;

import java.math.BigDecimal;
import java.util.OptionalInt;
import tools.jackson.databind.JsonNode;

/**
 * Reads a whole number from the window's JSON as OpenAPI 3.1's {@code integer} takes it: any number
 * with no fractional part, so 90 and 90.0 alike.
 */
final class WholeNumbers {

    private WholeNumbers() {}

    /**
     * The number as an {@code int} when it is a JSON number with no fractional part within the
     * range of an {@code int}, or none for any other value.
     *
     * @param node the member as sent
     * @return the whole number, or none
     */
    static OptionalInt intValue(final JsonNode node) {
        if (node.isIntegralNumber()) {
            return node.canConvertToInt() ? OptionalInt.of(node.intValue()) : OptionalInt.empty();
        }
        if (node.isBigDecimal()) {
            return whole(node.decimalValue());
        }
        if (node.isFloatingPointNumber()) {
            final double value = node.doubleValue();
            if (!Double.isFinite(value)) {
                return OptionalInt.empty();
            }
            return whole(BigDecimal.valueOf(value));
        }
        return OptionalInt.empty();
    }

    private static OptionalInt whole(final BigDecimal value) {
        try {
            return OptionalInt.of(value.intValueExact());
        } catch (final ArithmeticException notWhole) {
            return OptionalInt.empty();
        }
    }
}
