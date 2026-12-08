package org.fuin.porelo.planner.core.work;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What Porelo refused a Start with, as the planner reports it: Porelo's own name for the refusal,
 * its parameters and its words. The planner keeps every well-shaped name as given and judges none.
 *
 * @param name the refusal's name, 1 to 64 letters and digits
 * @param parameters the refusal's parameters, at most 16, each key 1 to 64 characters and each
 *     value at most 500
 * @param detail Porelo's words, at most 1000 characters, line breaks allowed
 */
public record StartRefusal(String name, Map<String, String> parameters, String detail) {
    /** The most characters of Porelo's words a refusal keeps, as the contract holds. */
    public static final int MOST_DETAIL = 1000;

    /** Keeps the parameters in the order they were reported, immutable. */
    public StartRefusal {
        parameters = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }

    /**
     * Fits what Porelo refused with into the bounds above, so reporting it can never be refused:
     * the name keeps its letters and digits, the parameters the first 16 that have a key, and the
     * words are kept as {@link #words} keeps them.
     *
     * @param name Porelo's name for the refusal
     * @param parameters its parameters
     * @param detail Porelo's words
     * @return the refusal inside the bounds
     */
    public static StartRefusal clipped(
            final String name, final Map<String, String> parameters, final String detail) {
        final String letters = name.replaceAll("[^A-Za-z0-9]", "");
        final Map<String, String> kept = new LinkedHashMap<>();
        for (final Map.Entry<String, String> parameter : parameters.entrySet()) {
            final String key = clip(parameter.getKey(), 64, false);
            if (!key.isEmpty() && kept.size() < 16) {
                kept.put(key, clip(parameter.getValue(), 500, false));
            }
        }
        return new StartRefusal(
                letters.isEmpty()
                        ? "Refused"
                        : letters.substring(0, Math.min(64, letters.length())),
                kept,
                words(detail));
    }

    /**
     * Porelo's words as a refusal keeps them: line breaks stay, other control characters and those
     * that turn or break a line are dropped, and words over {@value #MOST_DETAIL} characters lose
     * their middle, never their end, where the reason that ended the start stands.
     *
     * @param text Porelo's words
     * @return the words inside the bound
     */
    public static String words(final String text) {
        final int[] points = text.codePoints().filter(point -> kept(point, true)).toArray();
        if (points.length <= MOST_DETAIL) {
            return new String(points, 0, points.length);
        }
        final int head = MOST_DETAIL / 4;
        final int tail = MOST_DETAIL - head - CUT.length();
        return new String(points, 0, head) + CUT + new String(points, points.length - tail, tail);
    }

    /** Where words over the bound lost their middle. */
    private static final String CUT = "\n…\n";

    private static boolean kept(final int point, final boolean lines) {
        return lines && (point == '\n' || point == '\r')
                || !(Character.isISOControl(point)
                        || Character.getType(point) == Character.FORMAT
                        || point == 0x2028
                        || point == 0x2029);
    }

    private static String clip(final String text, final int most, final boolean lines) {
        return text.codePoints()
                .filter(point -> kept(point, lines))
                .limit(most)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }
}
