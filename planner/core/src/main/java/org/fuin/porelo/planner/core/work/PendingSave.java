package org.fuin.porelo.planner.core.work;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The save a run's pending mark names: only that save clears the mark, and the repair at open halts
 * a mark whose save did not end.
 *
 * @param id the save's own id; empty for a mark written before saves were named
 * @param items the issues and stories the save writes
 * @param take the take the save writes before an offer's start, or null for any other save: the run
 *     holds what any other save leaves, and a take's only once it is written
 */
public record PendingSave(String id, List<String> items, @Nullable Taking take) {
    /** Copies the items. */
    public PendingSave {
        items = List.copyOf(items);
    }

    /**
     * The mark of a save that is no take.
     *
     * @param id the save's own id
     * @param items the issues and stories the save writes
     */
    public PendingSave(final String id, final List<String> items) {
        this(id, items, null);
    }

    /**
     * A take under way, with what its offer keeps once it stands.
     *
     * @param offer the id of the offer whose issues it takes
     * @param from each issue it moves, with the state it comes from, in the order moved
     */
    public record Taking(String offer, Map<String, String> from) {
        /** Keeps the issues in the order they are moved, immutable. */
        public Taking {
            from = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(from));
        }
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
        final Taking take = mark.take();
        if (take != null) {
            take.from().keySet().forEach(Ids::issue);
            if (id.isEmpty()
                    || !UUID.fromString(take.offer()).toString().equals(take.offer())
                    || take.from().isEmpty()
                    || take.from().values().stream()
                            .anyMatch(state -> state.isBlank() || state.length() > 200)) {
                throw new IllegalArgumentException("a mark fails its check");
            }
        }
    }

    /** The mark of one save of the given writes, under its command group's id. */
    public static PendingSave of(final String id, final Writes writes) {
        final List<String> items = new ArrayList<>(writes.issues().keySet());
        items.addAll(writes.stories().keySet());
        return new PendingSave(id, items);
    }

    /**
     * The same mark, of a take.
     *
     * @param offer the id of the offer whose issues it takes
     * @param from each issue it moves, with the state it comes from
     * @return the mark
     */
    public PendingSave taking(final String offer, final Map<String, String> from) {
        return new PendingSave(id, items, new Taking(offer, from));
    }
}
