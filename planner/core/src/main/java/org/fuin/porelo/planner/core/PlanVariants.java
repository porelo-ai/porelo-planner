package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanPlacements;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.jspecify.annotations.Nullable;

/**
 * The rules of the variants a plan keeps: their names, how many and how long they may be, what one
 * holds and what taking one over changes. {@link Plans} reads and writes them.
 */
public final class PlanVariants {

    /** The most variants a plan keeps. */
    public static final int MOST = 10;

    /** The most bytes a variant takes in the plan's file. */
    static final int MOST_BYTES = 64 * 1024;

    /** The member of an INPUT_CHANGED event that names the variant taken over. */
    static final String VARIANT = "variant";

    private PlanVariants() {}

    /**
     * A variant's name as given, its blanks at the ends taken off; the rules are a plan name's.
     *
     * @param given the name given
     * @param project the project's name, for a refusal
     * @return the name kept
     * @throws WorkRefusal {@code InvalidInput} for a name outside the rules
     */
    public static String name(final String given, final String project) {
        final @Nullable String kept = PlanFold.checkedName(given);
        if (kept == null) {
            throw WorkRefusal.invalidInput(
                    project, "A variant's name is 1 to 120 characters on one line.", null);
        }
        return kept;
    }

    /**
     * The variant of a name.
     *
     * @param variants the variants kept
     * @param name the name
     * @return the variant, or null for none
     */
    public static @Nullable PlanVariant find(final List<PlanVariant> variants, final String name) {
        return variants.stream().filter(each -> each.name().equals(name)).findFirst().orElse(null);
    }

    /**
     * A variant of what a plan is with the inputs placed.
     *
     * @param name its name
     * @param at when it was computed
     * @param placed the plan with the inputs and the placements they give
     * @param schedule what the inputs give, with the estimates it was computed with
     * @return the variant
     */
    static PlanVariant of(
            final String name,
            final Instant at,
            final Plan placed,
            final PlanPlacements.Schedule schedule) {
        final Inputs inputs = placed.inputs();
        final Bounds bounds = placed.bounds();
        final Map<String, PlanVariant.Ends> ends = new LinkedHashMap<>();
        for (final String run : placed.scope().storiesThenAlone()) {
            final @Nullable Forecast forecast = placed.forecasts().get(run);
            final boolean alone = placed.scope().noStory(run);
            // Without a forecast the plan's end stands for it, as every answer of a plan has it.
            ends.put(
                    run,
                    forecast == null
                            ? new PlanVariant.Ends(bounds.end(), null, alone)
                            : new PlanVariant.Ends(
                                    forecast.endByEstimates(),
                                    // Without the velocity it is the running plan's, not theirs.
                                    schedule.velocityRead()
                                            ? forecast.endWithEveryIssueAtP80()
                                            : null,
                                    alone));
        }
        // Each member as it stands, an empty one too: left out it would later stand for whatever
        // the plan has then.
        return new PlanVariant(
                name,
                at,
                placed.revision(),
                new InputsChange(
                        inputs.order(),
                        // Never what the assistant put in force below them.
                        inputs.person().subAgents(),
                        inputs.person().wip(),
                        bounds.end(),
                        bounds.tokens(),
                        bounds.perModel(),
                        bounds.storyBounds()),
                schedule.estimates(),
                ends,
                placed.calibration());
    }

    /**
     * Whether a variant kept holds the same inputs, computed at the same revision, as another.
     *
     * @param kept the variant kept
     * @param other the other
     * @return true when keeping the other would change nothing
     */
    public static boolean same(final PlanVariant kept, final PlanVariant other) {
        return kept.revision() == other.revision() && kept.inputs().equals(other.inputs());
    }

    /**
     * The variants with one more, in place of the one of its name.
     *
     * @param variants the variants kept
     * @param made the further one
     * @param size its bytes in the plan's file
     * @param project the project's name, for a refusal
     * @return the variants to keep
     * @throws WorkRefusal {@code VariantTooLarge} or {@code VariantLimit}
     */
    public static List<PlanVariant> with(
            final List<PlanVariant> variants,
            final PlanVariant made,
            final int size,
            final String project) {
        if (size > MOST_BYTES) {
            throw WorkRefusal.variantTooLarge(project, MOST_BYTES);
        }
        final List<PlanVariant> kept = new ArrayList<>(PlanVariant.without(variants, made.name()));
        if (kept.size() >= MOST) {
            throw WorkRefusal.variantLimit(project, MOST);
        }
        kept.add(made);
        return kept;
    }

