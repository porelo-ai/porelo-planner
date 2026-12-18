package org.fuin.porelo.planner.store;

import java.util.Set;
import org.jspecify.annotations.Nullable;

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
     * Takes a group to be written later, after every group taken before it, and answers at once;
     * its end is told where the queue keeps its groups. A queue that keeps no groups writes it at
     * once, as {@link #submit} does, and answers its outcome.
     *
     * @param group the group
     * @return its outcome when it was written on the call, or null when it waits its turn
     */
    default @Nullable CommandOutcome queue(final CommandGroup group) {
        return submit(group);
    }

    /**
     * Answers the versions a window's new save is judged on when it is taken: for an item the board
     * holds at the version the window's own last save written left of it, while the window saw it
     * before that save, that version, so the person's own earlier move is no change to refuse the
     * new one for; every other item as the window saw it. A queue that keeps no groups answers what
     * the window saw.
     *
     * @param window the window's id, empty for none
     * @param seen the versions the window saw
     * @param board the board the store holds
     * @return the versions to judge the save on
     */
    default Basis seenBy(final String window, final Basis seen, final Board board) {
        return seen;
    }

    /**
     * Writes a group as {@link #submit} does, reading nothing after one written whole: its caller
     * reads what several groups wrote once. The outcome then holds no board to answer from.
     *
     * @param group the group
     * @return its outcome
     */
    default CommandOutcome submitUnread(final CommandGroup group) {
        return submit(group);
    }

    /**
     * Reads again what groups written with {@link #submitUnread} wrote.
     *
     * @param written the ids of the items written
     * @return the board after them, or null when it could not be read: every write stands then
     */
    default @Nullable Board readAfter(final Set<String> written) {
        return null;
    }

    /**
     * The places of the saves written while their callers wait. A queue that keeps no groups has
     * nothing a save could wait behind.
     *
     * @return the turns
     */
    default SaveTurns turns() {
        return SaveTurns.NONE;
    }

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
