package org.fuin.porelo.planner.analysis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strict reader of JSON text, so the module reads its agents' results without a library: an
 * object is a {@link Map} in its members' order, an array a {@link List}, a string a {@link
 * String}, a number a {@link BigDecimal}, true and false a {@link Boolean} and null {@link #NULL}.
 * A member named twice, text after the value and nesting deeper than {@value #MOST_DEPTH} are
 * refused.
 */
final class Json {

    /** JSON's null, which a map or list cannot hold as Java's null. */
    static final Object NULL =
            new Object() {
                @Override
                public String toString() {
                    return "null";
                }
            };

    /** How many characters a number may have, so no exponent makes it huge. */
    static final int MOST_NUMBER = 24;

    /** How deep objects and arrays may nest. */
    static final int MOST_DEPTH = 32;

    private final String text;
    private int at;

    private Json(final String text) {
        this.text = text;
    }

    /**
     * Reads one JSON value that fills the whole text.
     *
     * @param text the text
     * @return the value
     * @throws IllegalArgumentException where the text is no JSON value, with where and why
     */
    static Object read(final String text) {
        final Json json = new Json(text);
        json.blank();
        final Object value = json.value(0);
        json.blank();
        if (json.at != text.length()) {
            throw json.fault("text follows the value");
        }
        return value;
    }

    private Object value(final int depth) {
        if (depth > MOST_DEPTH) {
            throw fault("nested deeper than " + MOST_DEPTH);
        }
        if (at >= text.length()) {
            throw fault("the text ends where a value was expected");
        }
        final char c = text.charAt(at);
        return switch (c) {
            case '{' -> object(depth);
            case '[' -> array(depth);
            case '"' -> string();
            case 't' -> word("true", Boolean.TRUE);
            case 'f' -> word("false", Boolean.FALSE);
            case 'n' -> word("null", NULL);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) {
                    yield number();
                }
                throw fault("no value starts with '" + c + "'");
            }
        };
    }

    private Map<String, Object> object(final int depth) {
        at++;
        final Map<String, Object> members = new LinkedHashMap<>();
        blank();
        if (take('}')) {
            return Collections.unmodifiableMap(members);
        }
        while (true) {
            blank();
            if (at >= text.length() || text.charAt(at) != '"') {
                throw fault("a member's name must be a string");
            }
            final String name = string();
            if (members.containsKey(name)) {
                throw fault("the member " + name + " is named twice");
            }
            blank();
            if (!take(':')) {
                throw fault("a ':' must follow the member's name");
            }
            blank();
            members.put(name, value(depth + 1));
            blank();
            if (take('}')) {
                return Collections.unmodifiableMap(members);
            }
            if (!take(',')) {
                throw fault("a ',' or '}' must follow a member");
            }
        }
    }

    private List<Object> array(final int depth) {
        at++;
        final List<Object> values = new ArrayList<>();
        blank();
        if (take(']')) {
            return Collections.unmodifiableList(values);
        }
        while (true) {
            blank();
            values.add(value(depth + 1));
            blank();
            if (take(']')) {
                return Collections.unmodifiableList(values);
            }
            if (!take(',')) {
                throw fault("a ',' or ']' must follow a value");
            }
        }
    }

    private String string() {
        at++;
        final StringBuilder out = new StringBuilder();
        while (true) {
            if (at >= text.length()) {
                throw fault("a string is not closed");
            }
            final char c = text.charAt(at++);
            if (c == '"') {
                return out.toString();
            }
            if (c < 0x20) {
                throw fault("a control character stands in a string unescaped");
            }
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (at >= text.length()) {
                throw fault("a string is not closed");
            }
            final char e = text.charAt(at++);
            switch (e) {
                case '"' -> out.append('"');
                case '\\' -> out.append('\\');
                case '/' -> out.append('/');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    if (at + 4 > text.length()) {
                        throw fault("a \\u escape needs four hex digits");
                    }
                    int code = 0;
                    for (int k = 0; k < 4; k++) {
                        final int digit = Character.digit(text.charAt(at + k), 16);
                        if (digit < 0 || text.charAt(at + k) > 'f') {
                            throw fault("a \\u escape needs four hex digits");
                        }
                        code = code * 16 + digit;
                    }
                    out.append((char) code);
                    at += 4;
                }
                default -> throw fault("\\" + e + " is no escape");
            }
        }
    }

    private BigDecimal number() {
        final int start = at;
        take('-');
        if (take('0')) {
            // A leading zero stands alone.
        } else if (!digits()) {
            throw fault("a number needs a digit");
        }
        if (take('.') && !digits()) {
            throw fault("a fraction needs a digit");
        }
        if (take('e') || take('E')) {
            if (!take('+')) {
                take('-');
            }
            if (!digits()) {
                throw fault("an exponent needs a digit");
            }
        }
        if (at - start > MOST_NUMBER) {
            throw fault("a number longer than " + MOST_NUMBER + " characters");
        }
        try {
            return new BigDecimal(text.substring(start, at));
        } catch (final NumberFormatException tooLarge) {
            throw fault("a number out of range");
        }
    }

    private boolean digits() {
        final int start = at;
        while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') {
            at++;
        }
        return at > start;
    }

    private Object word(final String word, final Object value) {
        if (!text.startsWith(word, at)) {
            throw fault("no value starts here");
        }
        at += word.length();
        return value;
    }

    private boolean take(final char c) {
        if (at < text.length() && text.charAt(at) == c) {
            at++;
            return true;
        }
        return false;
    }

    private void blank() {
        while (at < text.length()) {
            final char c = text.charAt(at);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return;
            }
            at++;
        }
    }

    private IllegalArgumentException fault(final String why) {
        return new IllegalArgumentException("not JSON at character " + at + ": " + why);
    }
}
