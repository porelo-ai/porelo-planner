package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The boards and saves of the planner's projects, which the runs' figures are added to. */
final class ProjectAccounts implements RunAccounts.Target {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectAccounts.class);

    private final Projects projects;

    /**
     * The accounts of the projects.
     *
     * @param projects the projects the planner plans
     */
    ProjectAccounts(final Projects projects) {
        this.projects = projects;
    }

    @Override
    public Board board(final String project) {
        return projects.store(project).board();
    }

    @Override
    public void save(final String project, final CommandGroup group) {
        final PlanningStore store = projects.store(project);
        final CommandOutcome outcome = projects.queue(project, store).queue(group);
        if (outcome instanceof final CommandOutcome.Held held) {
            throw new IllegalStateException("What a run took was not saved: " + held.why());
        }
        if (outcome instanceof final CommandOutcome.Refused refused) {
            // The issue itself stands in the way, such as a field that holds no number: a later
            // try ends the same, and the person repairs the issue.
            LOG.warn(
                    "What a run in project {} took was refused by an issue: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(refused.cause().getMessage())));
        }
    }
}
