package org.fuin.porelo.planner.core;

import java.util.function.Predicate;
import org.fuin.porelo.planner.store.Board;

/**
 * Saves again, for the owner account, a task's event the store refused before it wrote anything:
 * the event stands kept with its refusal under Needs you, the run not halted, and its save is named
 * by the id of the command group the refusal kept.
 */
public interface RefusedEventResave extends OwnerResave {

    /**
     * Tells whether a story's run keeps an event the store refused before writing, under the group
     * named, with the run not halted and no save of it in flight.
     *
     * @param group the id of the refused save's command group
     * @return true when the event can be saved again
     */
    @Override
    boolean resavable(String group);

    /**
     * Saves the kept event again, on the board as it stands now, as the task's identical repeated
     * report does: once per offer and fingerprint, a save that stands clearing the refusal. An
     * event already saved, by an earlier resave or a repeated report, is saved no second time and
     * refused.
     *
     * @param group the id of the refused save's command group
     * @return the board after the save
     * @throws WorkRefusal {@code RunChanged} when no run keeps an event refused under the group, or
     *     the work's refusal of the event judged again
     * @throws org.fuin.porelo.planner.store.StoreException the store's refusal as it gave it; one
     *     given before writing keeps the event under Needs you, under the new save's group
     */
    @Override
    Board resave(String group);

    /**
     * Saves the kept event again as {@link #resave(String)} does; when the new save is refused
     * before writing and the outbox keeps no group of it, the refusal names the group named again,
     * which still stands for it.
     *
     * @param group the id of the refused save's command group
     * @param stands tells whether the outbox keeps a group, by its id, refused before writing
     * @return the board after the save
     */
    default Board resave(final String group, final Predicate<String> stands) {
        return resave(group);
    }
}
