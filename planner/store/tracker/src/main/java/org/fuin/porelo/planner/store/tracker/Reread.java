package org.fuin.porelo.planner.store.tracker;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;

/**
 * What a read by id after a save or a look found on the tracker, apart from the board it is laid
 * onto, so it can be laid onto the newest board held without asking the tracker again.
 *
 * @param read what the items were read with
 * @param whole a board read whole that replaces the board held, or null for a delta
 * @param put the items read, by their item ids, as the tracker gave them
 * @param issues the node ids of the issues read; each one's item on the board is replaced or gone
 * @param archived each item's archived flag as a look's list showed it, by the items' ids
 * @param waits the waits read for the issues read
 * @param named the issues a read by name answered, by their node ids, as the tracker gave them,
 *     which the reader holds for a save's expectations once the read is laid; null for what no read
 *     by name gave
 */
record Reread(
        ProjectConfig read,
        @Nullable Snapshot whole,
        Map<String, BoardModel.ProjectItem> put,
        Set<String> issues,
        Map<String, Boolean> archived,
        Map<String, Waited> waits,
        @Nullable Map<String, Issue> named) {

    /** Copies the parts. */
    Reread {
        put = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(put));
        issues = Set.copyOf(issues);
        archived = Map.copyOf(archived);
        waits = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(waits));
        named =
                named == null
                        ? null
                        : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(named));
    }

    /**
     * What no read by name gave: the items held over a list, or waits.
     *
     * @param read what the items were read with
     * @param put the items, by their item ids
     * @param issues the node ids of the issues whose items are replaced or gone
     * @param archived each item's archived flag, by the items' ids
     * @param waits the waits
     */
    Reread(
            final ProjectConfig read,
            final Map<String, BoardModel.ProjectItem> put,
            final Set<String> issues,
            final Map<String, Boolean> archived,
            final Map<String, Waited> waits) {
        this(read, null, put, issues, archived, waits, null);
    }

    /**
     * A board read whole, which replaces the board held as it is.
     *
     * @param board the board
     * @return the reread
     */
    static Reread whole(final Snapshot board) {
        return new Reread(board.config(), board, Map.of(), Set.of(), Map.of(), Map.of(), null);
    }

    /**
     * What was read, less the issues given, which keep the board's value.
     *
     * @param kept the node ids of the issues to leave out
     * @return the delta without them
     */
    Reread without(final Set<String> kept) {
        if (kept.isEmpty()) {
            return this;
        }
        final Map<String, BoardModel.ProjectItem> left = new LinkedHashMap<>();
        put.forEach(
                (id, item) -> {
                    final BoardModel.BoardIssue issue = item.issue();
                    if (issue == null || !kept.contains(issue.id())) {
                        left.put(id, item);
                    }
                });
        final Set<String> laid = new LinkedHashSet<>(issues);
        laid.removeAll(kept);
        // An issue left out is not held from this read either, not even as one it names.
        final Map<String, Issue> held = named == null ? null : new LinkedHashMap<>(named);
        if (held != null) {
            held.keySet().removeAll(kept);
        }
        return new Reread(read, null, left, laid, archived, waits, held);
    }

    /**
     * The items this read puts onto a board or takes off it.
     *
     * @param base the board it is laid onto
     * @return their ids
     */
    Set<String> items(final Snapshot base) {
        final Set<String> items = new LinkedHashSet<>(put.keySet());
        base.raw()
                .forEach(
                        (id, item) -> {
                            final BoardModel.BoardIssue issue = item.issue();
                            if (issue != null && issues.contains(issue.id())) {
                                items.add(id);
                            }
                        });
        return items;
    }
}
