package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Checks only new board prose for dates that refuse a write and attribution that warns. */
public final class BoardTextCheck {

    /** Line separators are normalized only for code context, never in a finding's source line. */
    private static final Pattern BREAKS = Pattern.compile("\\R");

    /**
     * Full month names and the standard abbreviations, with an optional period, capitalized or in
     * capitals as a month is: a lowercase "may" or "mar" is an ordinary word, as in "at most 10 may
     * fail".
     */
    private static final String MONTH_CAPITALIZED =
            "(?:Jan(?:uary|\\.)?|Feb(?:ruary|\\.)?|Mar(?:ch|\\.)?|Apr(?:il|\\.)?|May\\.?"
                    + "|Jun(?:e|\\.)?|Jul(?:y|\\.)?|Aug(?:ust|\\.)?|Sept?(?:ember|\\.)?"
                    + "|Oct(?:ober|\\.)?|Nov(?:ember|\\.)?|Dec(?:ember|\\.)?)";

    /** A month written in capitals, as in a heading, is a month too. */
    private static final String MONTH =
            "(?:"
                    + MONTH_CAPITALIZED
                    + "|"
                    + MONTH_CAPITALIZED.toUpperCase(java.util.Locale.ROOT)
                    + ")";

    /**
     * A month date has a day from 1 through 31, optionally written with a leading zero or an
     * ordinal ending.
     */
    private static final String DAY = "(?:[12][0-9]|3[01]|0?[1-9])(?:st|nd|rd|th)?";

    /** ISO shapes and English month dates are recognized without interpreting a calendar. */
    private static final Pattern DATE =
            Pattern.compile(
                    "[0-9]{4}-[0-9]{2}-[0-9]{2}|"
                            + MONTH
                            + "\\h+"
                            + DAY
                            + "|"
                            + DAY
                            + "\\h+"
                            + MONTH);

    /** A time after an ISO date, as in an ISO timestamp, keeps it a date rather than a token. */
    private static final Pattern TIME = Pattern.compile("T[0-9]{2}:[0-9]{2}");

    /** Attribution names one agent, rather than a role's ordinary work. */
    private static final String AGENT = "Agent\\h+[A-Za-z][A-Za-z0-9_-]*";

    /** Narrow attribution phrases keep current statements about roles writable. */
    private static final Pattern ATTRIBUTION =
            Pattern.compile(
                    "(?<![\\p{L}\\p{N}_])(?:"
                            + String.join(
                                    "|",
                                    List.of(
                                            "asked\\h+for\\h+by",
                                            "at\\h+the\\h+request\\h+of",
                                            "as\\h+the\\h+operator\\h+(?:chose|decided|set\\h+it)",
                                            "(?:by|on)\\h+the\\h+operator['’]s\\h+(?:word|decision)",
                                            "(?:agreed|settled)\\h+with\\h+" + AGENT,
                                            "as\\h+" + AGENT + "\\h+named",
                                            "on\\h+behalf\\h+of\\h+" + AGENT,
                                            "\\(" + AGENT + "['’]s\\h+reading"))
                            + ")(?![\\p{L}\\p{N}_])",
                    Pattern.CASE_INSENSITIVE);

    /** All checks are pure functions of the old and new text. */
    private BoardTextCheck() {}

    /** The consequence of a finding, for the caller that decides whether to save. */
    public enum Kind {
        /** A standalone date in changed prose refuses the write. */
        TEXT_DATED,
        /** Attribution in changed prose warns without refusing the write. */
        WHO_ASKED
    }

    /**
     * One kind found on one new or changed line, with its source text unchanged.
     *
     * @param kind the refusal or warning
     * @param item the item's id
     * @param part the part's name
     * @param line the 1-based line number in the new text, always 1 for a title
     * @param text the original line, including its whitespace
     */
    public record Finding(Kind kind, String item, String part, int line, String text) {}

    /**
     * Checks lines absent from the old text. A retained line is exempt wherever it now stands and
     * however often it occurs. Code context comes from the whole new text; paired backtick spans
     * and backtick or tilde fences protect their contents. A title is one line and has no block
     * fences. Each changed line produces at most one finding per kind, dates before attribution.
     *
     * @param item the item's id
     * @param part the part's name, with {@code title} checked as one line
     * @param oldText the previous text, null or empty for a new part
     * @param newText the text to be written
     * @return immutable findings in new-line order, empty for clean text
     */
    public static List<Finding> check(
            final String item,
            final String part,
            final @Nullable String oldText,
            final String newText) {
        final boolean title = part.equals("title");
        final Set<String> old =
                new HashSet<>(Arrays.asList(lines(oldText == null ? "" : oldText, title)));
        final String[] added = lines(newText, title);
        final String[] prose = outsideCode(added, title);
        final List<Finding> findings = new ArrayList<>();
        for (int at = 0; at < added.length; at++) {
            if (old.contains(added[at])) {
                continue;
            }
            if (dated(prose[at])) {
                findings.add(new Finding(Kind.TEXT_DATED, item, part, at + 1, added[at]));
            }
            if (ATTRIBUTION.matcher(prose[at]).find()) {
                findings.add(new Finding(Kind.WHO_ASKED, item, part, at + 1, added[at]));
            }
        }
        return List.copyOf(findings);
    }

    /** A title keeps its whole value as one source line, even if its input contains a separator. */
    private static String[] lines(final String text, final boolean title) {
        return title ? new String[] {text} : BREAKS.split(text, -1);
    }

