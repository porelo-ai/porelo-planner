package org.fuin.porelo.planner.app;

import java.util.function.Supplier;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.store.PlanningStore;

/** Openers of a test's one project: its store and, beside it, its work rules. */
final class Openers {

    private Openers() {}

    /** Opens the store given with the rules given. */
    static TestProjects.Opener ruled(
            final Supplier<? extends PlanningStore> store, final ProjectRules rules) {
        return TestProjects.Opener.ruled(
                (project, repository, branch) -> new TestProjects.Opened(store.get(), rules));
    }

    /** Opens the store given with the rules and the project file given. */
    static TestProjects.Opener ruled(
            final Supplier<? extends PlanningStore> store,
            final ProjectRules rules,
            final Supplier<String> projectFile) {
        return TestProjects.Opener.ruled(
                (project, repository, branch) ->
                        new TestProjects.Opened(store.get(), rules, projectFile));
    }
}
