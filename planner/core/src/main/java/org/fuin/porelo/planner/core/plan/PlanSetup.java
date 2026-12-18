package org.fuin.porelo.planner.core.plan;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.porelo.Installation;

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
 * @param installation the current installation fact, read at each write and offer pass
 * @param host the planner's own opaque host id, which a plan's issues carry in their field {@code
 *     Plan} beside the plan's id; never a host name
 */
public record PlanSetup(
        PlanCodec codec,
        PlanPlacements placements,
        PlanMakers makers,
        Supplier<PlanRules> rules,
        Supplier<String> ids,
        Consumer<String> told,
        Installation installation,
        String host) {

    /**
     * Refuses a host id that is blank, has blanks at its ends or holds the separator '/': no plan
     * may be marked without the planner's own, nor with one that would read back as another.
     */
    public PlanSetup {
        if (!PlanMark.kept(host)) {
            throw new IllegalArgumentException(
                    "A plan's setup names the planner's host id, not blank, without blanks at its"
                            + " ends and without '/'");
        }
    }

    /**
     * A setup whose caller already requires the Matrix homeserver.
     *
     * @param codec writes and reads the events and the plan's file
     * @param placements places the groups
     * @param makers names the maker of a change
     * @param rules the bounds a new plan starts with
     * @param ids draws a new plan's id
     * @param told takes one line per failure
     * @param host the planner's own host id
     */
    public PlanSetup(
            final PlanCodec codec,
            final PlanPlacements placements,
            final PlanMakers makers,
            final Supplier<PlanRules> rules,
            final Supplier<String> ids,
            final Consumer<String> told,
            final String host) {
        this(codec, placements, makers, rules, ids, told, Installation.READY, host);
    }

    /**
     * A setup with the given placements, the work rules' bounds and random ids.
     *
     * @param codec writes and reads the events and the plan's file
     * @param placements places the groups
     * @param makers names the maker of a change
     * @param rules the bounds a new plan starts with
     * @param told takes one line per failure
     * @param host the planner's own host id
     * @return the setup
     */
    public static PlanSetup of(
            final PlanCodec codec,
            final PlanPlacements placements,
            final PlanMakers makers,
            final Supplier<PlanRules> rules,
            final Consumer<String> told,
            final String host) {
        return new PlanSetup(
                codec, placements, makers, rules, () -> UUID.randomUUID().toString(), told, host);
    }

    /**
     * A setup with an installation reader and random plan ids.
     *
     * @param codec writes and reads the plan
     * @param placements places its groups
     * @param makers attributes its writes
     * @param rules the work rules' plan bounds
     * @param told takes one line per failure
     * @param installation the current installation fact
     * @param host the planner's own host id
     * @return the setup
     */
    public static PlanSetup of(
            final PlanCodec codec,
            final PlanPlacements placements,
            final PlanMakers makers,
            final Supplier<PlanRules> rules,
            final Consumer<String> told,
            final Installation installation,
            final String host) {
        return new PlanSetup(
                codec,
                placements,
                makers,
                rules,
                () -> UUID.randomUUID().toString(),
                told,
                installation,
                host);
    }
}
