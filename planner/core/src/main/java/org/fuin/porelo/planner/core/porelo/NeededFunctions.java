package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The functions of Porelo's daemon the planner's runs need, by the names of the daemon's contract:
 * the one list a release, an order and each pass of the offers are judged by.
 */
public final class NeededFunctions {

    /** What no run goes without: its start, its follow, its keys, its gate and its reports. */
    public static final List<String> EVERY_RUN =
            List.of(
                    "TaskControl",
                    "TaskReports",
                    "TaskHistory",
                    "TaskCertificates",
                    "Projects",
                    "Gate",
                    "Machine");

    /** What a start that names a conversation needs too. */
    public static final String CONVERSATION = "Messaging";

    /** What a start that gives its task files needs too. */
    public static final String FILES = "TaskFiles";

    private NeededFunctions() {}

    /**
     * The needed functions Porelo does not offer.
     *
     * @param offered what Porelo offers, or null where it did not say, which lacks nothing
     * @param conversation whether a start names a conversation
     * @param files whether a start gives files
     * @return each missing function once, in the list's order
     */
    public static List<String> missing(
            final @Nullable Set<String> offered, final boolean conversation, final boolean files) {
        if (offered == null) {
            return List.of();
        }
        final List<String> needed = new ArrayList<>(EVERY_RUN);
        if (conversation) {
            needed.add(CONVERSATION);
        }
        if (files) {
            needed.add(FILES);
        }
        needed.removeIf(offered::contains);
        return List.copyOf(needed);
    }

    /**
     * Two lists of missing functions as one.
     *
     * @param some missing functions
     * @param more missing functions
     * @return each once, in the list's order
     */
    static List<String> together(final List<String> some, final List<String> more) {
        final Set<String> all = new LinkedHashSet<>(some);
        all.addAll(more);
        final List<String> ordered = new ArrayList<>(EVERY_RUN);
        ordered.add(CONVERSATION);
        ordered.add(FILES);
        ordered.retainAll(all);
        return List.copyOf(ordered);
    }

    /**
     * Whether no start at all is possible, rather than only those that name a conversation or give
     * files.
     *
     * @param missing the missing functions
     * @return true where a function every run needs is among them
     */
    static boolean stopEveryStart(final List<String> missing) {
        return missing.stream().anyMatch(EVERY_RUN::contains);
    }

    /**
     * The missing functions as the person reads them.
     *
     * @param missing the missing functions, at least one
     * @return the sentence naming each
     */
    public static String words(final List<String> missing) {
        return "This machine's Porelo does not offer what the work needs: "
                + String.join(", ", missing)
                + ".";
    }
}
