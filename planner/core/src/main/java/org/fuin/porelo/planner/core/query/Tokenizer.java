package org.fuin.porelo.planner.core.query;

import java.util.ArrayList;
import java.util.List;

/** Cuts a text into tokens, counting positions from one in code points. */
final class Tokenizer {

    static final int MOST_CHARACTERS = 4000;
    private static final int MOST_NAME = 64;

    private Tokenizer() {}

    static List<Token> tokens(final String text) {
        final int[] chars = text.codePoints().toArray();
        if (chars.length > MOST_CHARACTERS) {
            throw QueryRefusal.tooLong(chars.length, MOST_CHARACTERS);
        }
        final List<Token> tokens = new ArrayList<>();
        int at = 0;
        while (at < chars.length) {
            final int c = chars[at];
            if (Character.isWhitespace(c)) {
                at++;
            } else if (isLetter(c)) {
                int end = at;
                while (end < chars.length && (isLetter(chars[end]) || isDigit(chars[end]))) {
                    end++;
                }
                if (end - at > MOST_NAME) {
                    throw QueryRefusal.bound(
                            at + 1,
                            "more than 64 characters in a name are not taken",
                            slice(chars, at, end));
                }
                tokens.add(new Token(Token.Kind.WORD, slice(chars, at, end), at + 1, null));
                at = end;
            } else if (isDigit(c) || c == '-' && at + 1 < chars.length && isDigit(chars[at + 1])) {
                at = number(chars, at, tokens);
            } else if (c == '\'') {
                at = string(chars, at, tokens);
            } else {
                at = symbol(chars, at, tokens);
            }
        }
        tokens.add(new Token(Token.Kind.END, "", chars.length + 1, null));
        return tokens;
    }

    private static int number(final int[] chars, final int start, final List<Token> tokens) {
        int end = start + 1;
        while (end < chars.length && isDigit(chars[end])) {
            end++;
        }
        boolean decimal = false;
        if (end + 1 < chars.length && chars[end] == '.' && isDigit(chars[end + 1])) {
            decimal = true;
            end++;
            while (end < chars.length && isDigit(chars[end])) {
                end++;
            }
        }
        final String written = slice(chars, start, end);
        if (decimal) {
            final double value = Double.parseDouble(written);
            if (Double.isInfinite(value)) {
                throw QueryRefusal.syntax(
                        start + 1, List.of("a decimal number of a finite size"), written);
            }
            tokens.add(new Token(Token.Kind.DECIMAL, written, start + 1, value));
        } else {
            try {
                tokens.add(
                        new Token(Token.Kind.INTEGER, written, start + 1, Long.parseLong(written)));
            } catch (final NumberFormatException e) {
                throw QueryRefusal.syntax(start + 1, List.of("an integer of 64 bits"), written);
            }
        }
        return end;
    }

    private static int string(final int[] chars, final int start, final List<Token> tokens) {
        final StringBuilder value = new StringBuilder();
        int at = start + 1;
        while (at < chars.length) {
            if (chars[at] == '\'') {
                if (at + 1 < chars.length && chars[at + 1] == '\'') {
                    value.append('\'');
                    at += 2;
                } else {
                    tokens.add(
                            new Token(
                                    Token.Kind.STRING,
                                    slice(chars, start, at + 1),
                                    start + 1,
                                    value.toString()));
                    return at + 1;
                }
            } else {
                value.appendCodePoint(chars[at]);
                at++;
            }
        }
        throw QueryRefusal.syntax(start + 1, List.of("a closing quote"), "end of text");
    }

    private static int symbol(final int[] chars, final int at, final List<Token> tokens) {
        final int c = chars[at];
        final int next = at + 1 < chars.length ? chars[at + 1] : -1;
        final String text;
        if (c == '<' && (next == '=' || next == '>')) {
            text = slice(chars, at, at + 2);
        } else if ((c == '>' || c == '!') && next == '=') {
            text = slice(chars, at, at + 2);
        } else if ("()=,;*.<>".indexOf(c) >= 0) {
            text = slice(chars, at, at + 1);
        } else {
            throw QueryRefusal.syntax(
                    at + 1, List.of("a token of the language"), slice(chars, at, at + 1));
        }
        tokens.add(new Token(Token.Kind.SYMBOL, text, at + 1, null));
        return at + text.length();
    }

    private static boolean isLetter(final int c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
    }

    private static boolean isDigit(final int c) {
        return c >= '0' && c <= '9';
    }

    private static String slice(final int[] chars, final int from, final int to) {
        return new String(chars, from, to - from);
    }
}
