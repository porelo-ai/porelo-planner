package org.fuin.porelo.planner.app.porelo;

import java.util.List;
import org.fuin.porelo.contracts.daemon.taskcontrol.ListAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.UsageLimit;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.jspecify.annotations.Nullable;

/** Reads from porelod's list what a plan's watch needs of each task. */
public final class ListedSigns {

    private ListedSigns() {}

    /**
     * The tasks of a list. One waits for the person or for Porelo while an item of it is held, its
     * work is at the gate or it asks something, while it does not run on after a restart of the
     * host, and while its agent's usage limit is reached. Held items that cannot be read count as
     * waiting, since nothing then tells that it works.
     *
     * @param listed the list
     * @return a row of each task
     */
    public static List<TaskSigns.Row> rows(final WatchAnswer listed) {
        return rows(listed.tasks(), listed.usageReached());
    }

    /**
     * Reads the list as it stands now, for a caller that cannot wait for the next one told.
     *
     * @param calls the calls to porelod
     * @return a row of each task
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when it cannot be read
     */
    public static List<TaskSigns.Row> now(final PoreloCalls calls) {
        final ListAnswer listed = ListedTasks.list(calls, ListedTasks.LIMIT);
        return rows(listed.tasks(), listed.usageReached());
    }

    private static List<TaskSigns.Row> rows(
            final List<Task> tasks, final @Nullable List<UsageLimit> reached) {
        final PlanHolds.Usage usage = StartsHoldsOverCalls.usage(reached);
        return tasks.stream()
                .map(
                        task ->
                                new TaskSigns.Row(
                                        task.name(),
                                        task.callerKey(),
                                        task.reports(),
                                        task.held() == null ? 0 : task.held(),
                                        task.landed().size(),
                                        waits(task) || usage.keeps(task.agent())))
                .toList();
    }

    private static boolean waits(final Task task) {
        final Long held = task.held();
        final String restart = task.afterRestart();
        return held == null
                || held > 0
                || task.waiting() > 0
                || !task.waitingFor().isEmpty()
                || task.activity().equals("WAITING")
                || task.screen().equals("WAITING")
                || task.asked().equals("ASKED")
                || restart != null && !restart.equals("BACK");
    }
}
