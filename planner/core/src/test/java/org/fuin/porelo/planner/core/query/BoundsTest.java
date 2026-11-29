package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What a text can cost is bounded by its size and the view's, counted, never timed. */
class BoundsTest {

    private static List<@Nullable Object[]> thousands() {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            rows.add(
                    Fixtures.row(
                            "I" + i, "Backlog", "High", "M", 1.0 * i, (long) i, false, List.of(),
                            null));
        }
        return rows;
    }

    // A view over something costly must be built once, and only when the text reads it.
    @Test
    void theRowsAreBuiltOncePerQueryAndOnlyForASelectThatPassedTheChecks() {
        final AtomicInteger built = new AtomicInteger();
        final Catalog catalog =
                Fixtures.catalog(
                        () -> {
                            built.incrementAndGet();
                            return Fixtures.issueRows();
                        });

        Query.answer("SELECT id FROM issues WHERE size = 'M' ORDER BY id", catalog);
        assertThat(built).hasValue(1);

        Query.answer("SHOW VIEWS", catalog);
        Query.answer("SHOW COLUMNS FROM issues", catalog);
        for (final String refused :
                List.of(
                        "SELECT id FROM",
                        "SELECT id FROM nosuch",
                        "SELECT nosuch FROM issues",
                        "SELECT id FROM issues WHERE size = 5")) {
            try {
                Query.answer(refused, catalog);
            } catch (final QueryRefusal expected) {
                continue;
            }
            throw new AssertionError("expected a refusal: " + refused);
        }
        assertThat(built).hasValue(1);
    }

    // The work is rows times predicates at most: each row is tested once against each predicate.
    @Test
    void tenPredicatesOverTwoThousandRowsTestAtMostTwentyThousandTimes() {
        final String where =
                IntStream.range(0, 10)
                        .mapToObj(i -> "count >= " + i)
                        .collect(Collectors.joining(" AND "));
        final Counter counter = new Counter();

        final Answer answer = run("SELECT id FROM issues WHERE " + where, thousands(), counter);

        assertThat(answer.total()).isEqualTo(1991);
        assertThat(counter.tests()).isLessThanOrEqualTo(2000L * 10);
    }

    // The largest allowed text must finish; it is asserted by count, never by time.
    @Test
    void twoHundredPredicatesOverTwoThousandRowsTestAtMostFourHundredThousandTimes() {
        final String where =
                IntStream.range(0, 200)
                        .mapToObj(i -> "count >= " + (i % 5))
                        .collect(Collectors.joining(" OR "));
        final Counter counter = new Counter();

        final Answer answer = run("SELECT id FROM issues WHERE " + where, thousands(), counter);

        assertThat(answer.total()).isEqualTo(2000);
        assertThat(counter.tests()).isLessThanOrEqualTo(2000L * 200);
    }

    // Harm: comparing the smallest decimals by their exact expansion costs hundreds of digits a
    // comparison; ten of them in an IN over twenty thousand rows must be a lookup, not a scan.
    @Test
    void anInOfTenTinyDecimalsOverTwentyThousandRowsIsALookup() {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 20000; i++) {
            rows.add(
                    Fixtures.row(
                            "I" + i,
                            "Backlog",
                            "High",
                            "M",
                            Double.MIN_VALUE * (i + 1),
                            (long) i,
                            false,
                            List.of(),
                            null));
        }
        final String literals =
                IntStream.range(0, 10)
                        .mapToObj(i -> "0." + "0".repeat(321) + "2" + i)
                        .collect(Collectors.joining(", "));
        final long start = System.nanoTime();

        final Answer answer =
                run(
                        "SELECT id FROM issues WHERE minutes IN (" + literals + ")",
                        rows,
                        new Counter());
        final long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(answer.total()).isGreaterThanOrEqualTo(0);
        assertThat(millis).as("took " + millis + " ms").isLessThan(300);
    }

    // The comparison of two decimals reads -0.0 and 0.0 as equal and keeps the order of the rest.
    @Test
    void twoDecimalsCompareAsNumbersWithNegativeZeroEqualToZero() {
        assertThat(Values.compare(-0.0, 0.0)).isZero();
        assertThat(Values.compare(1.5, 2.5)).isNegative();
        assertThat(Values.compare(Double.MIN_VALUE, 0.0)).isPositive();
        assertThat(Values.compare(2L, 2.0)).isZero();
    }

    private static Answer run(
            final String text, final List<@Nullable Object[]> rows, final Counter counter) {
        final Statement.Select select = (Statement.Select) Parser.parse(text);
        final Plan plan = Binder.bind(select, Fixtures.catalog(rows), counter);
        return Evaluator.run(plan, rows);
    }
}
