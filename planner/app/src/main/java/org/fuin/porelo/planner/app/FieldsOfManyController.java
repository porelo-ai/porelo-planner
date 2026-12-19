package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the call that sets the priority, size or story of many issues and the priority of many
 * stories in one save, as {@code openapi/planner.yaml} describes it: the body is read here, and
 * {@link FieldsOfManyService} judges and writes it.
 */
@RestController
public class FieldsOfManyController {

    private final FieldsOfManyService service;

    /**
     * Makes the controller, its saves written by calling each project's store directly.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     */
    public FieldsOfManyController(final BoardProjects projects, final ChangesRegistry changes) {
        this(projects, changes, CommandQueues.DIRECT);
    }

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's saves the queue that writes their commands
     */
    public FieldsOfManyController(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues) {
        this(new FieldsOfManyService(projects, changes, queues, Problems.ITEMS));
    }

    /**
     * Makes the controller.
     *
     * @param service the use case of the fields of many items
     */
    @Autowired
    public FieldsOfManyController(final FieldsOfManyService service) {
        this.service = service;
    }

    /**
     * Sets the fields of many issues and the priorities of many stories in one command group: each
     * item is judged, each the rules refuse is dropped with its refusal, and the rest is written
     * one command per write against the board that was judged. A board changed between the judging
     * and the save is judged again once; a refusal after some commands stood answers PartlySaved.
     *
     * @param project the project's name
     * @param request the request, whose body is the issues' fields and the stories' priorities
     * @return the revision after the call and what became of each item
     */
    @PutMapping("/projects/{project}/fields")
    public BatchSaved setFieldsOfMany(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final ManyFieldsRequests.ManyFields body = ManyFieldsRequests.read(request, name);
        return service.setFieldsOfMany(name, body.issueAsks(), body.storyAsks());
    }
}
