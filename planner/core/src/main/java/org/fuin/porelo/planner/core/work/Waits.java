package org.fuin.porelo.planner.core.work;

import org.fuin.porelo.planner.core.IssuePlace;
import org.jspecify.annotations.Nullable;

/**
 * Where an issue's work waits, as a read of Porelo needs it.
 *
 * @param story the key of the issue's run, as {@link RunKeys#of} gives it
 * @param issue the issue
 * @param place the kept place
 * @param container the container of the place's last author run, or null when the run holds none
 * @param since when that run was started, or null when the run holds none
 */
public record Waits(
        String story,
        String issue,
        IssuePlace place,
        @Nullable String container,
        @Nullable String since) {}
