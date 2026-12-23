package org.fuin.porelo.planner.core.deputy;

import java.util.List;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.ToolCheck;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;

/**
 * The one place that asks whether a project releases the operations a deputy's role needs; asked
 * before each start of a deputy, as a deputy without them could never call and its plan would wait
 * for ever.
 */
@FunctionalInterface
public interface DeputyTools {

    /**
     * Asks as before work is ordered or a plan is released.
     *
     * @param check asks Porelo; read anew at each question
     * @return the question over that check
     */
    static DeputyTools over(final Supplier<ToolCheck> check) {
        return (project, role) -> {
            try {
                check.get().roles(project, List.of(role));
                return null;
            } catch (final WorkRefusal refused) {
                return refused.getMessage();
            }
        };
    }

    /**
     * Asks for what is missing.
     *
     * @param project the project's name
     * @param role the deputy's role
     * @return what the project does not release, in a sentence for the person; null where it
     *     releases all
     */
    @Nullable String missing(String project, Role role);
}
