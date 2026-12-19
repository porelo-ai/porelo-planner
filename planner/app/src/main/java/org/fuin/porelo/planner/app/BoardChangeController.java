package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves a board change of new and changed issues in one call, as {@code openapi/planner.yaml}
 * describes it: the body is read here, and {@link BoardChangeService} judges and writes each item.
 */
@RestController
public class BoardChangeController {

    private final BoardChangeService service;

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param edits the board's use cases that add an issue and edit its text, fields, worker,
     *     blockers, story and state
     */
    public BoardChangeController(
            final BoardProjects projects, final ChangesRegistry changes, final BoardService edits) {
        this(new BoardChangeService(projects, changes, edits, Problems.ITEMS, CallBudget.DEFAULT));
    }

    /**
     * Makes the controller.
     *
     * @param service the use case of a board change
     */
    @Autowired
    public BoardChangeController(final BoardChangeService service) {
        this.service = service;
    }

    /**
     * Applies a board change: the new issues first, in the order sent, then their blockers, then
     * the changes of existing issues.
     *
     * @param project the project's name
     * @param request the request, whose body is the change
     * @return the revision after the call and what became of each item, new issues first
     */
    @PostMapping("/projects/{project}/changes")
    public BatchSaved applyBoardChange(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        return service.applyBoardChange(
                BoardController.name(project),
                board -> BoardChangeRequests.change(request, board),
                AccessFilter.caller(request));
    }
}
