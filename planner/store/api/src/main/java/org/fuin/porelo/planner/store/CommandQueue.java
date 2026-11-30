package org.fuin.porelo.planner.store;

/** Takes the command groups of one project's saves and answers what became of each. */
public interface CommandQueue {

    /**
     * Writes a group's commands in order, stopping at the first refused.
     *
     * @param group the group
     * @return its outcome
     */
    CommandOutcome submit(CommandGroup group);

    /**
     * Gives up a group refused before any of it was sent again, whose caller judges what of it does
     * not stand anew and sends that in a group of its own: nothing of it is kept for the owner
     * account, so no copy of a command is sent later beside the one sent again. A queue that keeps
     * nothing has nothing to give up.
     *
     * @param group the group's id, as it was submitted and answered
     */
    default void forget(final String group) {}
}
