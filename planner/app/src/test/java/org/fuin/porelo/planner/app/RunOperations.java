package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.core.RunStops;

/** The runs' operations over a test's projects, beside the board's of the same projects. */
final class RunOperations {

    private RunOperations() {}

    static StoryWorkController over(final Projects projects, final ChangesRegistry changes) {
        return over(projects, changes, CommandQueues.DIRECT, RunStops.unavailable());
    }

    static StoryWorkController over(
            final Projects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final RunStops stops) {
        return new StoryWorkController(
                BoardService.of(
                        projects.tracker(), changes, queues, Problems.ITEMS, CallBudget.DEFAULT),
                new WorkService(projects, changes, ReportReading.idle(), new TaskHelds(), stops));
    }
}
