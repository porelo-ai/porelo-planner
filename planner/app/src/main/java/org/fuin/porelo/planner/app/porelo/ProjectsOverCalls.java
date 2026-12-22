package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import org.fuin.porelo.contracts.daemon.common.Project;
import org.fuin.porelo.contracts.daemon.common.Repository;
import org.fuin.porelo.contracts.daemon.projects.Operation;
import org.fuin.porelo.contracts.daemon.projects.ProjectsClient;
import org.fuin.porelo.contracts.daemon.projects.WatchProjectsAnswer;
import org.fuin.porelo.contracts.daemon.projects.WatchProjectsRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.ProjectsRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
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
        return projects(
                calls.call(
                                org.fuin.porelo.contracts.daemon.taskcontrol.Operation.PROJECTS,
                                LIMIT,
                                (porelod, limits) ->
                                        new TaskControlClient(porelod)
                                                .projects(new ProjectsRequest(), limits))
                        .projects());
    }

    @Override
    public void watch(final Predicate<List<PoreloProject>> taker) {
        calls.<WatchProjectsAnswer>follow(
                Operation.WATCH_PROJECTS,
                (porelod, limits, more) ->
                        new ProjectsClient(porelod)
                                .watchProjects(new WatchProjectsRequest(), limits, more),
                answer -> taker.test(projects(answer.projects())));
    }

    private static List<PoreloProject> projects(final List<Project> rows) {
        return rows.stream().map(ProjectsOverCalls::project).toList();
    }

    private static PoreloProject project(final Project project) {
        if (project.name().isBlank()) {
            throw new TaskRecords.Unanswered(
                    "porelod's project list holds a project without its name");
        }
        return new PoreloProject(
                project.name(), host(project.host()), project.hostedHere(), own(project));
    }

    /** Absent is not known, empty is none: never the same. */
    private static Host host(final @Nullable String host) {
        return switch (host) {
            case null -> new Host.Unknown();
            case String named when named.isEmpty() -> new Host.None();
            case String named when named.isBlank() ->
                    throw new TaskRecords.Unanswered("porelod gives a blank host");
            case String named -> new Host.Named(named);
        };
    }

    /** The upstream of the repository marked own; blank where Porelo names none. */
    private static String own(final Project project) {
        return project.repositories().stream()
                .filter(Repository::own)
                .map(Repository::upstream)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse("");
    }
}
