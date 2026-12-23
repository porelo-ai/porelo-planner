package org.fuin.porelo.planner.core.plan;

import java.util.regex.Pattern;

/**
 * A reason as a fixed code and its text.
 *
 * @param code the code, upper case with underscores
 * @param text the words, one line of at most 400 characters without a control or a format mark
 */
public record Reason(String code, String text) {

    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    /** Refuses a code that is not one and a text that is blank or more than a line. */
    public Reason {
        if (!CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("A reason's code is upper case with underscores");
        }
        if (text.isBlank() || text.length() > 400 || !text.codePoints().allMatch(Reason::shown)) {
            throw new IllegalArgumentException("A reason's text is one line of words");
        }
    }

    /** Whether a point stands as itself: none that breaks the line, hides or turns the words. */
    private static boolean shown(final int point) {
        return !(Character.isISOControl(point)
                || Character.getType(point) == Character.FORMAT
                || point == 0x2028
                || point == 0x2029);
    }
}
