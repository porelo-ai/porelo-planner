package org.fuin.porelo.planner.core.porelo;

import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.jspecify.annotations.Nullable;

/**
 * What a start needs the release of its stock's key to name, as Porelo judges it: the repository
 * the task starts in, and for a task that reads every repository the whole project.
 *
 * @param repository the repository's name, or null where it is not known, which every release
 *     covers
 * @param wholeProject whether the task reads every repository of the project
 */
public record ReleaseNeed(@Nullable String repository, boolean wholeProject) {

    /**
     * What a task needs: a task that names no repository and reads no whole project starts in the
     * project's own repository, as Porelo settles it.
     *
     * @param task the order's members
     * @param ownRepository the project's own repository, or null where it is not known
     * @return what the task needs released
     */
    public static ReleaseNeed of(final WorkOrder.Task task, final @Nullable String ownRepository) {
        final Role role = task.role();
        final boolean whole = role != null && role.workspace() == Role.Workspace.ALL_REPOSITORIES;
        final String named = task.repository().isBlank() ? null : task.repository();
        return new ReleaseNeed(named == null && !whole ? ownRepository : named, whole);
    }
}
