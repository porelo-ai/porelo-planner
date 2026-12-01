package org.fuin.porelo.planner.app;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Removes a project the window no longer opens. */
@RestController
public class ProjectsController {

    private final Projects projects;

    private final ChangesRegistry changes;

    private final GivenProjects kept;

    /**
     * Makes the controller.
     *
     * @param projects the projects the window has given
     * @param changes follows the given projects
     * @param kept the projects the planner opens again when it starts
     */
    public ProjectsController(
            final Projects projects, final ChangesRegistry changes, final GivenProjects kept) {
        this.projects = projects;
        this.changes = changes;
        this.kept = kept;
    }

    /**
     * Removes a project: it is no longer given, followed or opened at the start. A project the
     * start still tries to open counts as known, so the window can remove it before it opened.
     *
     * @param project the project's name
     * @return no content
     */
    @DeleteMapping("/projects/{project}")
    public ResponseEntity<Void> deleteProject(@PathVariable("project") final String project) {
        final String name = BoardController.name(project);
        // Under the project's lock, so no give of it and no retry of the start comes between the
        // file, the following and the registry; the file first, so a file that cannot be written
        // leaves the project as it is.
        final boolean removed =
                projects.remove(
                        name,
                        open -> {
                            final boolean keptHere = kept.forget(name);
                            changes.unkeep(name);
                            return keptHere;
                        });
        if (!removed) {
            throw new Refusal(
                    "NoSuchProject",
                    HttpStatus.NOT_FOUND,
                    "The planner was not given project " + name,
                    Map.of("project", name));
        }
        return ResponseEntity.noContent().build();
    }
}
