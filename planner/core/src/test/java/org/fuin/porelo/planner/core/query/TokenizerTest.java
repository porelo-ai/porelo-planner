package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The text is cut into tokens with the position each one starts at. */
class TokenizerTest {

    // A wrong position sends an agent to the wrong place in its own text.
    @Test
    void everyTokenKnowsItsKindItsTextAndItsOnebasedPosition() {
        final List<Token> tokens = Tokenizer.tokens("SELECT id, 'a''b' FROM v WHERE x >= -5.5");

        assertThat(tokens)
                .extracting(Token::kind, Token::text, Token::position)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "SELECT", 1),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "id", 8),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.SYMBOL, ",", 10),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.STRING, "'a''b'", 12),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "FROM", 19),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "v", 24),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "WHERE", 26),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.WORD, "x", 32),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.SYMBOL, ">=", 34),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.DECIMAL, "-5.5", 37),
                        org.assertj.core.groups.Tuple.tuple(Token.Kind.END, "", 41));
    }

    // A doubled quote in a string must be one quote, or a value with an apostrophe cannot be asked.
    @Test
    void aDoubledQuoteInAStringIsOneQuoteInItsValue() {
        final List<Token> tokens = Tokenizer.tokens("'a''b'");

        assertThat(tokens.get(0).value()).isEqualTo("a'b");
    }

    // A number that does not fit would otherwise wrap and match the wrong rows.
    @Test
    void integersAreNumbersOfTheirSignAndAreRefusedBeyondSixtyFourBits() {
        assertThat(Tokenizer.tokens("-12").get(0).value()).isEqualTo(-12L);
        assertThat(Tokenizer.tokens("7").get(0).kind()).isEqualTo(Token.Kind.INTEGER);
        assertThat(Tokenizer.tokens("1.25").get(0).value()).isEqualTo(1.25);
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class, () -> Tokenizer.tokens("99999999999999999999"));
        assertThat(refusal.name()).isEqualTo("QuerySyntax");
        assertThat(refusal.parameters()).containsEntry("position", 1);
    }

    // A decimal beyond what a double holds is infinite and would compare as no number at all.
    @Test
    void aDecimalThatOverflowsToInfinityIsRefusedAtItsPosition() {
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class,
                        () -> Tokenizer.tokens("x = " + "9".repeat(310) + ".0"));

        assertThat(refusal.name()).isEqualTo("QuerySyntax");
        assertThat(refusal.parameters()).containsEntry("position", 5);
    }

    // Positions count characters of the text as written, not UTF-16 units.
    @Test
    void anUnknownCharacterIsRefusedAtItsPositionCountedInCodePoints() {
        final QueryRefusal refusal =
                catchThrowableOfType(QueryRefusal.class, () -> Tokenizer.tokens("'😀' #"));

        assertThat(refusal.name()).isEqualTo("QuerySyntax");
        assertThat(refusal.parameters()).containsEntry("position", 5).containsEntry("found", "#");
    }

    // An open string would swallow the rest of the text; the refusal must point at its quote.
    @Test
    void anUnclosedStringIsRefusedAtItsOpeningQuote() {
        final String text = "a = 'abc";

        final QueryRefusal refusal =
                catchThrowableOfType(QueryRefusal.class, () -> Tokenizer.tokens(text));

        assertThat(refusal.parameters()).containsEntry("position", text.indexOf('\'') + 1);
        assertThat(refusal.getMessage()).contains("expected a closing quote");
    }

    // A long text must be turned away before any work is done on it.
    @Test
    void aTextOfMoreThanFourThousandCharactersIsTooLongBeforeAnyToken() {
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class, () -> Tokenizer.tokens("a".repeat(4001) + " #"));

        assertThat(refusal.name()).isEqualTo("QueryTooLong");
        assertThat(refusal.parameters())
                .containsEntry("characters", 4003)
                .containsEntry("most", 4000);
        assertThat(refusal.getMessage())
                .isEqualTo("The text has 4003 characters; at most 4000 are taken.");
        assertThat(Tokenizer.tokens(" ".repeat(4000))).hasSize(1);
    }
}
