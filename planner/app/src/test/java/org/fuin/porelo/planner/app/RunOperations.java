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
        return over(
                projects,
                changes,
                queues,
                new WorkService(projects, changes, new TaskHelds(), stops));
    }

    static StoryWorkController over(
            final Projects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final WorkService work) {
        return new StoryWorkController(
                BoardService.of(
                        projects.tracker(), changes, queues, Problems.ITEMS, CallBudget.DEFAULT),
                work);
    }
}
