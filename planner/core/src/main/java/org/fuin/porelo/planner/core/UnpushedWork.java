package org.fuin.porelo.planner.core;

/** What a task holds that never reached its gate, as Porelo counts it now. */
@FunctionalInterface
public interface UnpushedWork {

    /**
     * Whether a task holds nothing any more: no commit on no remote and no changed file.
     *
     * @param container the task's container
     * @return true only where Porelo could look and found none
     * @throws TaskRecords.Unanswered when Porelo gives no answer
     */
    boolean none(String container);
}
