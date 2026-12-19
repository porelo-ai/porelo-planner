package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.git.ScrubbedText;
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

    /** The most causes the line names, outermost first. */
    private static final int CAUSES = 4;

    /** The most frames of the innermost cause the line names. */
    private static final int FRAMES = 8;

    private UnforeseenLog() {}

    /**
     * Logs what broke a save as one warning, unless it was logged before.
     *
     * @param log the log of the class that met it
     * @param project the save's project, safe to log
     * @param save the save's id, safe to log
     * @param failure what broke it
     */
    static void save(
            final Logger log, final String project, final String save, final Throwable failure) {
        if (!LOGGED.add(failure)) {
            return;
        }
        final List<Object> values = new ArrayList<>(List.of(save, project));
        final StringBuilder format =
                new StringBuilder("The save {} of project {} failed for a reason nobody foresaw: ");
        chain(failure, format, values);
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

    /**
     * Appends a fault's cause chain to a log line: each cause's class and scrubbed words, and the
     * first frames where the innermost was thrown, never a trace.
     */
    static void chain(
            final Throwable fault, final StringBuilder format, final List<Object> values) {
        final List<Throwable> chain = new java.util.ArrayList<>();
        final java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable each = fault; each != null && seen.add(each); each = each.getCause()) {
            chain.add(each);
        }
        format.append("{}");
        for (int i = 0; i < Math.min(chain.size(), CAUSES); i++) {
            if (i > 0) {
                format.append("; caused by {}");
            }
            final Throwable cause = chain.get(i);
            values.add(
                    LogText.of(
                            simpleName(cause.getClass().getName())
                                    + ": "
                                    + ScrubbedText.of(cause.getMessage())));
        }
        final StackTraceElement[] frames = chain.getLast().getStackTrace();
        if (frames.length == 0) {
            // A trace left out, as some throwables do to save its cost, says so.
            format.append("; no frames");
            return;
        }
        format.append("; at {}");
        values.add(
                LogText.of(
                        java.util.Arrays.stream(frames)
                                .limit(FRAMES)
                                .map(
                                        frame ->
                                                simpleName(frame.getClassName())
                                                        + "."
                                                        + frame.getMethodName()
                                                        + ":"
                                                        + frame.getLineNumber())
                                .collect(java.util.stream.Collectors.joining(", "))));
    }

    /** A class's name without its package, an inner or a hidden class's name kept whole. */
    private static String simpleName(final String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }
}
