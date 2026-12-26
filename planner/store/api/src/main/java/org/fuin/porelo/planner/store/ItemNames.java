package org.fuin.porelo.planner.store;

import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * How a tracker names one of its items beside its id. Only the tracker's adapter knows these forms,
 * so nothing works one out of an id, looks an item up by one or keeps one as a reference.
 *
 * @param sortKey the text that puts items in the order people of the tracker expect, two compared
 *     character by character
 * @param shortName the shortest name people of the tracker use inside the project, for showing
 *     alone; two items may have the same
 * @param mention the name a commit uses so that the tracker finds the item, or null for a store
 *     without a tracker
 */
public record ItemNames(String sortKey, String shortName, @Nullable String mention) {

    /** The most characters of each. */
    public static final int MOST = 200;

    private static final Pattern NUMBER = Pattern.compile("[0-9]+");

    /** The digits a number of a sort key is filled up to. */
    private static final int DIGITS = 10;

    private static final Pattern SORT_KEY = Pattern.compile("[ -~]{1," + MOST + "}");

    private static final Pattern MENTION =
            Pattern.compile("(?!-)(?!.*\\.\\.)[!-~]{1," + MOST + "}");

    /** Checks the bounds of each. */
    public ItemNames {
        if (!SORT_KEY.matcher(sortKey).matches()) {
            throw new IllegalArgumentException("A sort key is out of its bounds");
        }
        if (shortName.isEmpty()
                || shortName.length() > MOST
                || shortName.codePoints().anyMatch(ItemNames::breaks)) {
            throw new IllegalArgumentException("A short name is out of its bounds");
        }
        if (mention != null && !isMention(mention)) {
            throw new IllegalArgumentException("A mention is out of its bounds");
        }
    }

    private static boolean breaks(final int character) {
        return Character.isISOControl(character) || character == 0x2028 || character == 0x2029;
    }

    /**
     * The names of an item whose store has no tracker and makes its ids itself: its id is its short
     * name, and its id with each number filled up with zeros sorts it, so 99 stands before 502.
     *
     * @param id the item's id
     * @return the names
     */
    public static ItemNames of(final String id) {
        final String filled =
                NUMBER.matcher(id)
                        .replaceAll(
                                found ->
                                        "0".repeat(Math.max(0, DIGITS - found.group().length()))
                                                + found.group());
        return new ItemNames(filled.length() > MOST ? id : filled, id, null);
    }

    /**
     * Whether a text can stand as the name a commit uses: printable, without a space, no option and
     * no way up a path.
     *
     * @param text the text
     * @return whether it can
     */
    public static boolean isMention(final String text) {
        return MENTION.matcher(text).matches();
    }
}
