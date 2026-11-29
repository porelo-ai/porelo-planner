package org.fuin.porelo.planner.core.query;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The planner's small query language: a text and a catalog in, an answer or a refusal out. */
public final class Query {

    /** The most code points a text may hold. */
    public static final int MOST_CHARACTERS = Tokenizer.MOST_CHARACTERS;

    private static final List<Column> VIEWS_COLUMNS =
            List.of(
                    new Column("view", Type.STRING, false, "The view's name."),
                    new Column("description", Type.STRING, false, "What the view holds."),
                    new Column("columns", Type.INTEGER, false, "How many columns it has."));

    private static final List<Column> COLUMNS_COLUMNS =
            List.of(
                    new Column("column", Type.STRING, false, "The column's name."),
                    new Column(
                            "type",
                            Type.STRING,
                            false,
                            "STRING, INTEGER, DECIMAL, BOOLEAN, TIME or LIST."),
                    new Column("nullable", Type.BOOLEAN, false, "Whether a cell may be null."),
                    new Column("description", Type.STRING, false, "What the column holds."));

    private Query() {}

    /**
     * Answers a question.
     *
     * @param text the question, at most {@link #MOST_CHARACTERS} code points
     * @param catalog the views it may read
     * @return the answer
     * @throws QueryRefusal when the text is not taken
     */
    public static Answer answer(final String text, final Catalog catalog) {
        final Statement statement = Parser.parse(text);
        return switch (statement) {
            case Statement.Select select -> {
                final Plan plan = Binder.bind(select, catalog, new Counter());
                yield Evaluator.run(plan, plan.view().rows().get());
            }
            case Statement.ShowViews show -> showViews(catalog);
            case Statement.ShowColumns show -> showColumns(show, catalog);
        };
    }

    private static Answer showViews(final Catalog catalog) {
        final List<List<@Nullable Object>> rows = new ArrayList<>();
        for (final View view : catalog.views()) {
            rows.add(
                    java.util.Collections.unmodifiableList(
                            java.util.Arrays.<@Nullable Object>asList(
                                    view.name(),
                                    view.description(),
                                    (long) view.columns().size())));
        }
        return new Answer(
                "views", VIEWS_COLUMNS, java.util.Collections.unmodifiableList(rows), rows.size());
    }

    private static Answer showColumns(final Statement.ShowColumns show, final Catalog catalog) {
        final View view =
                catalog.view(show.view().text())
                        .orElseThrow(
                                () ->
                                        QueryRefusal.unknownView(
                                                show.view().text(),
                                                catalog.views().stream().map(View::name).toList()));
        final List<List<@Nullable Object>> rows = new ArrayList<>();
        for (final Column column : view.columns()) {
            rows.add(
                    java.util.Collections.unmodifiableList(
                            java.util.Arrays.<@Nullable Object>asList(
                                    column.name(),
                                    column.type().name(),
                                    column.nullable(),
                                    column.description())));
        }
        return new Answer(
                "columns",
                COLUMNS_COLUMNS,
                java.util.Collections.unmodifiableList(rows),
                rows.size());
    }
}
