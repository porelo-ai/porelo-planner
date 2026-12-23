package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.store.Traces;

/**
 * A client's step that ends as the first of a call's answers comes, or as the call fails before.
 */
final class FirstAnswer {

    private final Traces.Step step;

    private boolean ended;

    /**
     * Takes the step under way.
     *
     * @param step the step, begun on this thread
     */
    FirstAnswer(final Traces.Step step) {
        this.step = step;
    }

    /** Ends the step; every later answer changes nothing. */
    void came() {
        if (!ended) {
            ended = true;
            step.close();
        }
    }

    /**
     * Ends the step as failed, unless an answer came.
     *
     * @param name the failure's name
     */
    void failed(final String name) {
        if (!ended) {
            step.failed(name);
            came();
        }
    }
}