    /**
     * What taking a variant over changes: its members that differ from the plan's own, without the
     * issues, stories and lanes the plan no longer has, and with what the plan holds for those the
     * variant does not know.
     *
     * @param plan the plan as it stands
     * @param lanes the lanes it knows
     * @param variant the variant
     * @param now the time its end is judged by
     * @param project the project's name, for a refusal
     * @return the change
     */
    static InputsChange differing(
            final Plan plan,
            final Set<String> lanes,
            final PlanVariant variant,
            final Instant now,
            final String project) {
        final InputsChange given = variant.inputs();
        final Inputs inputs = plan.inputs();
        final Bounds bounds = plan.bounds();
        final @Nullable Instant end = other(given.end(), bounds.end());
        if (end != null && !end.isAfter(now)) {
            // It would end the plan at once, and every variant with it.
            throw WorkRefusal.invalidInput(
                    project,
                    "The end of the variant \"" + variant.name() + "\", " + end + ", has passed.",
                    null);
        }
        final Predicate<String> issue = plan.scope()::holds;
        final Predicate<String> story = plan.scope()::touches;
        final Predicate<String> lane = lanes::contains;
        return new InputsChange(
                other(
                        order(given.order(), inputs.order(), issue),
                        inputs.order().stream().filter(issue).toList()),
                subAgents(given.subAgents(), inputs, lane),
                wip(given.wip(), inputs),
                end,
                other(given.tokens(), bounds.tokens()),
                other(given.perModel(), bounds.perModel()),
                other(
                        merged(
                                given.storyBounds(),
                                bounds.storyBounds(),
                                name -> !variant.ends().containsKey(name),
                                story),
                        held(bounds.storyBounds(), story)));
    }

    /**
     * The variant's sub-agents where they differ from those in force or from the person's own. A
     * variant names no lane it knew, so one without an entry in it keeps what the person set, never
     * what the assistant put in force below it.
     */
    private static @Nullable Map<String, Integer> subAgents(
            final @Nullable Map<String, Integer> given,
            final Inputs inputs,
            final Predicate<String> lane) {
        final Map<String, Integer> person = inputs.person().subAgents();
        final @Nullable Map<String, Integer> taken = merged(given, person, name -> true, lane);
        return other(taken, held(person, lane)) == null
                        && other(
                                        merged(given, inputs.subAgents(), name -> true, lane),
                                        held(inputs.subAgents(), lane))
                                == null
                ? null
                : taken;
    }

    /** The variant's WIP limit where it differs from the one in force or from the person's own. */
    private static @Nullable Integer wip(final @Nullable Integer given, final Inputs inputs) {
        return other(given, inputs.wip()) == null && other(given, inputs.person().wip()) == null
                ? null
                : given;
    }

    /** The variant's order, then the plan's own of the issues the variant does not name. */
    private static @Nullable List<String> order(
            final @Nullable List<String> given,
            final List<String> own,
            final Predicate<String> has) {
        if (given == null) {
            return null;
        }
        final Set<String> order = new LinkedHashSet<>(given);
        order.addAll(own);
        order.removeIf(has.negate());
        return List.copyOf(order);
    }

    /**
     * The variant's entries, beside the plan's own of what the variant cannot speak for: what was
     * set for it after the variant was kept stands.
     *
     * @param given the variant's entries, or null for none given
     * @param own the plan's own
     * @param unknown whether the variant did not know a name it has no entry for
     * @param has whether the plan has a name
     * @return the entries, or null where the variant gives none
     */
    private static <V> @Nullable Map<String, V> merged(
            final @Nullable Map<String, V> given,
            final Map<String, V> own,
            final Predicate<String> unknown,
            final Predicate<String> has) {
        if (given == null) {
            return null;
        }
        final Map<String, V> merged = new LinkedHashMap<>(held(own, unknown));
        merged.putAll(given);
        return held(merged, has);
    }

    /** The members of the event that takes a variant over. */
    static Map<String, String> taken(final InputsChange change, final PlanVariant variant) {
        final Map<String, String> members = new LinkedHashMap<>(change.change());
        members.put(VARIANT, variant.name());
        return members;
    }

    /** A member where it differs from the plan's own, else null. */
    private static <T> @Nullable T other(final @Nullable T given, final @Nullable T own) {
        return given == null || given.equals(own) ? null : given;
    }

    private static <V> Map<String, V> held(
            final Map<String, V> members, final Predicate<String> has) {
        final Map<String, V> held = new LinkedHashMap<>(members);
        held.keySet().removeIf(has.negate());
        return held;
    }

    /**
     * One page of variants by name, as {@link Plans#variants} describes it.
     *
     * @param variants the variants kept
     * @param after the name the page starts after, or null for the first page
     * @param most the most the page's variants may measure together
     * @param size measures one variant
     * @return the page
     */
    public static Plans.VariantPage page(
            final List<PlanVariant> variants,
            final @Nullable String after,
            final int most,
            final ToIntFunction<PlanVariant> size) {
        final List<PlanVariant> page = new ArrayList<>();
        long taken = 0;
        for (final PlanVariant variant :
                variants.stream().sorted(Comparator.comparing(PlanVariant::name)).toList()) {
            if (after != null && variant.name().compareTo(after) <= 0) {
                continue;
            }
            final long measured = size.applyAsInt(variant) + (page.isEmpty() ? 0 : 1);
            if (!page.isEmpty() && taken + measured > most) {
                return new Plans.VariantPage(page, page.getLast().name());
            }
            page.add(variant);
            taken += measured;
        }
        return new Plans.VariantPage(page, null);
    }
}
