package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.fuin.porelo.contracts.planner.PlanQueryAnswer;
import org.fuin.porelo.contracts.planner.QueryRequest;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers a question of the planner's language over the plans and runs, as the description's {@code
 * queryPlans} sets out: the running work is read together once with the board it stands on, the
 * text runs over them, and the answer is paged by whole rows.
 */
@RestController
public class PlanQueryController {

    private final PlanQueries reads;
    private PageReads pages = PageReads.plain();

    /**
     * Makes the controller.
     *
     * @param reads the reads of the plans and runs
     */
    PlanQueryController(final PlanQueries reads) {
        this.reads = reads;
    }

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Answers a question about the plans and runs.
     *
     * @param project the project's name
     * @param request the request, whose body holds the text and an optional cursor
     * @return one page of the answer
     */
    @PostMapping("/projects/{project}/query/plans")
    public PlanQueryAnswer queryPlans(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final QueryRequest body = QueryCalls.body(request);
        final PlanQueries.QueryRead read;
        try {
            read = reads.query(name, body.text());
        } catch (final QueryRefusal refusal) {
            throw Refusal.query(refusal);
        }
        final Answer answer = read.answer();
        return pages.readBySize(
                cursorKey(read.revision(), read.generation()),
                name,
                "queryPlans",
                List.of(body.text()),
                body.after(),
                QueryCalls.rows(answer),
                page ->
                        new PlanQueryAnswer(
                                read.revision(),
                                answer.view(),
                                QueryCalls.columns(answer),
                                page.items(),
                                answer.total(),
                                page.next(),
                                read.generation()));
    }

    /** What a cursor is tied to: the board's revision and the work record's generation. */
    static String cursorKey(final String revision, final long generation) {
        return revision + "/" + generation;
    }
}
