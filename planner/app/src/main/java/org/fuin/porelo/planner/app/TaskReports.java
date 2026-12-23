package org.fuin.porelo.planner.app;

import java.util.function.Consumer;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.ReportFinding;
import org.fuin.porelo.contracts.planner.TaskReportRequest;
import org.fuin.porelo.contracts.planner.TaskReported;
import org.fuin.porelo.planner.core.DeputyReports;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRole;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.watch.PlanWatch;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes a deputy's report of a task of its plan. Porelo is asked who calls and how the tasks stand
 * before the work record is held; the report is judged in the hold that notes it.
 */
public final class TaskReports {

    private static final Logger LOG = LoggerFactory.getLogger(TaskReports.class);

    private final WorkProjects projects;
    private final ChangesRegistry changes;
    private final PlanCallers callers;
    private final PlanWatchService watch;
    private final LiveDeputy live;
    private final Runnable look;
    private final RunStops stops;
    private final Function<String, PlacedOffers.@Nullable Decision> placed;
    private final Consumer<String> owed;

    /**
     * Makes the use case.
     *
     * @param projects the projects
     * @param changes told of a project whose work changed
     * @param callers reads who calls
     * @param watch sees how a plan's tasks stand
     * @param live tells whether a plan's deputy lives
     * @param look has Porelo's list of tasks read anew for that watch
     * @param stops stops a task
     * @param placed what a project's plans decided at the last pass, null before the first
     * @param owed told of a project whose tasks are followed again, as a stop may be owed
     */
    TaskReports(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final PlanCallers callers,
            final PlanWatchService watch,
            final LiveDeputy live,
            final Runnable look,
            final RunStops stops,
            final Function<String, PlacedOffers.@Nullable Decision> placed,
            final Consumer<String> owed) {
        this.projects = projects;
        this.changes = changes;
        this.callers = callers;
        this.watch = watch;
        this.live = live;
        this.look = look;
        this.stops = stops;
        this.placed = placed;
        this.owed = owed;
    }

    /** What the watch saw of a task, or that it saw nothing. */
    private static String saw(final PlanWatch watch, final String task) {
        final String found =
                watch.findings().stream()
                        .filter(finding -> task.equals(finding.task()))
                        .map(
                                finding ->
                                        finding.finding()
                                                + " of "
                                                + finding.issue()
                                                + ", "
                                                + finding.measured()
                                                + " of "
                                                + finding.bound())
                        .collect(java.util.stream.Collectors.joining("; "));
        return found.isEmpty() ? "nothing of it" : found;
    }

    /**
     * Takes a report.
     *
     * @param project the project's checked name
     * @param plan the plan's checked id
     * @param task the task's checked name
     * @param body the report as sent
     * @param caller the task the access filter verified
     * @return what the report led to
     * @throws WorkRefusal when the report is refused, no task then being stopped
     */
    TaskReported report(
            final String project,
            final String plan,
            final String task,
            final TaskReportRequest body,
            final Caller caller) {
        final PlanCallers.Read read = callers.read(project, caller);
        final WorkRun work = projects.work(project);
        judge(read, work.snapshot(), plan);
        try {
            look.run();
        } catch (final TaskRecords.Unanswered unread) {
            LOG.warn("A task's report was refused: {}", LogText.of(unread.getMessage()));
            throw WorkRefusal.tasksUnreadable();
        }
        final PlanWatch seen = watch.now(project, plan);
        final PlacedOffers.@Nullable Decision now = placed.apply(project);
        final DeputyReports.Given given;
        try {
            given =
                    work.deputyReports()
                            .report(
                                    project,
                                    new DeputyReports.Asked(
                                            plan,
                                            task,
                                            finding(body.finding()),
                                            body.rule(),
                                            body.reason(),
                                            body.seen()),
                                    snapshot -> judge(read, snapshot, plan),
                                    live,
                                    seen,
                                    NeedsYouAnswers.hold(now, plan),
                                    stops);
        } catch (final WorkRefusal refused) {
            LOG.info(
                    "The report {} of task {} in plan {} of project {} by {} was refused: {}; the"
                            + " plan's watch saw {}",
                    LogText.of(String.valueOf(body.finding())),
                    LogText.of(task),
                    LogText.of(plan),
                    LogText.of(project),
                    LogText.of(caller.principal()),
                    refused.name(),
                    LogText.of(saw(seen, task)));
            throw refused;
        } finally {
            changes.saved(project);
            projects.taskReported(project);
            owed.accept(project);
        }
        return new TaskReported(
                task, given.stopped() ? "STOPPED" : "PERSON_ASKED", given.revision());
    }

    private static TaskRole judge(
            final PlanCallers.Read read,
            final org.fuin.porelo.planner.core.work.Snapshot work,
            final String plan) {
        final @Nullable TaskRole role = read.judge(work, plan, Role.Right.DECIDE);
        if (role == null) {
            // Only a task calls it: the person stops work by the operations of a story.
            throw WorkRefusal.notThisPlan(plan);
        }
        return role;
    }

    private static ReportedTask.Finding finding(final ReportFinding sent) {
        return switch (sent) {
            case STALLED -> ReportedTask.Finding.STALLED;
            case ROUNDS_EXCEEDED -> ReportedTask.Finding.ROUNDS_EXCEEDED;
            case RULE_BROKEN -> ReportedTask.Finding.RULE_BROKEN;
        };
    }
}
