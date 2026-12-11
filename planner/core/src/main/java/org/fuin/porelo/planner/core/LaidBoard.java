package org.fuin.porelo.planner.core;

import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.store.Board;

/**
 * Lays a window's saves still to be written on a board the store holds, so a preview and its save
 * are judged on the board the window shows, and names the version a preview's digest covers of an
 * item the window's own saves write: one such save landing between a preview and its save then
 * changes no digest, while another writer's change still does.
 */
@FunctionalInterface
public interface LaidBoard extends UnaryOperator<Board> {

    /** Lays nothing and names each version as the board holds it. */
    LaidBoard NONE = board -> board;

    /**
     * The version a preview's digest covers of an item.
     *
     * @param item the item's id
     * @param version its version on the board
     * @return the version the digest covers; the board's for an item no save of the window writes
     */
    default String version(final String item, final String version) {
        return version;
    }
}
