package org.fuin.porelo.planner.app;

import java.util.function.Supplier;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.store.PlanningStore;

/** Openers of a test's one project: its store and, beside it, its work rules. */
final class Openers {

    private Openers() {}

    /** Opens the store given with the rules given. */
    static Projects.Opener ruled(
            final Supplier<? extends PlanningStore> store, final ProjectRules rules) {
        return Projects.Opener.ruled(
                (project, repository, branch) -> new Projects.Opened(store.get(), rules));
    }
}
