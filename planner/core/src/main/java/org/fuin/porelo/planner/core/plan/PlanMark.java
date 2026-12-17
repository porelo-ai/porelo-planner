package org.fuin.porelo.planner.core.plan;

import org.jspecify.annotations.Nullable;

/**
 * What an issue's tracker field {@code Plan} says: the planner's host id and the id of the plan
 * that holds the issue, written {@code <host id>/<plan id>}. The host id is opaque: it names the
 * planner's state, never the machine.
 *
 * @param host the host id of the planner whose plan holds the issue
 * @param plan the plan's id
 */
public record PlanMark(String host, String plan) {

    /**
     * Refuses a blank part, a part with blanks at its ends and a part holding the separator, each
     * of which would read back as another mark.
     */
    public PlanMark {
        if (!kept(host) || !kept(plan)) {
            throw new IllegalArgumentException(
                    "A plan mark is two parts that are not blank, have no blanks at their ends and"
                            + " hold no '/'");
        }
    }

    /**
     * Whether a text is a part of a mark as it reads back: not blank, no blanks at its ends, no
     * separator.
     *
     * @param part the text
     * @return true when it is
     */
    public static boolean kept(final String part) {
        return !part.isBlank() && part.equals(part.strip()) && !part.contains("/");
    }

    /**
     * Reads a field's text, its blanks at both ends taken off.
     *
     * @param text the field's text, or null when it is empty
     * @return the mark; null for no text, a blank one, or one that is not two parts that are not
     *     blank and have no blanks at their ends around exactly one '/', which names no plan of any
     *     planner
     */
    public static @Nullable PlanMark of(final @Nullable String text) {
        if (text == null) {
            return null;
        }
        final String kept = text.strip();
        final int cut = kept.indexOf('/');
        if (cut < 0 || cut != kept.lastIndexOf('/')) {
            return null;
        }
        final String host = kept.substring(0, cut);
        final String plan = kept.substring(cut + 1);
        return kept(host) && kept(plan) ? new PlanMark(host, plan) : null;
    }

    /**
     * The field's text that names this mark.
     *
     * @return {@code <host>/<plan>}
     */
    public String text() {
        return host + "/" + plan;
    }

    /**
     * Whether this mark names the plan given of the host given.
     *
     * @param host a host id
     * @param plan a plan's id
     * @return true when both are its own
     */
    public boolean names(final String host, final String plan) {
        return this.host.equals(host) && this.plan.equals(plan);
    }
}
