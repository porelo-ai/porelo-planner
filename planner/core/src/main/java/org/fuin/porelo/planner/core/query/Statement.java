package org.fuin.porelo.planner.core.query;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** A parsed statement. */
sealed interface Statement {

    record Select(List<Name> columns, Name view, @Nullable Condition where, List<Key> order)
            implements Statement {}

    record Key(Name column, boolean descending) {}

    record ShowViews() implements Statement {}

    record ShowColumns(Name view) implements Statement {}
}
