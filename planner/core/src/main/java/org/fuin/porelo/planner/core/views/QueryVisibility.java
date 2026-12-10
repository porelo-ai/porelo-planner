package org.fuin.porelo.planner.core.views;

import org.fuin.porelo.planner.core.work.Run;

/**
 * The one place that decides what a caller sees of the running work: a member sees every run's
 * member columns, only the owner sees the owner's columns, a non-member sees no run.
 */
final class QueryVisibility {

    private final Caller caller;
    private final Owners owners;

    QueryVisibility(final Caller caller, final Owners owners) {
        this.caller = caller;
        this.owners = owners;
    }

    /** Whether the caller sees the run at all. */
    boolean sees(final Run run) {
        return caller.member();
    }

    /** Whether the caller sees the plan, which places and names the runs: as it sees a run. */
    boolean seesPlan() {
        return caller.member();
    }

    /** Whether the caller owns the run; never asked of a run the caller does not see. */
    boolean owns(final Run run) {
        return caller.member() && owners.of(run).equals(caller.person());
    }
}
