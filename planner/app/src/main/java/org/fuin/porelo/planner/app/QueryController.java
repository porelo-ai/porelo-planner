package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.answers.QueryAnswer;
import org.fuin.porelo.planner.app.answers.QueryColumn;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Query;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.fuin.porelo.planner.core.views.Caller;
import org.fuin.porelo.planner.core.views.ModelViews;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Answers a question of the planner's language over the views of its model, as the description's
 * {@code queryModel} sets out: the board and the running work are read together once, the text runs
 * over them, and the answer is paged by whole rows.
 */
@RestController
public class QueryController {

    /**
     * The body's most bytes: a text of 4000 code points, each at most twelve bytes escaped as a
     * surrogate pair, and a cursor of at most 4096 bytes, with room for the members around them.
     */
    private static final int MOST_BODY = 65536;

    /** What every refusal of the request's own shape says. */
    private static final String INVALID = "The query request is invalid.";

    /** Today one person owns every run the planner holds and is a member of its project. */
    private static final Caller CALLER = new Caller("planner-person", true);

    private final Projects projects;
    private final TaskHelds helds;
    private final QueryRecords records;
    private PageReads pages = PageReads.plain();

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Makes the controller.
     *
     * @param projects the projects the window has given
     * @param helds the held items of the tasks, as the place watch read them
     * @param records Porelo's records of the project's tasks
     */
    @Autowired
    QueryController(final Projects projects, final TaskHelds helds, final QueryRecords records) {
        this.projects = projects;
        this.helds = helds;
        this.records = records;
    }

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

    /**
     * Answers a question.
     *
     * @param project the project's name
     * @param request the request, whose body holds the text and an optional cursor
     * @return one page of the answer
     */
    @PostMapping("/projects/{project}/query")
    public QueryAnswer queryModel(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final QueryRequest body = body(request);
        final var read =
                projects.work(name)
                        .view(
                                (board, snapshot) -> {
                                    final Catalog catalog =
                                            ModelViews.of(
                                                    board,
                                                    snapshot,
                                                    CALLER,
                                                    run -> CALLER.person(),
                                                    helds.in(name)::of,
                                                    records.of(name));
                                    try {
                                        return new Read(
                                                board.revision().value(),
                                                snapshot.generation(),
                                                Query.answer(body.text(), catalog));
                                    } catch (final QueryRefusal refusal) {
                                        throw Refusal.query(refusal);
                                    }
                                });
        final Answer answer = read.answer();
        final List<QueryColumn> columns = new ArrayList<>();
        for (final Column column : answer.columns()) {
            columns.add(
                    new QueryColumn(
                            column.name(),
                            QueryColumn.TypeEnum.fromValue(column.type().name()),
                            column.nullable()));
        }
        return pages.readBySize(
                cursorKey(read.revision(), read.generation()),
                name,
                "query",
                List.of(body.text()),
                body.after(),
                answer.rows().stream().map(QueryController::cells).toList(),
                page ->
                        new QueryAnswer(
                                read.revision(),
                                read.generation(),
                                answer.view(),
                                columns,
                                page.items(),
                                answer.total(),
                                page.next()));
    }

    /** What a cursor is tied to: the board's revision and the work record's generation. */
    static String cursorKey(final String revision, final long generation) {
        return revision + "/" + generation;
    }

    /** What the board and the work were read as, and the answer over them. */
    private record Read(String revision, long generation, Answer answer) {}

    /** A row's cells as the answer states them: an instant is its ISO-8601 text. */
    static List<@Nullable Object> cells(final List<@Nullable Object> row) {
        final List<@Nullable Object> cells = new ArrayList<>(row.size());
        for (final @Nullable Object cell : row) {
            cells.add(cell instanceof java.time.Instant instant ? instant.toString() : cell);
        }
        return cells;
    }

    private static QueryRequest body(final HttpServletRequest request) {
        final JsonNode body;
        try {
            body = WorkRequests.read(request, MOST_BODY);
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
