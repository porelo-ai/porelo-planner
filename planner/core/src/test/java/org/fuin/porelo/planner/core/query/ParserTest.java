package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.query.Condition.And;
import org.fuin.porelo.planner.core.query.Condition.Between;
import org.fuin.porelo.planner.core.query.Condition.Compare;
import org.fuin.porelo.planner.core.query.Condition.In;
import org.fuin.porelo.planner.core.query.Condition.IsNull;
import org.fuin.porelo.planner.core.query.Condition.Like;
import org.fuin.porelo.planner.core.query.Condition.Not;
import org.fuin.porelo.planner.core.query.Condition.Or;
import org.fuin.porelo.planner.core.query.Statement.Select;
import org.fuin.porelo.planner.core.query.Statement.ShowColumns;
import org.fuin.porelo.planner.core.query.Statement.ShowViews;
import org.junit.jupiter.api.Test;

/** The tokens are read into one statement of the language, each production once. */
class ParserTest {

    /** Writes a condition fully parenthesized, so a test sees how the parser grouped it. */
    static String shape(final Condition condition) {
        return switch (condition) {
            case And and -> "(" + shape(and.left()) + " AND " + shape(and.right()) + ")";
            case Or or -> "(" + shape(or.left()) + " OR " + shape(or.right()) + ")";
            case Not not -> "NOT " + shape(not.condition());
            case Compare compare ->
                    operand(compare.left()) + compare.op().symbol() + operand(compare.right());
            case In in ->
                    in.column().text()
                            + (in.negated() ? " NOT IN " : " IN ")
                            + in.values().stream().map(ParserTest::operand).toList();
            case Between between ->
                    between.column().text()
                            + (between.negated() ? " NOT BETWEEN " : " BETWEEN ")
                            + operand(between.low())
                            + ".."
                            + operand(between.high());
            case IsNull isNull ->
                    isNull.column().text() + (isNull.negated() ? " IS NOT NULL" : " IS NULL");
            case Like like ->
                    like.column().text()
                            + (like.negated() ? " NOT LIKE " : " LIKE ")
                            + operand(like.pattern());
        };
    }

    private static String operand(final Operand operand) {
        return switch (operand) {
            case Name name -> name.text();
            case Literal literal -> String.valueOf(literal.value());
        };
    }

    private static Select select(final String text) {
        return (Select) Parser.parse(text);
    }

