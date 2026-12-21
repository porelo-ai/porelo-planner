package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.jspecify.annotations.Nullable;

/**
 * Decides which of Porelo's projects the planner plans, and tells what it plans or stops planning
 * as each list arrives.
 */
public final class ProjectRule {

    /** What the planner does with the projects it plans. */
    public interface Plans {
        /**
         * Starts planning a project.
         *
         * @param name the project's name
         * @param repository its own repository's clone URL
         * @param hostedHere whether this computer hosts it
         */
        void plan(String name, String repository, boolean hostedHere);

        /**
         * Says of a project planned on unchanged that this computer hosts it now, or no longer.
         *
         * @param name the project's name
         * @param hostedHere whether this computer hosts it
         */
        void hosted(String name, boolean hostedHere);

        /**
         * Stops planning a project: it left the list, a host carries it, or its repository changed.
         *
         * @param name the project's name
         */
        void drop(String name);
    }

    /** How the planner stands to one project of Porelo's list. */
    public sealed interface Standing {
        /**
         * @return the project's name
         */
        String name();

        /**
         * The planner plans it.
         *
         * @param name the project's name
         * @param repository its own repository's clone URL
         * @param hostedHere whether this computer hosts it
         */
        record Planned(String name, String repository, boolean hostedHere) implements Standing {}

        /**
         * Another host carries it.
         *
         * @param name the project's name
         * @param host that host's name as Porelo's list gives it
         */
        record Elsewhere(String name, String host) implements Standing {}

        /**
         * Porelo has not said which host carries it; it is not planned until it has.
         *
         * @param name the project's name
         */
        record Unknown(String name) implements Standing {}

        /**
         * Porelo lists it without a repository, so it is not planned until Porelo names one.
         *
         * @param name the project's name
         */
        record NoRepository(String name) implements Standing {}
    }

    /** The host name that places a project on no host. */
    private static final String DEFAULT = "default";

    private final Plans plans;
    private List<Standing> standings = List.of();
    private boolean answered;

    /**
     * @param plans told what to plan and what to stop
     */
    public ProjectRule(final Plans plans) {
        this.plans = plans;
    }

    /**
     * Takes Porelo's whole list.
     *
     * @param list every project Porelo lists
     * @return how the planner stands to each, in the list's order
     */
    public synchronized List<Standing> apply(final List<PoreloProject> list) {
        final Map<String, Standing> last = new HashMap<>();
        for (final Standing each : standings) {
            last.put(each.name(), each);
        }
        final List<Standing> now = new ArrayList<>();
        for (final PoreloProject project : list) {
            now.add(standing(project, last.get(project.name())));
        }
        final Map<String, Standing.Planned> before = planned(standings);
        final Map<String, Standing.Planned> after = planned(now);
        // Drops first, so a project planned anew never meets its old self.
        before.forEach(
                (name, was) -> {
                    if (!sameSource(was, after.get(name))) {
                        plans.drop(name);
                    }
                });
        after.forEach(
                (name, is) -> {
                    final Standing.@Nullable Planned was = before.get(name);
                    if (was == null || !sameSource(is, was)) {
                        plans.plan(name, is.repository(), is.hostedHere());
                    } else if (was.hostedHere() != is.hostedHere()) {
                        plans.hosted(name, is.hostedHere());
                    }
                });
        standings = List.copyOf(now);
        answered = true;
        return standings;
    }

    /**
     * A project planned here needs a repository, whatever its name; an absent host keeps the last
     * decision, and with none the project is not planned.
     */
    private static Standing standing(final PoreloProject project, final @Nullable Standing last) {
        final Standing standing = placed(project, last);
        if (standing instanceof Standing.Planned && project.repository().isBlank()) {
            return new Standing.NoRepository(project.name());
        }
        return standing;
    }

    private static Standing placed(final PoreloProject project, final @Nullable Standing last) {
        final String name = project.name();
        if (project.hostedHere()) {
            return new Standing.Planned(name, project.repository(), project.hostedHere());
        }
        return switch (project.host()) {
            case Host.Named named when DEFAULT.equals(named.name()) ->
                    new Standing.Planned(name, project.repository(), project.hostedHere());
            case Host.Named named -> new Standing.Elsewhere(name, named.name());
            case Host.Unknown unknown ->
                    switch (last) {
                        case Standing.Planned _, Standing.NoRepository _ ->
                                new Standing.Planned(
                                        name, project.repository(), project.hostedHere());
                        case Standing.Elsewhere elsewhere -> elsewhere;
                        case null, default -> new Standing.Unknown(name);
                    };
            case Host.None none ->
                    new Standing.Planned(name, project.repository(), project.hostedHere());
        };
    }

    private static boolean sameSource(
            final Standing.Planned one, final Standing.@Nullable Planned other) {
        return other != null && one.repository().equals(other.repository());
    }

    private static Map<String, Standing.Planned> planned(final List<Standing> all) {
        final Map<String, Standing.Planned> planned = new LinkedHashMap<>();
        for (final Standing each : all) {
            if (each instanceof Standing.Planned p) {
                planned.put(p.name(), p);
            }
        }
        return planned;
    }

    /**
     * @return whether Porelo has listed the projects at least once, so that an empty standing is
     *     the person's own and no silence
     */
    public synchronized boolean answered() {
        return answered;
    }

    /**
     * @return how the planner stood to each project at the last list, none before the first
     */
    public synchronized List<Standing> standings() {
        return standings;
    }
}