    /** Masks code with a non-word, non-space sentinel so fragments on its sides never join. */
    private static String[] outsideCode(final String[] lines, final boolean title) {
        return outsideSpans(String.join("\n", outsideFences(lines, title))).split("\n", -1);
    }

    /** Fences are read even on unchanged lines because they give changed lines their context. */
    private static List<String> outsideFences(final String[] lines, final boolean title) {
        final List<String> visible = new ArrayList<>();
        char fence = 0;
        int width = 0;
        for (final String original : lines) {
            final String line = title ? BREAKS.matcher(original).replaceAll(" ") : original;
            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == ' ') {
                indent++;
            }
            final int end =
                    !title
                                    && indent <= 3
                                    && indent < line.length()
                                    && (line.charAt(indent) == '`' || line.charAt(indent) == '~')
                            ? runEnd(line, indent)
                            : indent;
            if (fence != 0) {
                if (end - indent >= width
                        && line.charAt(indent) == fence
                        && line.substring(end).isBlank()) {
                    fence = 0;
                }
                visible.add("\u0000".repeat(line.length()));
            } else if (end - indent >= 3
                    && (line.charAt(indent) == '~' || line.indexOf('`', end) < 0)) {
                fence = line.charAt(indent);
                width = end - indent;
                visible.add("\u0000".repeat(line.length()));
            } else {
                visible.add(line);
            }
        }
        return visible;
    }

    /** Paired spans can cross prose line breaks but cannot cross a fenced block. */
    private static String outsideSpans(final String text) {
        final char[] prose = text.toCharArray();
        for (int at = 0; at < prose.length; ) {
            if (prose[at] != '`') {
                at++;
                continue;
            }
            int end = at + 1;
            while (end < prose.length && prose[end] == '`') {
                end++;
            }
            final int close = escaped(prose, at) ? -1 : closingSpan(prose, end, end - at);
            if (close < 0) {
                at = end;
                continue;
            }
            final int after = close + end - at;
            for (int masked = at; masked < after; masked++) {
                if (prose[masked] != '\n') {
                    prose[masked] = '\u0000';
                }
            }
            at = after;
        }
        // An escaped backtick is prose punctuation: it bounds a date as a blank does, never extends
        // it into a path.
        for (int at = 1; at < prose.length; at++) {
            if (prose[at] == '`' && prose[at - 1] == '\\' && escaped(prose, at)) {
                prose[at - 1] = ' ';
                prose[at] = ' ';
            }
        }
        return new String(prose);
    }

    /** A fence or span ends only after its whole run of equal delimiters. */
    private static int runEnd(final String line, final int at) {
        int end = at + 1;
        while (end < line.length() && line.charAt(end) == line.charAt(at)) {
            end++;
        }
        return end;
    }

    /** An escaped backtick cannot begin a span, but backslashes within code remain literal. */
    private static boolean escaped(final char[] text, final int at) {
        int slashes = 0;
        for (int before = at - 1; before >= 0 && text[before] == '\\'; before--) {
            slashes++;
        }
        return slashes % 2 != 0;
    }

    /** Only an equally long backtick run in the same paragraph closes a span. */
    private static int closingSpan(final char[] text, final int from, final int width) {
        for (int at = from; at < text.length; ) {
            if (text[at] == '\u0000') {
                return -1;
            }
            if (text[at] == '\n') {
                int next = at + 1;
                while (next < text.length
                        && text[next] != '\n'
                        && Character.isWhitespace(text[next])) {
                    next++;
                }
                if (next < text.length && text[next] == '\n') {
                    return -1;
                }
            }
            if (text[at] != '`') {
                at++;
                continue;
            }
            int end = at + 1;
            while (end < text.length && text[end] == '`') {
                end++;
            }
            if (end - at == width) {
                return at;
            }
            at = end;
        }
        return -1;
    }

    /** A date in a file name, identifier, path or URL remains a technical token. */
    private static boolean dated(final String line) {
        final Matcher dates = DATE.matcher(line);
        while (dates.find()) {
            final int start = dates.start();
            final int end = dates.end();
            if ((start == 0 || !token(line.codePointBefore(start)))
                    && (end == line.length()
                            || !tokenAfter(line, end)
                            || TIME.matcher(line).region(end, line.length()).lookingAt())
                    && !addressBefore(line, start)) {
                return true;
            }
        }
        return false;
    }

    /** Query delimiters do not separate a date from the path or URL token that contains it. */
    private static boolean addressBefore(final String line, final int at) {
        for (int before = at - 1; before >= 0; before--) {
            final char c = line.charAt(before);
            if (Character.isWhitespace(c) || c == '\u0000') {
                break;
            }
            if (c == '/' || c == '\\') {
                return true;
            }
        }
        return false;
    }

    /**
     * A period or colon ending a sentence or clause is punctuation, while a file extension or a
     * port belongs to its token.
     */
    private static boolean tokenAfter(final String line, final int at) {
        final int c = line.codePointAt(at);
        return c == '.' || c == ':'
                ? at + 1 < line.length() && token(line.codePointAt(at + 1))
                : token(c);
    }

    /** These adjoining characters make a date part of a larger identifier or address. */
    private static boolean token(final int c) {
        return Character.isLetterOrDigit(c) || "_./\\:@#%+=~-".indexOf(c) >= 0;
    }
}
