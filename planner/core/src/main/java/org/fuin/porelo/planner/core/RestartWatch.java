package org.fuin.porelo.planner.core;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Tells a service planner when it must end so its unit starts it anew: its executable was replaced,
 * or the limits line porelod gave and the planner keeps changed while the planner runs on that
 * line. It only judges; the caller ends the planner between two steps of its work.
 */
public final class RestartWatch {

    /** The exit code the planner ends with for a restart; its unit restarts the planner on it. */
    public static final int EXIT_CODE = 3;

    /** What the watch judged. */
    public sealed interface Decision {
        /** Nothing changed, or a change has not settled yet. */
        record Stay() implements Decision {}

        /**
         * The planner ends.
         *
         * @param reason why, in a sentence for the log
         */
        record Restart(String reason) implements Decision {}
    }

    private final Supplier<Optional<String>> executable;
    private final Supplier<Optional<String>> limits;
    private final boolean followsLimits;
    private final Optional<String> startedExecutable;
    private final Optional<String> startedLimits;
    private Optional<String> pending = Optional.empty();

    /**
     * Takes what the planner started with.
     *
     * @param executable the executable's stamp (such as size and time), empty while it cannot be
     *     read
     * @param limits the kept limits line, empty while none is kept or it cannot be read
     * @param running the limits line the planner runs on
     * @param followsLimits whether the planner runs on the kept line, so a change of it matters
     */
    public RestartWatch(
            final Supplier<Optional<String>> executable,
            final Supplier<Optional<String>> limits,
            final String running,
            final boolean followsLimits) {
        this.executable = executable;
        this.limits = limits;
        this.followsLimits = followsLimits;
        this.startedExecutable = executable.get();
        // The line it runs on, not the kept one: a first start keeps none yet, and keeping
        // porelod's first line is no change when the planner already runs on it.
        this.startedLimits = Optional.of(running);
    }

    /**
     * Judges the executable and the kept line now. A changed limits line ends the planner at once;
     * a changed executable only when two checks in a row see the same new stamp, so a file still
     * being written, or one briefly gone, never ends it.
     *
     * @return the decision
     */
    public synchronized Decision check() {
        if (followsLimits) {
            final Optional<String> line = limits.get();
            if (line.isPresent() && !line.equals(startedLimits)) {
                return new Decision.Restart(
                        "The limits line porelod gave changed, so the planner starts anew with it.");
            }
        }
        final Optional<String> now = executable.get();
        if (startedExecutable.isEmpty() || now.isEmpty() || now.equals(startedExecutable)) {
            pending = Optional.empty();
            return new Decision.Stay();
        }
        if (now.equals(pending)) {
            return new Decision.Restart(
                    "The planner's executable was replaced, so the planner starts anew with it.");
        }
        pending = now;
        return new Decision.Stay();
    }
}
