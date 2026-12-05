package org.fuin.porelo.planner.client;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads one JSON object whose members are strings, numbers, {@code true}, {@code false} or {@code
 * null}, as the planner writes its address file; strict, with no reflection, so the jar brings no
 * JSON library and needs no native metadata. A nested value, a repeated member or anything after
 * the object is refused.
 */
final class FlatJson {

    private final String text;

    private int at;

    private FlatJson(final String text) {
        this.text = text;
    }

    /**
     * Reads the object.
     *
     * @param text The text.
     * @return Its members in order: a {@link String}, a {@link BigInteger} for an integer, a {@link
     *     BigDecimal} for any other number, a {@link Boolean}, or {@link FlatJson#NULL}.
     * @throws IllegalArgumentException When the text is not one flat object.
     */
    static Map<String, Object> object(final String text) {
        final FlatJson json = new FlatJson(text);
        json.space();
        json.expect('{');
        final Map<String, Object> members = new LinkedHashMap<>();
        json.space();
        if (json.peek() == '}') {
            json.at++;
        } else {
            while (true) {
                json.space();
                final String name = json.string();
                json.space();
                json.expect(':');
                json.space();
                if (members.put(name, json.value()) != null) {
                    throw json.wrong("no member named twice");
                }
                json.space();
                final char next = json.next();
                if (next == '}') {
                    break;
                }
                if (next != ',') {
                    throw json.wrong("a comma or the object's end");
                }
            }
        }
        json.space();
        if (json.at != text.length()) {
            throw json.wrong("the end of the text");
        }
        return members;
    }

    /** The value of a member that is {@code null}. */
    static final Object NULL = new Object();

    private Object value() {
        final char first = peek();
        if (first == '"') {
            return string();
        }
        if (text.startsWith("true", at)) {
            at += 4;
            return Boolean.TRUE;
        }
        if (text.startsWith("false", at)) {
            at += 5;
            return Boolean.FALSE;
        }
        if (text.startsWith("null", at)) {
            at += 4;
            return NULL;
        }
        if (first == '-' || first >= '0' && first <= '9') {
            return number();
        }
        throw wrong("a string, a number, true, false or null");
    }

    private Object number() {
        final int start = at;
        if (peek() == '-') {
            at++;
        }
        if (peek() == '0') {
            at++;
        } else {
            digits();
        }
        boolean whole = true;
        if (peek() == '.') {
            at++;
            digits();
            whole = false;
        }
        if (peek() == 'e' || peek() == 'E') {
            at++;
            if (peek() == '+' || peek() == '-') {
                at++;
            }
            digits();
            whole = false;
        }
        final String number = text.substring(start, at);
        return whole ? new BigInteger(number) : new BigDecimal(number);
    }

    private void digits() {
        final int start = at;
        while (peek() >= '0' && peek() <= '9') {
            at++;
        }
        if (at == start) {
            throw wrong("a digit");
        }
    }

    private String string() {
        expect('"');
        final StringBuilder read = new StringBuilder();
        while (true) {
            final char c = next();
            if (c == '"') {
                return read.toString();
            }
            if (c < 0x20) {
                throw wrong("no control character in a string");
            }
            if (c != '\\') {
                read.append(c);
                continue;
            }
            final char escaped = next();
            switch (escaped) {
                case '"', '\\', '/' -> read.append(escaped);
                case 'b' -> read.append('\b');
                case 'f' -> read.append('\f');
                case 'n' -> read.append('\n');
                case 'r' -> read.append('\r');
                case 't' -> read.append('\t');
                case 'u' -> {
                    int unit = 0;
                    for (int digit = 0; digit < 4; digit++) {
                        unit = unit << 4 | hex(next());
                    }
                    read.append((char) unit);
                }
                default -> throw wrong("an escape");
            }
        }
    }

    /** The value of one hex digit, ASCII only, as JSON allows it. */
    private int hex(final char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        at--;
        throw wrong("a hex digit");
    }

    private void space() {
        while (at < text.length()
                && (text.charAt(at) == ' '
                        || text.charAt(at) == '\t'
                        || text.charAt(at) == '\n'
                        || text.charAt(at) == '\r')) {
            at++;
        }
    }

    private char peek() {
        return at < text.length() ? text.charAt(at) : '\0';
    }

    private char next() {
        if (at >= text.length()) {
            throw wrong("more text");
        }
        return text.charAt(at++);
    }

    private void expect(final char expected) {
        if (next() != expected) {
            at--;
            throw wrong("'" + expected + "'");
        }
    }

    /** Names the place, never the text found there, which may be the token. */
    private IllegalArgumentException wrong(final String expected) {
        return new IllegalArgumentException("expected " + expected + " at character " + at);
    }
}
