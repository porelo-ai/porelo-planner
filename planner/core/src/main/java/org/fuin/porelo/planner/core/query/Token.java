package org.fuin.porelo.planner.core.query;

import org.jspecify.annotations.Nullable;

/**
 * One token of a text.
 *
 * @param kind what kind it is
 * @param text the text as written; empty for the end
 * @param position where it starts, counted from one in code points
 * @param value the value of a string, integer or decimal; else null
 */
record Token(Kind kind, String text, int position, @Nullable Object value) {

    /** The kinds of token. */
    enum Kind {
        WORD,
        STRING,
        INTEGER,
        DECIMAL,
        SYMBOL,
        END
    }

    boolean isWord(final String keyword) {
        return kind == Kind.WORD && text.equalsIgnoreCase(keyword);
    }

    boolean isSymbol(final String symbol) {
        return kind == Kind.SYMBOL && text.equals(symbol);
    }

    /** Answers how a refusal names the token. */
    String found() {
        return kind == Kind.END ? "end of text" : text;
    }
}
