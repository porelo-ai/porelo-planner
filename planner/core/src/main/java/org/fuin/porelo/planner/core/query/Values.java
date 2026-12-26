package org.fuin.porelo.planner.core.query;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Compares two cells of one type group. */
final class Values {

    private Values() {}

    static int compare(final Object a, final Object b) {
        if (a instanceof Long x && b instanceof Long y) {
            return Long.compare(x, y);
        }
        if (a instanceof Double x && b instanceof Double y && finite(x) && finite(y)) {
            // -0.0 and 0.0 are one number here, as they are to the exact comparison below.
            return x < y ? -1 : x > y ? 1 : 0;
        }
        if (a instanceof Number x && b instanceof Number y) {
            return exact(x).compareTo(exact(y));
        }
        if (a instanceof String x && b instanceof String y) {
            return x.compareTo(y);
        }
        if (a instanceof Boolean x && b instanceof Boolean y) {
            return Boolean.compare(x, y);
        }
        if (a instanceof Instant x && b instanceof Instant y) {
            return x.compareTo(y);
        }
        throw new IllegalStateException("A cell does not hold the class its column's type names.");
    }

    /**
     * Compares ids by the keys their tracker sorts them by, character by character. An id without a
     * key, as an outside blocker's, stands after the others in the order of its text; so do ids of
     * one key among themselves, so only the same id compares equal.
     */
    static int compareIds(
            final String a, final String b, final Function<String, @Nullable String> sortKeys) {
        final String keyA = sortKeys.apply(a);
        final String keyB = sortKeys.apply(b);
        if (keyA == null || keyB == null) {
            return keyA == null ? keyB == null ? a.compareTo(b) : 1 : -1;
        }
        final int keys = keyA.compareTo(keyB);
        return keys != 0 ? keys : a.compareTo(b);
    }

    private static boolean finite(final double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    /**
     * The key a cell is looked up by in a set of literals of the same kind, or null when the cell
     * can equal no literal in it: a whole number is a {@code Long}, a decimal that is a whole
     * number in range too; other decimals stay doubles, -0.0 as 0.0.
     */
    static @Nullable Object key(final Object value) {
        if (value instanceof Long) {
            return value;
        }
        if (value instanceof Double decimal) {
            if (!finite(decimal)) {
                return null;
            }
            final double whole = decimal;
            if (whole == Math.rint(whole) && whole >= -0x1p63 && whole < 0x1p63) {
                return (long) whole;
            }
            return whole + 0.0;
        }
        return value;
    }

    private static BigDecimal exact(final Number number) {
        if (number instanceof Long value) {
            return BigDecimal.valueOf(value);
        }
        final double value = number.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalStateException("A decimal cell is not a finite number.");
        }
        return new BigDecimal(value);
    }
}
