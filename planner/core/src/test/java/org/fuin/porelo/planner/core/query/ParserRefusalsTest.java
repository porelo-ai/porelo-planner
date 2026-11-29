package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Every text outside the language is refused with the position and what was expected there. */
class ParserRefusalsTest {

    private static QueryRefusal refused(final String text) {
        return catchThrowableOfType(QueryRefusal.class, () -> Parser.parse(text));
    }

    private static void assertSyntax(
            final String text, final int position, final String found, final String detail) {
        final QueryRefusal refusal = refused(text);
        assertThat(refusal).as(text).isNotNull();
        assertThat(refusal.name()).isEqualTo("QuerySyntax");
        assertThat(refusal.parameters())
                .containsEntry("position", position)
                .containsEntry("found", found);
        assertThat(refusal.getMessage()).isEqualTo(detail);
    }

    // A text that ends early must say what it lacks and where.
    @Test
    void aMissingViewNameAtTheEndIsRefusedAtTheEndOfTheText() {
        assertSyntax(
                "SELECT id FROM",
                15,
                "end of text",
                "Syntax error at position 15: expected a view name, found end of text.");
    }

    // A comma at the end of the columns must not be taken for a column.
    @Test
    void aCommaAtTheEndOfTheColumnsIsRefusedWhereTheNextColumnShouldStand() {
        assertSyntax(
                "SELECT id, FROM v",
                12,
                "FROM",
                "Syntax error at position 12: expected a column name, found FROM.");
    }

    // Without FROM there is no view to read.
    @Test
    void aMissingFromIsRefused() {
        final QueryRefusal refusal = refused("SELECT id v");

        assertThat(refusal.parameters()).containsEntry("position", 11);
        assertThat(refusal.getMessage()).contains("expected ',' or FROM, found v");
    }

    // An unclosed parenthesis must be refused where the text ends.
    @Test
    void anUnclosedParenthesisIsRefusedAtTheEndOfTheText() {
        final String text = "SELECT id FROM v WHERE (a = 1";

        assertSyntax(
                text,
                text.length() + 1,
                "end of text",
                "Syntax error at position "
                        + (text.length() + 1)
                        + ": expected ')', found end of text.");
    }

    // NULL is not a value; answering "= NULL" as unknown would hide the mistake.
    @Test
    void equalsNullAndNullInAListAreRefusedWithTheRightForm() {
        for (final String text :
                List.of(
                        "SELECT a FROM v WHERE a = NULL",
                        "SELECT a FROM v WHERE a <> NULL",
                        "SELECT a FROM v WHERE a IN (1, NULL)")) {
            final QueryRefusal refusal = refused(text);
            assertThat(refusal.parameters())
                    .as(text)
                    .containsEntry("position", text.indexOf("NULL") + 1)
                    .containsEntry("found", "NULL");
            assertThat(refusal.getMessage()).contains("expected IS [NOT] NULL, found NULL");
        }
    }

    // A comparison with no column cannot be about the view.
    @Test
    void aLiteralAgainstALiteralIsRefused() {
        final String text = "SELECT a FROM v WHERE 1 = 1";

        assertSyntax(
                text,
                text.indexOf('1') + 1,
                "1",
                "Syntax error at position "
                        + (text.indexOf('1') + 1)
                        + ": expected a column name, found 1.");
    }

    // A pattern that is not a prefix or a suffix could backtrack.
    @Test
    void aLikePatternWithAPercentInsideOrNoneIsRefused() {
        for (final String pattern : List.of("'%a%b'", "'a%b'", "'abc'", "'%a%'", "'a%%'")) {
            final String text = "SELECT a FROM v WHERE a LIKE " + pattern;
            final QueryRefusal refusal = refused(text);
            assertThat(refusal.parameters())
                    .as(text)
                    .containsEntry("position", text.indexOf('\'') + 1);
            assertThat(refusal.getMessage())
                    .contains("expected a pattern with one % only at its start or its end");
        }
    }

    // A pattern is a string; a number there is a mistake.
    @Test
    void likeWithoutAStringIsRefused() {
        assertThat(refused("SELECT a FROM v WHERE a LIKE 5").getMessage())
                .contains("expected a string, found 5");
    }

