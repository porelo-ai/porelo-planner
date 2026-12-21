package org.fuin.porelo.planner.core.plan;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The steps an issue takes beside its build, each with its minutes by the issue's size: the work
 * rules' {@code plan.steps}, else the built-in defaults. A step a size does not name is not taken
 * by an issue of that size.
 *
 * @param minutes each step's minutes by size; a size of {@link #ANY} stands for every size
 */
public record Steps(Map<Kind, Map<String, Double>> minutes) {

    /** The size that stands for every size. */
    public static final String ANY = "*";

    /** The sizes an issue may have, smallest first. */
    public static final List<String> SIZES = List.of("XS", "S", "M", "L", "XL");

    /** No steps: an issue is placed as its build alone. */
    public static final Steps NONE = new Steps(Map.of());

    /**
     * The built-in defaults: the readings from M on, the VM run as measured, the push, the forge
     * Build of each repository and a raised pin.
     */
    public static final Steps DEFAULT =
            new Steps(
                    Map.of(
                            Kind.PLAN_READING, Map.of("M", 10.0, "L", 15.0),
                            Kind.CODE_READING, Map.of("M", 12.0, "L", 20.0),
                            Kind.VM_RUN, Map.of("XS", 10.0, "S", 18.0, "M", 20.0, "L", 37.5),
                            Kind.PUSH, Map.of(ANY, 5.0),
                            Kind.FORGE_BUILD, Map.of(ANY, 15.0),
                            Kind.PIN_RAISE, Map.of(ANY, 10.0)));

    /** A step's kind, which its placement carries as its kind, in the order an issue takes it. */
    public enum Kind {
        /** The plan's reading by another model, before the build. */
        PLAN_READING,
        /** The code's reading by another model, with its fixes, after the build. */
        CODE_READING,
        /** The native build and the run on a VM. */
        VM_RUN,
        /** The push. */
        PUSH,
        /** The forge's Build of the pushed commit. */
        FORGE_BUILD,
        /** The raise of the issue's pin where an issue of another repository waits for it. */
        PIN_RAISE
    }

    /** Keeps the minutes in the kinds' order and refuses a size no issue has or a negative time. */
    public Steps {
        final Map<Kind, Map<String, Double>> kept = new EnumMap<>(Kind.class);
        for (final Map.Entry<Kind, Map<String, Double>> kind : minutes.entrySet()) {
            final Map<String, Double> bySize = new LinkedHashMap<>();
            for (final Map.Entry<String, Double> size : kind.getValue().entrySet()) {
                if (!size.getKey().equals(ANY) && !SIZES.contains(size.getKey())) {
                    throw new IllegalArgumentException(
                            "A step's size is one of " + SIZES + " or " + ANY);
                }
                if (!(size.getValue() >= 0) || size.getValue().isInfinite()) {
                    throw new IllegalArgumentException("A step's minutes are 0 or more");
                }
                bySize.put(size.getKey(), size.getValue());
            }
            kept.put(kind.getKey(), Collections.unmodifiableMap(bySize));
        }
        minutes = Collections.unmodifiableMap(kept);
    }

    /**
     * The steps the work rules give: the built-in ones, each kind the rules name replaced by
     * theirs.
     *
     * @param plan the work rules' {@code plan}, or null when they name none
     * @return the steps
     */
    public static Steps of(final org.fuin.porelo.planner.core.Work.@Nullable PlanBounds plan) {
        if (plan == null || plan.steps().isEmpty()) {
            return DEFAULT;
        }
        final Map<Kind, Map<String, Double>> merged = new EnumMap<>(DEFAULT.minutes());
        plan.steps().forEach((kind, sizes) -> merged.put(Kind.valueOf(kind), sizes));
        return new Steps(merged);
    }

    /**
     * A step's minutes for an issue of a size.
     *
     * @param kind the step
     * @param size the issue's size, or null when it has none
     * @return the minutes, or null where the issue does not take the step
     */
    public @Nullable Double of(final Kind kind, final @Nullable String size) {
        final Map<String, Double> bySize = minutes.get(kind);
        if (bySize == null) {
            return null;
        }
        final @Nullable Double own = size == null ? null : bySize.get(size);
        return own != null ? own : bySize.get(ANY);
    }

    /**
     * The group of a step's placement: its issue's group and its kind.
     *
     * @param group the issue's group
     * @param kind the step
     * @return the step's group
     */
    public static String group(final String group, final Kind kind) {
        return group + "@" + kind.name();
    }
}
