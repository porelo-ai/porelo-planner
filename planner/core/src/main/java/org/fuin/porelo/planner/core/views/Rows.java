package org.fuin.porelo.planner.core.views;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.jspecify.annotations.Nullable;

/** Small helpers every view's rows share. */
final class Rows {

    private Rows() {}

    static Column column(
            final String name, final Type type, final boolean nullable, final String description) {
        return new Column(name, type, nullable, description);
    }

    /** Marks model references explicitly so a column's name never decides its ordering. */
    static Column reference(final String name, final boolean nullable, final String description) {
        return new Column(name, Type.STRING, nullable, description, true);
    }

    static @Nullable Object[] row(final @Nullable Object... cells) {
        return cells;
    }

    static @Nullable Object decimal(final @Nullable Double value) {
        return value;
    }

    static @Nullable Instant time(final @Nullable String text) {
        if (text == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (final DateTimeParseException failure) {
            return null;
        }
    }

    static List<@Nullable Object[]> list() {
        return new ArrayList<>();
    }
}
