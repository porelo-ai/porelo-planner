package org.fuin.porelo.planner.app;

import java.util.Map;
import org.fuin.porelo.planner.store.Ids;

/** The check of a project's name a call's path gives. */
final class ProjectName {

    private ProjectName() {}

    /**
     * Checks a project's name.
     *
     * @param project the name as given
     * @return the name
     * @throws Refusal {@code InvalidName} for a name the planner does not take
     */
    static String checked(final String project) {
        try {
            return Ids.name(project);
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The project " + e.getMessage(), Map.of());
        }
    }
}
