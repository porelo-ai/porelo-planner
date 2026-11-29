package org.fuin.porelo.planner.core.query;

import java.util.List;
import java.util.Map;

/** A text the language does not take, with the checked subjects of why; Spring-free. */
public final class QueryRefusal extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private static final int FOUND_MOST = 200;
    private final String name;
    private final Map<String, Object> parameters;

    private QueryRefusal(
            final String name, final String detail, final Map<String, Object> parameters) {
        super(detail);
        this.name = name;
        this.parameters = Map.copyOf(parameters);
    }

    /** Answers the refusal's name. */
    public String name() {
        return name;
    }

    /** Answers the typed subjects of the refusal. */
    public Map<String, Object> parameters() {
        return parameters;
    }

    /** Refuses a text longer than the bound. */
    static QueryRefusal tooLong(final int characters, final int most) {
        return new QueryRefusal(
                "QueryTooLong",
                "The text has " + characters + " characters; at most " + most + " are taken.",
                Map.of("characters", characters, "most", most));
    }

    /** Refuses a text that is not in the grammar. */
    static QueryRefusal syntax(
            final int position, final List<String> expected, final String found) {
        final String shown = capped(found);
        return new QueryRefusal(
                "QuerySyntax",
                "Syntax error at position "
                        + position
                        + ": expected "
                        + spoken(expected)
                        + ", found "
                        + shown
                        + ".",
                Map.of("position", position, "expected", List.copyOf(expected), "found", shown));
    }

    /** Refuses a word or form that is not part of the language. */
    static QueryRefusal notPartOfLanguage(
            final int position, final String phrase, final String found) {
        return new QueryRefusal(
                "QuerySyntax",
                "Syntax error at position " + position + ": " + phrase + ".",
                Map.of("position", position, "expected", List.of(), "found", capped(found)));
    }

    /** Refuses a text beyond a bound of the language. */
    static QueryRefusal bound(final int position, final String phrase, final String found) {
        return new QueryRefusal(
                "QuerySyntax",
                "Syntax error at position " + position + ": " + phrase + ".",
                Map.of("position", position, "expected", List.of(), "found", capped(found)));
    }

    /**
     * Refuses a view that cannot be built for a cause that is not the text's.
     *
     * @param view the view's name
     * @param reason why, free of any secret
     * @return the refusal
     */
    public static QueryRefusal viewUnavailable(final String view, final String reason) {
        return new QueryRefusal(
                "ViewUnavailable",
                "The view " + capped(view) + " cannot be built: " + capped(reason) + ".",
                Map.of("view", capped(view), "reason", capped(reason)));
    }

    /** Refuses a view the catalog lacks. */
    static QueryRefusal unknownView(final String view, final List<String> views) {
        return new QueryRefusal(
                "UnknownView",
                "No view named "
                        + capped(view)
                        + ". The views are: "
                        + String.join(", ", views)
                        + ".",
                Map.of("view", capped(view), "views", List.copyOf(views)));
    }

    /** Refuses a column the view lacks. */
    static QueryRefusal unknownColumn(
            final String view, final String column, final List<String> columns) {
        return new QueryRefusal(
                "UnknownColumn",
                "The view "
                        + view
                        + " has no column "
                        + capped(column)
                        + ". Its columns are: "
                        + String.join(", ", columns)
                        + ".",
                Map.of("view", view, "column", capped(column), "columns", List.copyOf(columns)));
    }

    /** Refuses a value that is not of the column's type. */
    static QueryRefusal wrongType(
            final String view, final String column, final Type type, final int position) {
        return new QueryRefusal(
                "WrongType",
                "Column "
                        + column
                        + " of "
                        + view
                        + " is "
                        + type
                        + "; the value at position "
                        + position
                        + " is not a "
                        + type
                        + " value.",
                Map.of(
                        "view", view,
                        "column", column,
                        "expected", List.of(type.name()),
                        "position", position));
    }

    /** Refuses an operation the column's type does not take. */
    static QueryRefusal wrongOperator(
            final String view,
            final String column,
            final Type type,
            final String operation,
            final int position) {
        final String detail =
                type == Type.LIST
                        ? "Column "
                                + column
                                + " of "
                                + view
                                + " is LIST; it takes only IS [NOT] NULL."
                        : "Column "
                                + column
                                + " of "
                                + view
                                + " is "
                                + type
                                + "; "
                                + operation
                                + " does not apply to it.";
        return new QueryRefusal(
                "WrongType",
                detail,
                Map.of(
                        "view", view,
                        "column", column,
                        "expected", List.of(type.name()),
                        "position", position));
    }

    private static String spoken(final List<String> expected) {
        if (expected.size() < 2) {
            return String.join("", expected);
        }
        return String.join(", ", expected.subList(0, expected.size() - 1))
                + " or "
                + expected.get(expected.size() - 1);
    }

    private static String capped(final String text) {
        if (text.codePointCount(0, text.length()) <= FOUND_MOST) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, FOUND_MOST));
    }
}
