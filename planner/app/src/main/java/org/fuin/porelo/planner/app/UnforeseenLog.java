package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;

/**
 * Logs a failure nobody foresaw once, with its class, its scrubbed words and where it was thrown,
 * wherever it passes first: a save tells it with its id, so the call that answers the save's
 * failure logs it no second time.
 */
final class UnforeseenLog {

    /** The failures logged, as long as they are still passed on. */
    private static final Set<Throwable> LOGGED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private UnforeseenLog() {}

    /**
     * Logs what broke a save as one warning, unless it was logged before.
     *
     * @param log the log of the class that met it
     * @param project the save's project
     * @param save the save's id
     * @param failure what broke it
     */
    static void save(
            final Logger log, final String project, final String save, final Throwable failure) {
        if (!LOGGED.add(failure)) {
            return;
        }
        final List<Object> values = new ArrayList<>(List.of(LogText.of(save), LogText.of(project)));
        final StringBuilder format =
                new StringBuilder("The save {} of project {} failed for a reason nobody foresaw: ");
        Problems.chain(failure, format, values);
        log.warn(format.toString(), values.toArray());
    }

    /**
     * Tells whether a failure was logged with its save already.
     *
     * @param failure the failure
     * @return whether it was
     */
    static boolean logged(final Throwable failure) {
        return LOGGED.contains(failure);
    }
}
