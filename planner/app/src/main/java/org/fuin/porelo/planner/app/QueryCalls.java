package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.contracts.planner.QueryColumn;
import org.fuin.porelo.contracts.planner.QueryRequest;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Column;
import org.jspecify.annotations.Nullable;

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

    /** The answer's columns as the description gives them. */
    static List<QueryColumn> columns(final Answer answer) {
        final List<QueryColumn> columns = new ArrayList<>();
        for (final Column column : answer.columns()) {
            columns.add(new QueryColumn(column.name(), column.type().name(), column.nullable()));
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
        final SentBody.Draft<QueryRequest.Draft> body;
        try {
            body = SentBody.of(request, MOST_BODY).as(QueryRequest::readDraft);
        } catch (final WorkRefusal invalid) {
            throw WorkRefusal.invalidSettings(INVALID);
        }
        final String text = body.read().text();
        // A cursor of null asks for the first page, as one left out does.
        if (body.unknown("") || !body.faults().isEmpty() || text == null || text.isEmpty()) {
            throw WorkRefusal.invalidSettings(INVALID);
        }
        return new QueryRequest(text, body.read().after());
    }
}