    // Only one statement is taken: a second one is a second question, not a continuation.
    @Test
    void aSecondStatementIsRefusedAtItsFirstWord() {
        final String text = "SELECT id FROM v; SELECT id FROM v";

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters())
                .containsEntry("position", 19)
                .containsEntry("found", "SELECT");
        assertThat(refusal.getMessage())
                .isEqualTo(
                        "Syntax error at position 19: a second SELECT, a subquery or a second statement"
                                + " is not part of the language.");
    }

    // A subquery is a join in disguise; it must be refused wherever it stands, by name.
    @Test
    void aSubqueryIsRefusedAtItsSelectWhereverItStands() {
        for (final String text :
                List.of(
                        "SELECT id FROM (SELECT id FROM issues)",
                        "SELECT id FROM v WHERE a IN (SELECT id FROM w)",
                        "SELECT id FROM v WHERE a = (SELECT 1)")) {
            final QueryRefusal refusal = refused(text);
            assertThat(refusal).as(text).isNotNull();
            assertThat(refusal.parameters()).containsEntry("position", text.indexOf("(SELECT") + 2);
            assertThat(refusal.getMessage()).contains("a subquery");
        }
        assertThat(refused("SELECT id FROM v WHERE EXISTS (SELECT id FROM w)").getMessage())
                .isEqualTo("Syntax error at position 24: EXISTS is not part of the language.");
    }

    // A comma join has no JOIN keyword and must still be named as a join.
    @Test
    void aCommaJoinIsRefusedAtItsComma() {
        final String text = "SELECT id FROM issues, stories";

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters()).containsEntry("position", text.indexOf(',') + 1);
        assertThat(refusal.getMessage()).contains("a join is not part of the language");
    }

    // An empty list of values says nothing; it is refused where the first value should stand.
    @Test
    void anEmptyInListIsRefusedAtTheClosingParenthesis() {
        final String text = "SELECT id FROM v WHERE a IN ()";

        assertSyntax(
                text,
                text.indexOf(')') + 1,
                ")",
                "Syntax error at position "
                        + (text.indexOf(')') + 1)
                        + ": expected a value, found ).");
    }

    // A NOT chain recurses like a parenthesis, so it is bounded like one.
    @Test
    void moreThanThirtyTwoNotsInARowAreRefusedAtTheThirtyThird() {
        final String text = "SELECT a FROM v WHERE " + "NOT ".repeat(33) + "a = 1";

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters()).containsEntry("position", 23 + 32 * 4);
        assertThat(refusal.getMessage()).contains("more than 32 levels of parentheses or NOT");
        assertThat(Parser.parse("SELECT a FROM v WHERE " + "NOT ".repeat(32) + "a = 1"))
                .isInstanceOf(Statement.Select.class);
    }

    // A refusal must not echo a whole 4,000-character literal into the answer.
    @Test
    void theFoundPartOfARefusalIsCappedAtTwoHundredCharacters() {
        final String text = "SELECT a FROM v WHERE a LIKE '" + "x".repeat(300) + "'";

        final QueryRefusal refusal = refused(text);

        assertThat((String) refusal.parameters().get("found")).hasSize(200);
        assertThat(refusal.getMessage()).hasSizeLessThan(400);
    }

    // A name beyond 64 characters can be no column or view; it is refused at its start.
    @Test
    void aNameOfMoreThanSixtyFourCharactersIsRefused() {
        final QueryRefusal refusal = refused("SELECT " + "a".repeat(65) + " FROM v");

        assertThat(refusal.parameters()).containsEntry("position", 8);
        assertThat(refusal.getMessage()).contains("more than 64 characters in a name");
    }

    // A function is not part of the language, and the refusal says so at the name.
    @Test
    void aFunctionCallIsRefusedAtItsName() {
        for (final String[] pair :
                List.of(
                        new String[] {"SELECT count(id) FROM v", "count"},
                        new String[] {"SELECT id FROM v WHERE lower(a) = 'x'", "lower"},
                        new String[] {"SELECT id FROM v ORDER BY abs(a)", "abs"})) {
            final String text = pair[0];
            final int position = text.indexOf(pair[1]) + 1;
            final QueryRefusal refusal = refused(text);
            assertThat(refusal.name()).as(text).isEqualTo("QuerySyntax");
            assertThat(refusal.parameters()).containsEntry("position", position);
            assertThat(refusal.getMessage())
                    .isEqualTo(
                            "Syntax error at position "
                                    + position
                                    + ": functions are not part of the language.");
        }
    }

    // What SQL has and the language lacks must be named as outside the language, not as a typo.
    @Test
    void everyReservedWordIsRefusedByNameAfterTheView() {
        final List<String> words =
                List.of(
                        "JOIN",
                        "INNER",
                        "LEFT",
                        "RIGHT",
                        "OUTER",
                        "CROSS",
                        "UNION",
                        "INTERSECT",
                        "EXCEPT",
                        "GROUP",
                        "HAVING",
                        "LIMIT",
                        "OFFSET",
                        "INSERT",
                        "UPDATE",
                        "DELETE",
                        "DROP",
                        "CREATE",
                        "ALTER",
                        "TRUNCATE",
                        "MERGE",
                        "GRANT",
                        "CALL",
                        "WITH",
                        "AS");
        for (final String word : words) {
            final String text = "SELECT id FROM v " + word.toLowerCase() + " w";
            assertSyntax(
                    text,
                    18,
                    word.toLowerCase(),
                    "Syntax error at position 18: " + word + " is not part of the language.");
        }
    }

    // DISTINCT and AS stand in other places than after the view; they are refused there too.
    @Test
    void reservedWordsAreRefusedWhereAColumnOrAStatementShouldStand() {
        assertThat(refused("SELECT DISTINCT id FROM v").getMessage())
                .isEqualTo("Syntax error at position 8: DISTINCT is not part of the language.");
        assertThat(refused("SELECT id AS x FROM v").getMessage())
                .isEqualTo("Syntax error at position 11: AS is not part of the language.");
        assertThat(refused("DROP views").getMessage())
                .isEqualTo("Syntax error at position 1: DROP is not part of the language.");
        assertThat(refused("SELECT * FROM v").getMessage())
                .isEqualTo("Syntax error at position 8: expected a column name, found *.");
    }

    // A column named twice has no second place in a row.
    @Test
    void aColumnNamedTwiceInSelectOrOrderByIsRefusedAtTheRepeat() {
        assertSyntax(
                "SELECT id, id FROM v",
                12,
                "id",
                "Syntax error at position 12: expected a column not named before, found id.");
        assertSyntax(
                "SELECT id FROM v ORDER BY id, id",
                31,
                "id",
                "Syntax error at position 31: expected a column not named before, found id.");
    }

    // A deep nesting must be stopped before it can exhaust the stack.
    @Test
    void parenthesesNestedMoreThanThirtyTwoDeepAreRefusedAtTheThirtyThird() {
        final String ok = "SELECT a FROM v WHERE " + "(".repeat(32) + "a = 1" + ")".repeat(32);
        assertThat(Parser.parse(ok)).isInstanceOf(Statement.Select.class);
        final String text = "SELECT a FROM v WHERE " + "(".repeat(33) + "a = 1" + ")".repeat(33);

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters()).containsEntry("position", 22 + 33);
        assertThat(refusal.getMessage())
                .isEqualTo(
                        "Syntax error at position 55: more than 32 levels of parentheses or NOT are not taken.");
    }

    // The work of a text is bounded by its predicates, so their number is bounded first.
    @Test
    void moreThanTwoHundredPredicatesAreRefusedAtTheFirstOneBeyond() {
        final String where =
                IntStream.range(0, 201).mapToObj(i -> "a = 1").collect(Collectors.joining(" AND "));
        final String text = "SELECT a FROM v WHERE " + where;

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters()).containsEntry("position", 23 + 200 * 10);
        assertThat(refusal.getMessage()).contains("more than 200 predicates are not taken");
        final String fine =
                "SELECT a FROM v WHERE "
                        + IntStream.range(0, 200)
                                .mapToObj(i -> "a = 1")
                                .collect(Collectors.joining(" AND "));
        assertThat(Parser.parse(fine)).isInstanceOf(Statement.Select.class);
    }

    // One IN list must not be an unbounded list of values.
    @Test
    void moreThanTwoHundredValuesInOneInAreRefusedAtTheOneBeyond() {
        final String values =
                IntStream.range(0, 201).mapToObj(i -> "1").collect(Collectors.joining(", "));
        final String text = "SELECT a FROM v WHERE a IN (" + values + ")";

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.parameters()).containsEntry("position", 29 + 200 * 3);
        assertThat(refusal.getMessage()).contains("more than 200 values in one IN are not taken");
    }

    // The text's refusal for a bound text is one of length, whatever stands in it.
    @Test
    void aTooLongTextIsRefusedBeforeItIsParsed() {
        assertThat(refused("SELECT " + " ".repeat(4000)).name()).isEqualTo("QueryTooLong");
    }
}
