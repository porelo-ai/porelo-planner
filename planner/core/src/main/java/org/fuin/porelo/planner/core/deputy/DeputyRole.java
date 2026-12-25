package org.fuin.porelo.planner.core.deputy;

import java.util.Comparator;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.jspecify.annotations.Nullable;

/** Which role of the work rules a plan's deputy takes. */
public final class DeputyRole {

    private DeputyRole() {}

    /**
     * The deputy role of the work rules: of those with the right to decide the first by name.
     *
     * @param work the work rules
     * @return the role, or null where they name none, so that no plan has a deputy
     */
    public static @Nullable Role of(final Work work) {
        return first(work, Role.Right.DECIDE);
    }

    /** Of the roles that hold a right the first by name, or null for none. */
    static @Nullable Role first(final Work work, final Role.Right right) {
        return work.roles().values().stream()
                .filter(role -> role.holds(right))
                .min(Comparator.comparing(Role::name))
                .orElse(null);
    }
}
