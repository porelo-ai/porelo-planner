package org.fuin.porelo.planner.app;

import java.net.URI;
import org.jspecify.annotations.Nullable;

/** Values of the planner's own records in the form the answers' records take them. */
final class AnswerValues {

    private AnswerValues() {}

    /**
     * Widens a number that may be left out.
     *
     * @param number the number, or null
     * @return the same number, or null
     */
    static @Nullable Long whole(final @Nullable Integer number) {
        return number == null ? null : Long.valueOf(number);
    }

    /**
     * Writes an address that may be left out.
     *
     * @param address the address, or null
     * @return its text, or null
     */
    static @Nullable String text(final @Nullable URI address) {
        return address == null ? null : address.toString();
    }
}
