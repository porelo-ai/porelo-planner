package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's project list over the calls to porelod: {@code Projects} once, {@code WatchProjects}
 * followed.
 */
public final class ProjectsOverCalls implements PoreloProjects {

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /**
     * @param calls the calls to porelod
     */
    public ProjectsOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public List<PoreloProject> list() {
        return projects(calls.call("Projects", Map.of(), LIMIT));
    }

    @Override
    public void watch(final Predicate<List<PoreloProject>> taker) {
        calls.follow("WatchProjects", Map.of(), reply -> taker.test(projects(reply)));
    }

    private static List<PoreloProject> projects(final Map<String, Object> reply) {
        if (!(reply.get("projects") instanceof List<?> rows)) {
            throw new TaskRecords.Unanswered("porelod's project list names no projects");
        }
        final List<PoreloProject> projects = new ArrayList<>();
        for (final Object row : rows) {
            projects.add(project(row));
        }
        return projects;
    }

    private static PoreloProject project(final Object row) {
        if (!(row instanceof Map<?, ?> project)
                || !(project.get("name") instanceof String name)
                || name.isBlank()
                || !(project.get("hostedHere") instanceof Boolean hostedHere)) {
            // Without hostedHere the planner would have to guess whether it plans the project.
            throw new TaskRecords.Unanswered(
                    "porelod's project list holds a project without its name or hostedHere");
        }
        return new PoreloProject(name, host(project.get("host")), hostedHere, own(project));
    }

    /** Absent is not known, empty is none: never the same. */
    private static Host host(final @Nullable Object host) {
        return switch (host) {
            case null -> new Host.Unknown();
            case String named when named.isEmpty() -> new Host.None();
            case String named when named.isBlank() ->
                    throw new TaskRecords.Unanswered("porelod gives a blank host");
            case String named -> new Host.Named(named);
            default -> throw new TaskRecords.Unanswered("porelod gives a host that is no name");
        };
    }

    /** The upstream of the repository marked own; blank where Porelo names none. */
    private static String own(final Map<?, ?> project) {
        if (project.get("repositories") instanceof List<?> repositories) {
            for (final Object each : repositories) {
                if (each instanceof Map<?, ?> repository
                        && Boolean.TRUE.equals(repository.get("own"))
                        && repository.get("upstream") instanceof String upstream) {
                    return upstream;
                }
            }
        }
        return "";
    }
}
