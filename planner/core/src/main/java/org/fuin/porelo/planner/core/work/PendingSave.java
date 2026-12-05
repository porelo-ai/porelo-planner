package org.fuin.porelo.planner.core.work;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Writes;

/**
 * The save a run's pending mark names: only that save clears the mark, and the repair at open halts
 * a mark whose save did not end.
 *
 * @param id the save's own id; empty for a mark written before saves were named
 * @param items the issues and stories the save writes
 */
public record PendingSave(String id, List<String> items) {
    /** Copies the items. */
    public PendingSave {
        items = List.copyOf(items);
    }

    /**
     * Checks a mark as the record keeps it: a save's id, or empty only for a mark written before
     * saves were named, which names no items.
     *
     * @param mark the mark
     * @throws IllegalArgumentException when a part fails its check
     */
    public static void checked(final PendingSave mark) {
        final String id = Objects.requireNonNull(mark.id(), "a mark names its save");
        if (id.isEmpty() ? !mark.items().isEmpty() : !UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException("a mark fails its check");
        }
        // An issue's id takes a story's too, ST and a number, and a tracker reference.
        mark.items().forEach(Ids::issue);
    }

    /** The mark of one save of the given writes, under its command group's id. */
    public static PendingSave of(final String id, final Writes writes) {
        final List<String> items = new ArrayList<>(writes.issues().keySet());
        items.addAll(writes.stories().keySet());
        return new PendingSave(id, items);
    }
}
