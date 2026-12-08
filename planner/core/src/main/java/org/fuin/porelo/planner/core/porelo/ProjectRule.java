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
         * @param repository its own repository's clone URL, blank when Porelo names none yet
         */
        void plan(String name, String repository);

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
         */
        record Planned(String name, String repository) implements Standing {}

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
        final Map<String, String> before = planned(standings);
        final Map<String, String> after = planned(now);
        // Drops first, so a project planned anew never meets its old self.
        for (final Map.Entry<String, String> was : before.entrySet()) {
            if (!was.getValue().equals(after.get(was.getKey()))) {
                plans.drop(was.getKey());
            }
        }
        for (final Map.Entry<String, String> is : after.entrySet()) {
            if (!is.getValue().equals(before.get(is.getKey()))) {
                plans.plan(is.getKey(), is.getValue());
            }
        }
        standings = List.copyOf(now);
        answered = true;
        return standings;
    }

    /** An absent host keeps the last decision; with none, the project is not planned. */
    private static Standing standing(final PoreloProject project, final @Nullable Standing last) {
        final String name = project.name();
        if (project.hostedHere()) {
            return new Standing.Planned(name, project.repository());
        }
        return switch (project.host()) {
            case Host.Named named when DEFAULT.equals(named.name()) ->
                    new Standing.Planned(name, project.repository());
            case Host.Named named -> new Standing.Elsewhere(name, named.name());
            case Host.Unknown unknown ->
                    switch (last) {
                        case Standing.Planned planned ->
                                new Standing.Planned(name, project.repository());
                        case Standing.Elsewhere elsewhere -> elsewhere;
                        case null, default -> new Standing.Unknown(name);
                    };
            case Host.None none -> new Standing.Planned(name, project.repository());
        };
    }

    private static Map<String, String> planned(final List<Standing> all) {
        final Map<String, String> planned = new LinkedHashMap<>();
        for (final Standing each : all) {
            if (each instanceof Standing.Planned p) {
                planned.put(p.name(), p.repository());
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
