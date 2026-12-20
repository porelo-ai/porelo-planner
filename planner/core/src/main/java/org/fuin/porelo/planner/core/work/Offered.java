package org.fuin.porelo.planner.core.work;

import java.util.Map;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.WorkOrder;
import org.jspecify.annotations.Nullable;

/** The immutable arguments and identity offered to the window. */
public record Offered(String offer, WorkOrder.Task task) {

    /**
     * The task a rework runs again: an author sent back to its own work at its task's gate push,
     * which names it, or at its task's own pull request, whose kept place names it.
     *
     * @param places the run's kept places, by issue
     * @param builds the last build of each issue, by issue, which names the task where no place is
     *     kept
     * @return that task's name, or null for a new task and for one at another task's work
     * @throws IllegalStateException for a rework neither a kept place nor a build names the task of
     */
    public @Nullable String rerun(
            final Map<String, IssuePlace> places, final Map<String, IssueBuild> builds) {
        final RunPlace place = task.place();
        if (!task.again() || place == null || task.atAnothersWork()) {
            return null;
        }
        final RunPlace.GatePush gate = place.gatePush();
        if (gate != null) {
            return gate.name();
        }
        if (place.ownPullRequest() == null) {
            return null;
        }
        final String issue = task.issues().getFirst();
        final IssuePlace kept = places.get(issue);
        final IssueBuild build = builds.get(issue);
        if (kept == null && build != null) {
            return build.task();
        }
        if (kept == null) {
            throw new IllegalStateException(
                    "The rework offer "
                            + offer
                            + " has no kept place and no build to name its task");
        }
        return kept.task();
    }
}