    // The language's whole job: columns, one view, a condition and an order, read as written.
    @Test
    void aSelectHoldsItsColumnsViewConditionAndOrderKeys() {
        final Select select =
                select("SELECT id, state FROM issues WHERE size = 'M' ORDER BY id DESC, state");

        assertThat(select.columns()).extracting(Name::text).containsExactly("id", "state");
        assertThat(select.view().text()).isEqualTo("issues");
        assertThat(shape(select.where())).isEqualTo("size=M");
        assertThat(select.order())
                .extracting(key -> key.column().text(), Statement.Key::descending)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("id", true),
                        org.assertj.core.groups.Tuple.tuple("state", false));
    }

    // Keywords are case-insensitive, names are not: a changed case would read another column.
    @Test
    void keywordsIgnoreCaseAndNamesKeepIt() {
        final Select select = select("select Id from Issues where Size = 'm' order by Id asc");

        assertThat(select.columns().get(0).text()).isEqualTo("Id");
        assertThat(select.view().text()).isEqualTo("Issues");
        assertThat(shape(select.where())).isEqualTo("Size=m");
        assertThat(select.order().get(0).descending()).isFalse();
    }

    // Without a WHERE or an ORDER BY the statement keeps both empty, and one ";" may end it.
    @Test
    void whereAndOrderByAreOptionalAndOneTrailingSemicolonIsTaken() {
        final Select select = select("SELECT id FROM issues;");

        assertThat(select.where()).isNull();
        assertThat(select.order()).isEmpty();
    }

    // A wrong grouping would answer other rows than the ones asked for.
    @Test
    void notBindsTighterThanAndAndAndTighterThanOr() {
        assertThat(shape(select("SELECT a FROM v WHERE a = 1 OR b = 2 AND NOT c = 3").where()))
                .isEqualTo("(a=1 OR (b=2 AND NOT c=3))");
        assertThat(shape(select("SELECT a FROM v WHERE a = 1 AND b = 2 AND c = 3").where()))
                .isEqualTo("((a=1 AND b=2) AND c=3)");
    }

    // Parentheses must override the precedence, or an agent cannot say what it means.
    @Test
    void parenthesesGroupAndNotTakesAGroup() {
        assertThat(shape(select("SELECT a FROM v WHERE (a = 1 OR b = 2) AND c = 3").where()))
                .isEqualTo("((a=1 OR b=2) AND c=3)");
        assertThat(shape(select("SELECT a FROM v WHERE NOT (a = 1 OR b = 2)").where()))
                .isEqualTo("NOT (a=1 OR b=2)");
    }

    // The AND inside BETWEEN belongs to it; taking it for a conjunction would misread the text.
    @Test
    void betweenKeepsItsOwnAndAndTheConditionsAndFollows() {
        assertThat(shape(select("SELECT a FROM v WHERE a BETWEEN 1 AND 5 AND b = 2").where()))
                .isEqualTo("(a BETWEEN 1..5 AND b=2)");
        assertThat(shape(select("SELECT a FROM v WHERE a NOT BETWEEN 1 AND 5").where()))
                .isEqualTo("a NOT BETWEEN 1..5");
    }

    // Each predicate form must read as itself.
    @Test
    void everyPredicateFormIsRead() {
        assertThat(shape(select("SELECT a FROM v WHERE a <> 1").where())).isEqualTo("a<>1");
        assertThat(shape(select("SELECT a FROM v WHERE a != 1").where())).isEqualTo("a<>1");
        assertThat(shape(select("SELECT a FROM v WHERE a <= 1.5").where())).isEqualTo("a<=1.5");
        assertThat(shape(select("SELECT a FROM v WHERE a >= -1").where())).isEqualTo("a>=-1");
        assertThat(shape(select("SELECT a FROM v WHERE a IN ('x', 'y')").where()))
                .isEqualTo("a IN [x, y]");
        assertThat(shape(select("SELECT a FROM v WHERE a NOT IN (1, 2)").where()))
                .isEqualTo("a NOT IN [1, 2]");
        assertThat(shape(select("SELECT a FROM v WHERE a IS NULL").where())).isEqualTo("a IS NULL");
        assertThat(shape(select("SELECT a FROM v WHERE a IS NOT NULL").where()))
                .isEqualTo("a IS NOT NULL");
        assertThat(shape(select("SELECT a FROM v WHERE a LIKE 'x%'").where()))
                .isEqualTo("a LIKE x%");
        assertThat(shape(select("SELECT a FROM v WHERE a NOT LIKE '%x'").where()))
                .isEqualTo("a NOT LIKE %x");
        assertThat(shape(select("SELECT a FROM v WHERE a = TRUE").where())).isEqualTo("a=true");
        assertThat(shape(select("SELECT a FROM v WHERE a = b").where())).isEqualTo("a=b");
    }

    // A literal on the left is turned round, so every comparison has its column on the left.
    @Test
    void aLiteralOnTheLeftIsTurnedRound() {
        assertThat(shape(select("SELECT a FROM v WHERE 5 < a").where())).isEqualTo("a>5");
    }

    // A keyword followed by "(" without a space is the keyword, not a function call.
    @Test
    void aKeywordRightBeforeAParenthesisIsNotAFunctionCall() {
        assertThat(shape(select("SELECT a FROM v WHERE size IN('XS','S')").where()))
                .isEqualTo("size IN [XS, S]");
        assertThat(shape(select("SELECT a FROM v WHERE NOT(b = TRUE)").where()))
                .isEqualTo("NOT b=true");
        assertThat(shape(select("SELECT a FROM v WHERE(a = 'A')").where())).isEqualTo("a=A");
    }

    // The pattern '%' alone is a prefix with nothing after it and takes every text.
    @Test
    void aSinglePercentIsAValidLikePattern() {
        assertThat(shape(select("SELECT a FROM v WHERE a LIKE '%'").where())).isEqualTo("a LIKE %");
    }

    // The two SHOW forms answer from the catalog alone.
    @Test
    void showViewsAndShowColumnsAreRead() {
        assertThat(Parser.parse("show views")).isInstanceOf(ShowViews.class);
        final ShowColumns columns = (ShowColumns) Parser.parse("SHOW COLUMNS FROM issues;");
        assertThat(columns.view().text()).isEqualTo("issues");
        assertThat(List.of(columns.view().position())).containsExactly(19);
    }
}
