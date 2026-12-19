package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Saves a task's refused event again through the run, and drops the refused save's group from the
 * project's held saves once the run no longer keeps the event under it: saved again, refused again
 * under a new group, or saved meanwhile by the task's repeated report. Only a group the store
 * refused before writing anything leaves the outbox, so nothing that may stand in part is lost.
 */
final class OutboxResave {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxResave.class);

    private final RefusedEventResave runs;
    private final HeldSaves saves;

    /**
     * Saves through the runs given, beside the project's held saves.
     *
     * @param runs the project's runs
     * @param saves the project's held saves
     */
    OutboxResave(final RefusedEventResave runs, final HeldSaves saves) {
        this.runs = runs;
        this.saves = saves;
    }

    /**
     * Saves the event again whose save was refused under a group.
     *
     * @param group the refused save's id
     * @return the board after the save
     */
    Board resave(final String group) {
        boolean saved = false;
        try {
            final Board board = runs.resave(group, saves::refusedUnwritten);
            saved = true;
            return board;
        } finally {
            // The old group goes once the event is saved, or once the group its refusal names now
            // stands in the file, so the file keeps exactly one group for a kept event.
            if (!runs.resavable(group)
                    && saves.refusedUnwritten(group)
                    && (saved || keptElsewhere(group))) {
                try {
                    saves.drop(group);
                    LOG.info("The refused group {} left the outbox", LogText.of(group));
                } catch (final RuntimeException kept) {
                    // The run's answer stands; the group stays refused in the file, where it
                    // writes nothing, and the owner account sees it.
                    LOG.warn(
                            "The refused group {} could not leave the outbox: {}",
                            LogText.of(group),
                            LogText.of(String.valueOf(kept.getMessage())));
                }
            }
        }
    }

    /** Whether the event's refusal names another group of the story that stands in the file. */
    private boolean keptElsewhere(final String group) {
        return saves.groups().stream()
                .filter(each -> !each.earlier() && each.settles())
                .map(CommandOutbox.Group::id)
                .filter(id -> !id.equals(group))
                .anyMatch(id -> saves.refusedUnwritten(id) && runs.resavable(id));
    }
}
