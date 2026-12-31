package org.fuin.porelo.planner.analysis;

import java.util.Arrays;
import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Words copied from an issue, told apart from the prose around them whatever their blanks. */
public final class Quote {

    /** What stands for copied words left out: no letter, so nothing beside it joins them. */
    private static final String LEFT_OUT = "\u2026";

    private static final Pattern MARK = Pattern.compile("\\s*(?:[-*+]|[0-9]{1,9}[.)])(?:\\s+|$)");

    private Quote() {}

    /** The words without the list mark before them, every run of blanks as one. */
    static String plain(final String words) {
        final Matcher mark = MARK.matcher(words);
        return (mark.lookingAt() ? words.substring(mark.end()) : words)
                .replaceAll("\\s+", " ")
                .strip();
    }

    /** Whether a text holds the words. */
    static boolean holds(final String text, final String words) {
        return text.replaceAll("\\s+", " ").contains(plain(words));
    }

    /**
     * A text with the copied words left out of it.
     *
     * @param text the text
     * @param copied the words copied, each on its own
     * @return the text, a sign of omission where they stood
     */
    public static String without(final String text, final Collection<String> copied) {
        String left = text;
        for (final String words : copied) {
            final String plain = plain(words);
            if (!plain.isEmpty()) {
                left =
                        Pattern.compile(
                                        Arrays.stream(plain.split(" "))
                                                .map(Pattern::quote)
                                                .collect(Collectors.joining("\\s+")))
                                .matcher(left)
                                .replaceAll(LEFT_OUT);
            }
        }
        return left;
    }
}
