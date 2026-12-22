package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.fuin.porelo.contracts.planner.QueryAnswer;
import org.fuin.porelo.contracts.planner.QueryRequest;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers a question of the planner's language over the board alone, as the description's {@code
 * queryTracker} sets out: no run or plan is read, so a page's cursor holds while the board does.
 */
@RestController
public class TrackerQueryController {

    private final BoardReads reads;
    private PageReads pages = PageReads.plain();

    /**
     * Makes the controller.
     *
     * @param reads the reads of the board
     */
    TrackerQueryController(final BoardReads reads) {
        this.reads = reads;
    }

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Answers a question about the board.
     *
     * @param project the project's name
     * @param request the request, whose body holds the text and an optional cursor
     * @return one page of the answer
     */
    @PostMapping("/projects/{project}/query")
    public QueryAnswer queryTracker(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final QueryRequest body = QueryCalls.body(request);
        final BoardReads.QueryRead read;
        try {
            read = reads.query(name, body.text());
        } catch (final QueryRefusal refusal) {
            throw Refusal.query(refusal);
        }
        final Answer answer = read.answer();
        return pages.readBySize(
                read.revision(),
                name,
                "queryTracker",
                List.of(body.text()),
                body.after(),
                QueryCalls.rows(answer),
                page ->
                        new QueryAnswer(
                                read.revision(),
                                answer.view(),
                                QueryCalls.columns(answer),
                                page.items(),
                                answer.total(),
                                page.next()));
    }
}
