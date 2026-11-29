package org.fuin.porelo.planner.core.query;

import java.math.BigDecimal;
import java.time.Instant;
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
     * Compares two ids: by repository, then by number, where an id is {@code
     * <repository>#<number>}; an id of another form is its own repository with no number, so it
     * keeps its text order and the order stays total.
     */
    static int compareIds(final String a, final String b) {
        final int hashA = a.lastIndexOf('#');
        final int hashB = b.lastIndexOf('#');
        final boolean refA = isNumber(a, hashA);
        final boolean refB = isNumber(b, hashB);
        final int repositories =
                (refA ? a.substring(0, hashA) : a).compareTo(refB ? b.substring(0, hashB) : b);
        if (repositories != 0) {
            return repositories;
        }
        if (!refA && !refB) {
            return 0;
        }
        if (refA != refB) {
            // The id of another form stands before a numbered one of the same text.
            return refA ? 1 : -1;
        }
        final BigDecimal numberA = new BigDecimal(a.substring(hashA + 1));
        final BigDecimal numberB = new BigDecimal(b.substring(hashB + 1));
        final int numbers = numberA.compareTo(numberB);
        // One number written two ways, as #007 and #7, falls back to the text, so only the same
        // id compares equal.
        return numbers != 0 ? numbers : a.compareTo(b);
    }

    private static boolean isNumber(final String id, final int hash) {
        if (hash <= 0 || hash == id.length() - 1) {
            return false;
        }
        // A repository's name holds no space: words that end in a number, such as an outside
        // wait's, are no id and keep their text order.
        for (int at = 0; at < hash; at++) {
            if (Character.isWhitespace(id.charAt(at))) {
                return false;
            }
        }
        for (int at = hash + 1; at < id.length(); at++) {
            final char c = id.charAt(at);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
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
