package org.fuin.porelo.planner.app.porelo;

import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.work.StartRefusal;

/** Porelo answered the Start of an analysis's agent, and refused it; no task was made. */
public final class AnalysisStartRefused extends TaskRecords.Unanswered {

    private static final long serialVersionUID = 1L;

    private final transient StartRefusal refusal;

    /**
     * Keeps what a Start ended with that made no task.
     *
     * @param refusal Porelo's name for it, its parameters and its words
     */
    AnalysisStartRefused(final StartRefusal refusal) {
        super(said(refusal));
        this.refusal = refusal;
    }

    /**
     * Keeps what Porelo refused with.
     *
     * @param refusal Porelo's name for it, its parameters and its words
     * @param cause the answer it was read from
     */
    AnalysisStartRefused(final StartRefusal refusal, final Throwable cause) {
        super(said(refusal), cause);
        this.refusal = refusal;
    }

    private static String said(final StartRefusal refusal) {
        return "Porelo refused the start (" + refusal.name() + ")";
    }

    /**
     * What Porelo refused with.
     *
     * @return its name for it, its parameters and its words, empty where it sent none
     */
    public StartRefusal refusal() {
        return refusal;
    }
}
