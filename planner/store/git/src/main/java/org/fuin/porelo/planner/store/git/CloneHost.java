package org.fuin.porelo.planner.store.git;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** The host of the central a Git call reaches, and nothing else of its address. */
final class CloneHost {

    private static final Pattern NAMED =
            Pattern.compile(
                    "(?:https://|ssh://(?:[A-Za-z0-9._-]+@)?|[A-Za-z0-9._-]+@(?=[^/]*:))"
                            + "([A-Za-z0-9](?:[A-Za-z0-9.-]{0,252}[A-Za-z0-9])?)[:/].*");

    private CloneHost() {}

    /**
     * Finds the host.
     *
     * @param arguments the call's line
     * @return the host of its one argument that is a clone URL, or null for a call that reaches
     *     none
     */
    static @Nullable String named(final List<String> arguments) {
        for (final String argument : arguments) {
            final Matcher named = NAMED.matcher(argument);
            if (named.matches()) {
                return named.group(1);
            }
        }
        return null;
    }
}
