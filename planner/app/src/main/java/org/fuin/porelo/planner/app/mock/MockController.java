package org.fuin.porelo.planner.app.mock;

import java.lang.reflect.Method;
import org.fuin.porelo.planner.app.ChangesRegistry;
import org.fuin.porelo.planner.app.MockHeldSaves;
import org.fuin.porelo.planner.app.PlanChanges;
import org.fuin.porelo.planner.app.Projects;
import org.fuin.porelo.planner.app.WorkRecord;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.ExecutableMode;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Resets the mock board between the window's tests; outside the mock mode the path answers as one
 * that does not exist.
 */
@RestController
@ImportRuntimeHints(MockController.BoardHints.class)
@RegisterReflectionForBinding(
        classes = {MockStore.BoardFile.class, MockStore.RuleFile.class, MockStore.StoryFile.class})
public class MockController {

    /** Takes the mock board into a native image, which holds no resource it is not told of. */
    static final class BoardHints implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader loader) {
            hints.resources().registerPattern(MockStore.BOARD);
            hints.resources().registerPattern(MockPlans.PLAN);
            hints.resources().registerPattern(MockPlans.PLANS);
            // The board's issues are read through Issue.read, named by this mix-in, which Jackson
            // finds and invokes only by reflection; its stories are records bound above.
            hints.reflection()
                    .registerType(
                            WithoutVersions.IssueMixIn.class,
                            MemberCategory.INVOKE_DECLARED_METHODS);
            for (final Method read : Issue.class.getDeclaredMethods()) {
                if (read.getName().equals("read")) {
                    hints.reflection().registerMethod(read, ExecutableMode.INVOKE);
                }
            }
        }
    }

    private static final String RESET = "/mock/reset";

    private static final String REVIEW_OFFER = "/mock/projects/{project}/reviewer";

    private static final String HELD = "/mock/projects/{project}/held";

    private final ObjectProvider<MockMode> mode;

    private final ObjectProvider<MockStore> store;

    private final Projects projects;

    private final WorkRecord records;

    private final MockHeldSaves held;

    private final ChangesRegistry changes;

    private final PlanChanges plans;

    /**
     * Makes the controller.
     *
     * @param mode present only in the mock mode
     * @param store the mock store, made only when the mock mode is on
     * @param projects the projects given, forgotten by a reset
     * @param records the work records, held in memory in the mock mode
     * @param held the held save the mock gives on request
     * @param changes told of a held save given, so the window's board carries it
     * @param plans the plans' changes, told of a reset, which puts the mock plans back
     */
    public MockController(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<MockStore> store,
            final Projects projects,
            final WorkRecord records,
            final MockHeldSaves held,
            final ChangesRegistry changes,
            final PlanChanges plans) {
        this.mode = mode;
        this.store = store;
        this.projects = projects;
        this.records = records;
        this.held = held;
        this.changes = changes;
        this.plans = plans;
    }

    /**
     * Restores the mock board and forgets every project given, so each of the window's tests starts
     * alike.
     *
     * @return no content
     * @throws NoResourceFoundException outside the mock mode, as for any unknown path
     */
    @PostMapping(RESET)
    public ResponseEntity<Void> reset() throws NoResourceFoundException {
        // Decided at run time, not by @Profile: a native image fixes its beans when it is built.
        if (mode.getIfAvailable() == null) {
            throw new NoResourceFoundException(HttpMethod.POST, RESET, RESET.substring(1));
        }
        store.getObject().reset();
        projects.forgetAll();
        plans.told();
        return ResponseEntity.noContent().build();
    }

    /**
     * Gives a project (opened by this call) the record of {@link MockSeed}: one pushed issue whose
     * work waits at its gate push, its reviewer offered there, until the next reset.
     *
     * @param project the project
     * @return no content, or not found for a project not given
     * @throws NoResourceFoundException outside the mock mode, as for any unknown path
     */
    @PostMapping(REVIEW_OFFER)
    public ResponseEntity<Void> reviewer(@PathVariable("project") final String project)
            throws NoResourceFoundException {
        if (mode.getIfAvailable() == null) {
            throw new NoResourceFoundException(
                    HttpMethod.POST, REVIEW_OFFER, REVIEW_OFFER.substring(1));
        }
        // Any name has a board in the mock mode; asking for it opens the project.
        projects.store(project);
        if (!records.plant(project, MockSeed.of(MockStore.fromClassPath()))) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * Gives a project (opened by this call) the held save of {@link MockHeldSaves}, which its board
     * then carries until it is resent, dropped or the mock board reset.
     *
     * @param project the project
     * @param review also the three saves of {@link MockHeldSaves#holdForReview}
     * @return no content, or not found for a project not given
     * @throws NoResourceFoundException outside the mock mode, as for any unknown path
     */
    @PostMapping(HELD)
    public ResponseEntity<Void> held(
            @PathVariable("project") final String project,
            @RequestParam(name = "review", defaultValue = "false") final boolean review)
            throws NoResourceFoundException {
        if (mode.getIfAvailable() == null) {
            throw new NoResourceFoundException(HttpMethod.POST, HELD, HELD.substring(1));
        }
        projects.store(project);
        if (!(review ? held.holdForReview(project) : held.hold(project))) {
            return ResponseEntity.notFound().build();
        }
        changes.saved(project);
        return ResponseEntity.noContent().build();
    }
}
