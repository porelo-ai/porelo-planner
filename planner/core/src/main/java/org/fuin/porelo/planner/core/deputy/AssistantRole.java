package org.fuin.porelo.planner.core.deputy;

import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.jspecify.annotations.Nullable;

/** Which role of the work rules a plan's assistant takes. */
public final class AssistantRole {

    private AssistantRole() {}

    /**
     * The assistant role of the work rules: of those with the right to plan the first by name.
     *
     * @param work the work rules
     * @return the role, or null where they name none, so that no plan has an assistant
     */
    public static @Nullable Role of(final Work work) {
        return DeputyRole.first(work, Role.Right.PLAN);
    }
}
