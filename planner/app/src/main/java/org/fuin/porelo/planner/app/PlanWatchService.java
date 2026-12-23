package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.watch.LastSigns;
import org.fuin.porelo.planner.core.watch.PlanWatch;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Answers what the watch of one plan sees now, computed at each call. */
public final class PlanWatchService {

    private static final Logger LOG = LoggerFactory.getLogger(PlanWatchService.class);

    private final WorkProjects projects;

    private final PlanCallers callers;

    private final LastSigns signs;

    private final Clock clock;

    /**
     * Answers over the projects.
     *
     * @param projects the projects the planner plans
     * @param callers judges a task's call
     * @param signs reads the last sign of a task
     * @param clock the time source
     */
    PlanWatchService(
            final WorkProjects projects,
            final PlanCallers callers,
            final LastSigns signs,
            final Clock clock) {
        this.projects = projects;
        this.callers = callers;
        this.signs = signs;
        this.clock = clock;
    }

    /**
     * Reads the watch of a plan.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param caller who calls: the person, or a task, which has to belong to the plan
     * @return the watch, its lists empty for an ended plan
     * @throws WorkRefusal {@code TasksUnreadable} when a task calls and Porelo's list cannot be
     *     read, {@code NotThisPlan} for a task of another plan or of none, {@code NoPlan} for a
     *     draft and a plan the project does not hold, {@code WorkRecordUnavailable} when the plan's
     *     files cannot be read
     */
    public PlanWatch watch(final String project, final String id, final Caller caller) {
        final PlanCallers.Read read = callers.read(project, caller);
        read.judge(projects.work(project).snapshot(), id, null);
        return now(project, id);
    }

    /**
     * What the watch of a plan sees now, for a caller judged already.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @return the watch, its lists empty for an ended plan
     * @throws WorkRefusal as {@link #watch} for the plan
     */
    PlanWatch now(final String project, final String id) {
        final WorkRun work = projects.work(project);
        final Snapshot snapshot = work.snapshot();
        if (state(work, project, id) == PlanState.ENDED) {
            return new PlanWatch(clock.instant(), List.of(), List.of());
        }
        final Work rules = work.rules().current();
        final Map<String, Double> estimates = estimates(project, id, snapshot);
        return PlanWatch.of(
                id, snapshot, estimates, rules.watch(), rules.deputy(), signs, clock.instant());
    }

    /** The state of a released plan. */
    private static PlanState state(final WorkRun work, final String project, final String id) {
        try {
            for (final Plans plans : work.allPlans()) {
                final Plan plan = plans.id().equals(id) ? plans.plan() : null;
                if (plan != null && plan.state() != PlanState.DRAFT) {
                    return plan.state();
                }
            }
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            // A record that keeps no plan holds none of this name.
        }
        throw WorkRefusal.noPlan(project, "The project holds no such plan.");
    }

    /**
     * The minutes each estimated issue the plan works is expected to take; none while no board can
     * be read.
     */
    private Map<String, Double> estimates(
            final String project, final String plan, final Snapshot work) {
        final Map<String, Double> estimates = new HashMap<>();
        try {
            final PlanningStore store = projects.store(project);
            // A store still reading its first board is not waited for.
            if (store.held().isPresent()) {
                final Board board = store.board();
                for (final Run run : work.runs().values()) {
                    if (plan.equals(run.plan())) {
                        for (final Offer offer : run.offers()) {
                            for (final String id : offer.binding().issues()) {
                                final Double minutes =
                                        board.issue(id).map(Issue::estimate).orElse(null);
                                if (minutes != null && minutes > 0) {
                                    estimates.put(id, minutes);
                                }
                            }
                        }
                    }
                }
            }
        } catch (final StoreException unread) {
            LOG.warn(
                    "No task is judged by its estimate, as the board cannot be read: {}",
                    LogText.of(String.valueOf(unread.getMessage())));
        }
        return estimates;
    }
}
