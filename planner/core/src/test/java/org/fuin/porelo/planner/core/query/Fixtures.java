package org.fuin.porelo.planner.core.query;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Hand-made views over plain rows, so the language is tested with no model beside it. */
final class Fixtures {

    static final List<Column> ISSUE_COLUMNS =
            List.of(
                    new Column("id", Type.STRING, false, "The issue's id.", true),
                    new Column("state", Type.STRING, false, "Where the issue stands."),
                    new Column("priority", Type.STRING, true, "How soon."),
                    new Column("size", Type.STRING, true, "How big."),
                    new Column("minutes", Type.DECIMAL, true, "Minutes taken."),
                    new Column("count", Type.INTEGER, true, "A whole number."),
                    new Column("atWork", Type.BOOLEAN, false, "Whether a task works it."),
                    new Column("labels", Type.LIST, false, "Its labels."),
                    new Column("since", Type.TIME, true, "Since when."));

    private Fixtures() {}

    static @Nullable Object[] row(final @Nullable Object... cells) {
        return cells;
    }

    /** A list of one row; {@code List.of} would spread the array into its cells. */
    static List<@Nullable Object[]> only(final @Nullable Object[] row) {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        rows.add(row);
        return rows;
    }

    static Instant at(final String text) {
        return Instant.parse(text);
    }

    /** Six issues; two have null priority, two null size, and C1 both. */
    static List<@Nullable Object[]> issueRows() {
        final List<@Nullable Object[]> rows = new ArrayList<>();
        rows.add(
                row(
                        "A1",
                        "Implementing",
                        "High",
                        "M",
                        10.0,
                        1L,
                        true,
                        List.of("x"),
                        at("2026-11-01T10:00:00Z")));
        rows.add(row("A2", "Backlog", "High", "XS", 5.5, 2L, false, List.of(), null));
        rows.add(
                row(
                        "A3",
                        "Backlog",
                        "Low",
                        null,
                        null,
                        null,
                        false,
                        List.of("y", "z"),
                        at("2026-11-02T00:00:00Z")));
        rows.add(
                row(
                        "B1",
                        "Review",
                        null,
                        "L",
                        30.0,
                        3L,
                        true,
                        List.of(),
                        at("2026-10-01T00:00:00Z")));
        rows.add(row("B2", "Finished", "High", "S", 2.0, 10L, false, List.of(), null));
        rows.add(row("C1", "Backlog", null, null, null, null, false, List.of(), null));
        return rows;
    }

    static Catalog catalog(final List<@Nullable Object[]> rows) {
        return catalog(() -> rows);
    }

    static Catalog catalog(final Supplier<List<@Nullable Object[]>> rows) {
        return Catalog.of(
                List.of(
                        new View("issues", "The issues.", ISSUE_COLUMNS, rows, Fixtures::sortKey),
                        new View(
                                "other",
                                "Another view.",
                                List.of(new Column("name", Type.STRING, false, "A name.")),
                                () -> {
                                    throw new AssertionError("the other view must not be built");
                                })));
    }

    /** The key a tracker sorts an id by; words that name no issue have none. */
    static @Nullable String sortKey(final String id) {
        return id.indexOf(' ') >= 0
                ? null
                : org.fuin.porelo.planner.store.ItemNames.of(id).sortKey();
    }

    static Catalog issues() {
        return catalog(issueRows());
    }

    /** A catalog whose rows must never be built. */
    static Catalog unbuilt() {
        return catalog(
                () -> {
                    throw new AssertionError("no row may be built for this text");
                });
    }

    /** The values of the first column of the answer to the text over the six issues. */
    static List<Object> first(final String text) {
        return Query.answer(text, issues()).rows().stream().map(row -> row.get(0)).toList();
    }
}
