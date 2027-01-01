package org.fuin.porelo.planner.core.plan;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The plan's file: the plan and the revisions it took from its log, and what the person keeps
 * beside the plan, which is no change of it and so has no event.
 *
 * @param taken the last revision applied
 * @param oldest the oldest revision the log keeps
 * @param plan the plan
 * @param variants the plan's variants, none once it ended
 * @param readTo the last revision the person marked as read, or null while they marked none
 */
public record PlanFile(
        long taken, long oldest, Plan plan, List<PlanVariant> variants, @Nullable Long readTo) {

    /**
     * The file's version. It rises with every change of the members the file holds, and the codec
     * then takes a step from the version before.
     */
    public static final int VERSION = 3;

    /** Keeps the variants, and drops them with their plan's end. */
    public PlanFile {
        variants = plan.state() == PlanState.ENDED ? List.of() : List.copyOf(variants);
    }

    /**
     * The file of a plan beside which nothing is kept.
     *
     * @param taken the last revision applied
     * @param oldest the oldest revision the log keeps
     * @param plan the plan
     */
    public PlanFile(final long taken, final long oldest, final Plan plan) {
        this(taken, oldest, plan, List.of(), null);
    }

    /**
     * This file with other variants.
     *
     * @param kept the variants
     * @return the file
     */
    public PlanFile withVariants(final List<PlanVariant> kept) {
        return new PlanFile(taken, oldest, plan, kept, readTo);
    }

    /**
     * This file with the person's read mark.
     *
     * @param revision the last revision marked as read
     * @return the file
     */
    public PlanFile withReadTo(final long revision) {
        return new PlanFile(taken, oldest, plan, variants, revision);
    }
}
