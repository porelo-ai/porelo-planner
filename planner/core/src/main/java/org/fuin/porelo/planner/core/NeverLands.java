package org.fuin.porelo.planner.core;

import java.time.Instant;
import org.fuin.porelo.planner.store.Role;
import org.jspecify.annotations.Nullable;

/**
 * Tells whether the work of an ended offer that waits for its landing never will land, so the
 * follower stops reading Porelo's records for it.
 */
public final class NeverLands {

    private NeverLands() {}

    /**
     * Why an ended offer's work will not land, or null while it still may.
     *
     * @param record Porelo's record of the offer's task in a read that covered the offer's start,
     *     or null where that read holds none
     * @param readSince where the read began
     * @param offerStart when the offer's run or the offer itself began
     * @return the reason in plain words, or null
     */
    public static @Nullable String why(
            final @Nullable TaskRecord record, final Instant readSince, final Instant offerStart) {
        if (record == null) {
            // A record Porelo's read covering the start does not hold is gone, not yet written.
            return readSince.isBefore(offerStart)
                    ? "Porelo no longer holds its task's record, so its landing cannot be told."
                    : null;
        }
        final TaskRecord.End end = record.end();
        if (end == null) {
            return null;
        }
        if (end != TaskRecord.End.DONE) {
            return "Its task ended "
                    + end.name().toLowerCase(java.util.Locale.ROOT)
                    + ", so its work never lands.";
        }
        // A task with a gate of its own may keep its push there after its readers ended, so only
        // one without lands nothing.
        final TaskRecord.Closing closing = record.closing();
        final Role.Workspace workspace = record.workspace();
        return closing != null
                        && closing.landed().isEmpty()
                        && workspace != null
                        && workspace != Role.Workspace.OWN
                ? "Its task ended with no gate of its own, so its work never lands."
                : null;
    }
}
