package org.fuin.porelo.planner.core.work;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * How far the runs have read the project's ended saves for the moves others made of their issues,
 * written with what the runs did about them, so each move is answered once, also after a stop.
 *
 * @param number the number of the last ended save read, or -1 in a record written before it was
 *     kept
 * @param waiting by the run's story, each issue moved while a save of the run was under way, with
 *     what the issue asked when the move was read; done once that save ended
 */
public record MovesRead(long number, Map<String, Map<String, Asked>> waiting) {

    /** Nothing read and nothing waiting. */
    public static final MovesRead NONE = new MovesRead(0, Map.of());

    /** A record written before the number was kept: what ended by then is not looked at. */
    public static final MovesRead UNKNOWN = new MovesRead(-1, Map.of());

    /** Copies the issues. */
    public MovesRead {
        if (number < -1) {
            throw new IllegalArgumentException("A save's number is not below 0");
        }
        final Map<String, Map<String, Asked>> kept = new LinkedHashMap<>();
        waiting.forEach((story, issues) -> kept.put(story, Map.copyOf(issues)));
        waiting = Map.copyOf(kept);
    }

    /**
     * What an issue asked the person, and whether its run was halted, when a move of it was read:
     * what it asks for anew since is not answered by that move.
     *
     * @param reason the reason, {@code NONE} for none
     * @param halted whether the run was halted
     */
    public record Asked(String reason, boolean halted) {

        /** Its story moved, not the issue: it answers nothing, and the task's work is asked of. */
        public static final Asked STORY = new Asked("STORY_MOVED", false);

        /** It may have moved by a save kept no more: judged by where it stands. */
        public static final Asked LOST = new Asked("MOVES_LOST", false);

        /** Refuses a missing reason. */
        public Asked {
            java.util.Objects.requireNonNull(reason);
        }

        /**
         * Whether no move of the issue itself was read, so nothing it asks is answered.
         *
         * @return true when only the work of its task is in question
         */
        public boolean workedOnly() {
            return equals(STORY) || equals(LOST);
        }
    }

    /**
     * The entries still waiting, as two writers of the record left them since both read it.
     *
     * @param now what stands in the record
     * @param seen what this writer read
     * @param written what this writer leaves
     * @return the further number, with the entries either added and neither took away
     */
    public static MovesRead merged(
            final MovesRead now, final MovesRead seen, final MovesRead written) {
        final Map<String, Map<String, Asked>> left = new LinkedHashMap<>();
        now.waiting()
                .forEach(
                        (story, issues) ->
                                issues.forEach(
                                        (issue, asked) -> {
                                            final boolean took =
                                                    asked.equals(entry(seen, story, issue))
                                                            && entry(written, story, issue) == null;
                                            if (!took) {
                                                put(left, story, issue, asked);
                                            }
                                        }));
        written.waiting()
                .forEach(
                        (story, issues) ->
                                issues.forEach(
                                        (issue, asked) -> {
                                            if (!asked.equals(entry(seen, story, issue))) {
                                                put(left, story, issue, asked);
                                            }
                                        }));
        return new MovesRead(Math.max(now.number(), written.number()), left);
    }

    private static @Nullable Asked entry(
            final MovesRead of, final String story, final String issue) {
        return of.waiting().getOrDefault(story, Map.of()).get(issue);
    }

    private static void put(
            final Map<String, Map<String, Asked>> into,
            final String story,
            final String issue,
            final Asked asked) {
        into.computeIfAbsent(story, _ -> new LinkedHashMap<>()).put(issue, asked);
    }
}
