package org.fuin.porelo.planner.core.views;

import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/**
 * What the views of the plans and runs read: the running work, the board read with it and what the
 * caller may see.
 *
 * @param board the board
 * @param snapshot the running work read together with the board
 * @param visibility what the caller may see
 */
record RunLookup(Board board, Snapshot snapshot, QueryVisibility visibility) {}
