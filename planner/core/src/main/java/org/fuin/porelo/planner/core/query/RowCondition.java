package org.fuin.porelo.planner.core.query;

import org.jspecify.annotations.Nullable;

/** A condition bound to a view's columns, tested against one row. */
@FunctionalInterface
interface RowCondition {

    Truth test(@Nullable Object[] row);
}
