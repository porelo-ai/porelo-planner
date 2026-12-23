package org.fuin.porelo.planner.store;

import org.jspecify.annotations.Nullable;

/**
 * Where a store keeps a project's stories and issues, as the window is told it.
 *
 * @param kind what keeps them
 * @param adapter the name of the adapter the tracker is reached through; null for every other kind
 * @param displayName the name of the tracker's product to show to a person, as its adapter names
 *     it; null where the adapter names none or was not asked yet, and for every other kind
 * @param items the directory a local store uses, its default included, as an absolute path; null
 *     for every other kind, and for a local store whose directories are refused
 * @param defaultItems the local store's default directory, as an absolute path; null when {@code
 *     items} is
 */
public record Tracker(
        Kind kind,
        @Nullable String adapter,
        @Nullable String displayName,
        @Nullable String items,
        @Nullable String defaultItems) {

    /** What keeps a project's stories and issues. */
    public enum Kind {
        /** A tracker the planner reads and writes through an adapter, whatever forge it is. */
        ADAPTER,
        /** A directory of this computer, which the person may choose. */
        LOCAL
    }

    /** A local store whose directories are refused: no directory is told. */
    public static final Tracker LOCAL_REFUSED = new Tracker(Kind.LOCAL, null, null, null, null);

    /**
     * Refuses an adapter's tracker without its adapter or with a directory, a local one with either
     * name, and only one of the two directories.
     */
    public Tracker {
        if ((kind == Kind.ADAPTER) != (adapter != null)
                || (kind != Kind.ADAPTER && displayName != null)) {
            throw new IllegalArgumentException("An adapter's tracker alone names its adapter");
        }
        if ((kind != Kind.LOCAL && items != null) || (items == null) != (defaultItems == null)) {
            throw new IllegalArgumentException("Only a local tracker names its directories");
        }
    }

    /**
     * A tracker reached through an adapter.
     *
     * @param adapter the adapter's name
     * @param displayName the name of the tracker's product to show, or null when none is known
     * @return the tracker
     */
    public static Tracker adapter(final String adapter, final @Nullable String displayName) {
        return new Tracker(Kind.ADAPTER, adapter, displayName, null, null);
    }

    /**
     * A directory of this computer.
     *
     * @param items the directory in use, as an absolute path
     * @param defaultItems the project's default directory, as an absolute path
     * @return the tracker
     */
    public static Tracker local(final String items, final String defaultItems) {
        return new Tracker(Kind.LOCAL, null, null, items, defaultItems);
    }
}
