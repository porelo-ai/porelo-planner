package org.fuin.porelo.planner.app;

import java.util.Map;
import org.fuin.porelo.planner.app.answers.EditSaved;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the saves a project's outbox keeps for the person, as {@code openapi/planner.yaml}
 * describes them: listed, resent or dropped by the owner account.
 */
@RestController
public class HeldSavesController {

    private final HeldSavesService service;

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a resend or a drop
     * @param held gives each project the saves its outbox keeps
     */
    public HeldSavesController(
            final BoardProjects projects, final ChangesRegistry changes, final HeldSavesOf held) {
        this(new HeldSavesService(projects, changes, held));
    }

    /**
     * Makes the controller.
     *
     * @param service the resend and the drop of a held save
     */
    @Autowired
    public HeldSavesController(final HeldSavesService service) {
        this.service = service;
    }

    /**
     * Reads the held saves in their line order.
     *
     * @param project the project's name
     * @return its held saves
     */
    @GetMapping("/projects/{project}/saves")
    public org.fuin.porelo.planner.app.answers.HeldSaveList listHeldSaves(
            @PathVariable("project") final String project) {
        return new org.fuin.porelo.planner.app.answers.HeldSaveList(
                service.list(BoardController.name(project)));
    }

    /**
     * Sends a resendable held save again: a window's through the project's runner, a run's through
     * its run; answered as a move. Of a line of folded saves the newest is sent, once, and the
     * others are dropped once it is written.
     *
     * @param project the project's name
     * @param save the held save's id
     * @return the board's revision once the group is written
     */
    @PostMapping("/projects/{project}/saves/{save}/resend")
    public EditSaved resendSave(
            @PathVariable("project") final String project,
            @PathVariable("save") final String save) {
        final String name = BoardController.name(project);
        return service.resend(name, saveId(name, save));
    }

    /**
     * Removes a held save from the project's outbox, writing nothing to the store, with every save
     * folded into its line.
     *
     * @param project the project's name
     * @param save the held save's id
     * @return no content
     */
    /**
     * Answers where a save stands, as an agent learns how its queued moves ended.
     *
     * @param project the project's name
     * @param save the save's id, or the key its caller gave it
     * @return its state
     */
    @GetMapping("/projects/{project}/saves/{save}")
    public org.fuin.porelo.planner.app.answers.SaveState getSave(
            @PathVariable("project") final String project,
            @PathVariable("save") final String save) {
        final String name = BoardController.name(project);
        if (!KeyedSaves.names(save)) {
            throw Refusal.invalidName("The save id or key is invalid.", Map.of("project", project));
        }
        return service.state(name, save);
    }

    @DeleteMapping("/projects/{project}/saves/{save}")
    public ResponseEntity<Void> dropSave(
            @PathVariable("project") final String project,
            @PathVariable("save") final String save) {
        final String name = BoardController.name(project);
        service.drop(name, saveId(name, save));
        return ResponseEntity.noContent().build();
    }

    private static String saveId(final String project, final String save) {
        if (!HeldSaveLines.names(save)) {
            throw Refusal.invalidName("The save id is invalid.", Map.of("project", project));
        }
        return save;
    }
}
