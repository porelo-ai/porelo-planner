package org.fuin.porelo.planner.app.porelo;

import java.util.List;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.watch.TaskSigns;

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
        final PlanHolds.Usage usage = StartsHoldsOverCalls.usage(listed.usageReached());
        return listed.tasks().stream()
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
