package org.fuin.porelo.planner.core.features;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.features.FeatureLocks.Feature;
import org.jspecify.annotations.Nullable;

/** Decides which features a project's plans need, and says why in counts alone. */
final class LockNeeds {

    private LockNeeds() {}

    /**
     * One project's need.
     *
     * @param features the features needed
     * @param running how many of its plans run
     * @param tasks how many tasks of its plans are not gone
     * @param unread how many of its plans could not be read
     */
    record Need(Set<Feature> features, int running, int tasks, int unread) {

        /** Keeps the features as they are. */
        Need {
            features = Set.copyOf(features);
        }
    }

    /**
     * A project's need: the homeserver while a plan of it runs or a task of its plans is not gone,
     * and this computer's forge at the same times where this computer hosts the project.
     *
     * @param now what the project's record says
     * @param hostedHere whether this computer hosts the project
     * @param listed the keys of the project's tasks in Porelo's list, or null while it was never
     *     read, when no task is known to be gone
     * @return the need
     */
    static Need of(
            final PlansNow now, final boolean hostedHere, final @Nullable Set<String> listed) {
        final int tasks =
                now.working()
                        + (int)
                                now.over().stream()
                                        .filter(key -> listed == null || listed.contains(key))
                                        .count();
        final List<Feature> features = new ArrayList<>();
        if (now.running() + now.unread() + tasks > 0) {
            if (now.homeserver()) {
                features.add(Feature.MATRIX);
            }
            if (hostedHere) {
                features.add(Feature.FORGE);
            }
        }
        return new Need(Set.copyOf(features), now.running(), tasks, now.unread());
    }

    /**
     * Why a feature is held, naming no project and no plan, since every account reads it.
     *
     * @param feature the feature
     * @param needs every project's need
     * @param releasing how many plans are being released that need the feature
     * @return the reason, or null when nothing needs the feature
     */
    static @Nullable String why(
            final Feature feature, final Collection<Need> needs, final int releasing) {
        int running = 0;
        int tasks = 0;
        int unread = 0;
        for (final Need need : needs) {
            if (need.features().contains(feature)) {
                running += need.running();
                tasks += need.tasks();
                unread += need.unread();
            }
        }
        final List<String> parts = new ArrayList<>();
        add(parts, running, "running plan", "running plans");
        add(parts, tasks, "task of plans", "tasks of plans");
        add(parts, unread, "plan that cannot be read", "plans that cannot be read");
        add(parts, releasing, "plan being released", "plans being released");
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static void add(
            final List<String> parts, final int count, final String one, final String many) {
        if (count > 0) {
            parts.add(count + " " + (count == 1 ? one : many));
        }
    }
}
