package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.core.query.Fixtures.first;

import java.util.List;
import org.junit.jupiter.api.Test;

/** A condition keeps a row only when it is TRUE; a missing value makes a comparison UNKNOWN. */
class EvaluatorTest {

    private static List<Object> ids(final String where) {
        return first("SELECT id FROM issues WHERE " + where);
    }

    // A row whose value is missing must not be answered by a comparison either way.
    @Test
    void aComparisonWithANullCellIsUnknownAndKeptOut() {
        assertThat(ids("priority = 'High'")).containsExactly("A1", "A2", "B2");
        assertThat(ids("priority <> 'High'")).containsExactly("A3");
        assertThat(ids("NOT priority = 'High'")).containsExactly("A3");
        assertThat(ids("priority != 'High'")).containsExactly("A3");
    }

    // FALSE AND UNKNOWN is FALSE, so its NOT is TRUE: a wrong table drops A3 here.
    @Test
    void andOrAndNotFollowKleeneOverRows() {
        assertThat(ids("priority = 'High' OR size = 'L'")).containsExactly("A1", "A2", "B1", "B2");
        assertThat(ids("NOT (priority = 'High' AND size = 'L')"))
                .containsExactly("A1", "A2", "A3", "B2");
    }

    @Test
    void inAndNotInKeepOutANullCellBothWays() {
        assertThat(ids("size IN ('XS', 'M')")).containsExactly("A1", "A2");
        assertThat(ids("size NOT IN ('XS', 'M')")).containsExactly("B1", "B2");
    }

    @Test
    void betweenTakesBothBoundsAndKeepsOutANullCellBothWays() {
        assertThat(ids("minutes BETWEEN 5.5 AND 10")).containsExactly("A1", "A2");
        assertThat(ids("minutes NOT BETWEEN 5.5 AND 10")).containsExactly("B1", "B2");
    }

    // IS [NOT] NULL is the one test that is never unknown.
    @Test
    void isNullAndIsNotNullAreNeverUnknown() {
        assertThat(ids("size IS NULL")).containsExactly("A3", "C1");
        assertThat(ids("size IS NOT NULL")).containsExactly("A1", "A2", "B1", "B2");
        assertThat(ids("NOT size IS NULL")).containsExactly("A1", "A2", "B1", "B2");
        assertThat(ids("labels IS NOT NULL")).hasSize(6);
    }

    @Test
    void likeMatchesPrefixAndSuffixCaseSensitivelyAndKeepsOutANullCell() {
        assertThat(ids("state LIKE 'Back%'")).containsExactly("A2", "A3", "C1");
        assertThat(ids("state LIKE '%ed'")).containsExactly("B2");
        assertThat(ids("state LIKE 'back%'")).isEmpty();
        assertThat(ids("state LIKE '%'")).hasSize(6);
        assertThat(ids("priority NOT LIKE 'H%'")).containsExactly("A3");
        assertThat(ids("priority LIKE '%'")).containsExactly("A1", "A2", "A3", "B2");
    }

    // The underscore is a plain character, not a one-character wildcard.
    @Test
    void anUnderscoreInALikePatternIsAPlainCharacter() {
        assertThat(ids("state LIKE 'Backlo_%'")).isEmpty();
    }

    @Test
    void integersAndDecimalsCompareAsNumbers() {
        assertThat(ids("count > 1.5")).containsExactly("A2", "B1", "B2");
        assertThat(ids("minutes > 5")).containsExactly("A1", "A2", "B1");
        assertThat(ids("minutes >= count")).containsExactly("A1", "A2", "B1");
        assertThat(ids("count = 2.0")).containsExactly("A2");
    }

    // A long beyond 2^53 must not be rounded when compared with a decimal.
    @Test
    void aLongBeyondTwoToTheFiftyThirdIsComparedExactly() {
        final Catalog catalog =
                Fixtures.catalog(
                        Fixtures.only(
                                Fixtures.row(
                                        "big",
                                        "x",
                                        null,
                                        null,
                                        null,
                                        9007199254740993L,
                                        false,
                                        List.of(),
                                        null)));

        assertThat(
                        Query.answer(
                                        "SELECT id FROM issues WHERE count > 9007199254740992.0",
                                        catalog)
                                .rows())
                .hasSize(1);
        assertThat(
                        Query.answer(
                                        "SELECT id FROM issues WHERE count = 9007199254740992.0",
                                        catalog)
                                .rows())
                .isEmpty();
    }

    @Test
    void columnAgainstColumnKeepsOutARowWhereEitherIsNull() {
        assertThat(ids("size <> priority")).containsExactly("A1", "A2", "B2");
        assertThat(ids("size = priority")).isEmpty();
        assertThat(ids("NOT size = priority")).containsExactly("A1", "A2", "B2");
    }

    @Test
    void stringsOrderByTheirCharacters() {
        assertThat(ids("id >= 'B'")).containsExactly("B1", "B2", "C1");
        assertThat(ids("id BETWEEN 'A2' AND 'A3'")).containsExactly("A2", "A3");
    }

    // A time is an instant; its offset must not change which row it matches.
    @Test
    void timeComparesAsAnInstantAndTakesOffsetsInListsAndRanges() {
        assertThat(ids("since > '2026-10-15T00:00:00Z'")).containsExactly("A1", "A3");
        assertThat(ids("since BETWEEN '2026-10-01T00:00:00Z' AND '2026-11-01T10:00:00Z'"))
                .containsExactly("A1", "B1");
        assertThat(ids("since = '2026-11-01T11:00:00+01:00'")).containsExactly("A1");
        assertThat(ids("since IN ('2026-11-02T00:00:00Z')")).containsExactly("A3");
        assertThat(ids("since NOT IN ('2026-11-02T00:00:00Z')")).containsExactly("A1", "B1");
    }

    @Test
    void booleansTakeEqualityInAndNot() {
        assertThat(ids("atWork = TRUE")).containsExactly("A1", "B1");
        assertThat(ids("atWork <> TRUE")).containsExactly("A2", "A3", "B2", "C1");
        assertThat(ids("atWork != TRUE")).containsExactly("A2", "A3", "B2", "C1");
        assertThat(ids("atWork IN (TRUE)")).containsExactly("A1", "B1");
        assertThat(ids("atWork NOT IN (TRUE)")).containsExactly("A2", "A3", "B2", "C1");
        assertThat(ids("atWork IS NOT NULL")).hasSize(6);
    }

    @Test
    void aLiteralOnTheLeftComparesLikeOnTheRight() {
        assertThat(ids("2 < count")).containsExactly("B1", "B2");
    }
}
