package org.fuin.porelo.planner.core.plan;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What the runs need to write their plan's events: how events are written, how groups are placed,
 * who makes a change, the bounds a new plan starts with and where a failure is told.
 *
 * @param codec writes and reads the events and the plan's file
 * @param placements places the groups
 * @param makers names the maker of a change
 * @param rules the bounds a new plan starts with, read when one starts
 * @param ids draws a new plan's id
 * @param told takes one line when an event could not be written, so the board goes on as today
 */
public record PlanSetup(
        PlanCodec codec,
        PlanPlacements placements,
        PlanMakers makers,
        Supplier<PlanRules> rules,
        Supplier<String> ids,
        Consumer<String> told) {

    /**
     * A setup with the given placements, the work rules' bounds and random ids.
     *
     * @param codec writes and reads the events and the plan's file
     * @param placements places the groups
     * @param makers names the maker of a change
     * @param rules the bounds a new plan starts with
     * @param told takes one line per failure
     * @return the setup
     */
    public static PlanSetup of(
            final PlanCodec codec,
            final PlanPlacements placements,
            final PlanMakers makers,
            final Supplier<PlanRules> rules,
            final Consumer<String> told) {
        return new PlanSetup(
                codec, placements, makers, rules, () -> UUID.randomUUID().toString(), told);
    }
}
