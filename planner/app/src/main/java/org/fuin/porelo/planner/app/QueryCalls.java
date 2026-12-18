package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.answers.QueryColumn;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Column;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** What the two question calls share: the body they read and the cells and columns they answer. */
final class QueryCalls {

    /**
     * The body's most bytes: a text of 4000 code points, each at most twelve bytes escaped as a
     * surrogate pair, and a cursor of at most 4096 bytes, with room for the members around them.
     */
    private static final int MOST_BODY = 65536;

    /** What every refusal of the request's own shape says. */
    private static final String INVALID = "The query request is invalid.";

    private QueryCalls() {}

    /**
     * A question and, to follow an answer, the cursor.
     *
     * @param text the question
     * @param after the preceding page's cursor, or null
     */
    record QueryRequest(
            String text,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    @Nullable String after) {}

    /** The answer's columns as the description gives them. */
    static List<QueryColumn> columns(final Answer answer) {
        final List<QueryColumn> columns = new ArrayList<>();
        for (final Column column : answer.columns()) {
            columns.add(
                    new QueryColumn(
                            column.name(),
                            QueryColumn.TypeEnum.fromValue(column.type().name()),
                            column.nullable()));
        }
        return columns;
    }

    /** The answer's rows as it states them, every one of them. */
    static List<List<@Nullable Object>> rows(final Answer answer) {
        return answer.rows().stream().map(QueryCalls::cells).toList();
    }

    /** A row's cells as the answer states them: an instant is its ISO-8601 text. */
    static List<@Nullable Object> cells(final List<@Nullable Object> row) {
        final List<@Nullable Object> cells = new ArrayList<>(row.size());
        for (final @Nullable Object cell : row) {
            cells.add(cell instanceof java.time.Instant instant ? instant.toString() : cell);
        }
        return cells;
    }

    /**
     * Reads a question strictly; a refusal never repeats what was sent.
     *
     * @param request the request
     * @return the question and its cursor
     */
    static QueryRequest body(final HttpServletRequest request) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request, MOST_BODY);
        } catch (final WorkRefusal invalid) {
            throw WorkRefusal.invalidSettings(INVALID);
        }
        for (final String member : body.propertyNames()) {
            if (!Set.of("text", "after").contains(member)) {
                throw WorkRefusal.invalidSettings(INVALID);
            }
        }
        final JsonNode text = body.get("text");
        final JsonNode after = body.get("after");
        if (text == null
                || !text.isString()
                || text.asString().isEmpty()
                || after != null && !after.isNull() && !after.isString()) {
            throw WorkRefusal.invalidSettings(INVALID);
        }
        return new QueryRequest(
                text.asString(), after == null || after.isNull() ? null : after.asString());
    }
}
