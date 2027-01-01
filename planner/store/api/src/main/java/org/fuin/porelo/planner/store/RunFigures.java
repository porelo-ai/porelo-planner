package org.fuin.porelo.planner.store;

import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What one run of a Porelo task took of one issue it worked. A store adds it to the issue once,
 * however often it is sent, and works the run's tokens out of the task's count and what the issue
 * was given of it before.
 *
 * @param task Porelo's id of the task joined with its first start, which tells two tasks of one id
 *     apart
 * @param run which run of the task ended, from 1
 * @param minutes this issue's minutes of the run, or null when they are not known
 * @param from where this issue's part of the run begins, from 0
 * @param to where its part ends, at most 1; the issues of one run lie side by side from 0 to 1, so
 *     their rounded parts add up to the whole
 * @param taskTokens the new tokens of the task over all its runs so far, or null when they are not
 *     known
 */
public record RunFigures(
        String task,
        int run,
        @Nullable Double minutes,
        double from,
        double to,
        @Nullable Long taskTokens) {

    /** The most tokens a task may have taken: the largest count JSON carries exactly. */
    public static final long MOST_TOKENS = 9_007_199_254_740_991L;

    private static final Pattern TASK = Pattern.compile("[A-Za-z0-9._:/-]{1,200}");

    /** Refuses a value a store could not keep or add, which would spoil the issue's sums. */
    public RunFigures {
        if (!TASK.matcher(task).matches()) {
            throw new IllegalArgumentException("A run's figures name their task");
        }
        if (run < 1) {
            throw new IllegalArgumentException("A task's runs are counted from 1");
        }
        if (minutes != null && !(minutes >= 0 && minutes <= StageEntry.MOST_MINUTES)) {
            throw new IllegalArgumentException(
                    "A run's minutes are not between 0 and " + StageEntry.MOST_MINUTES);
        }
        if (!(from >= 0 && from <= to && to <= 1)) {
            throw new IllegalArgumentException("An issue's part of a run lies between 0 and 1");
        }
        if (taskTokens != null && (taskTokens < 0 || taskTokens > MOST_TOKENS)) {
            throw new IllegalArgumentException(
                    "A task's tokens are not between 0 and " + MOST_TOKENS);
        }
    }
}
