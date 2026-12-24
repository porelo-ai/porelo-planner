package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;

/**
 * A project {@code porelo} whose repositories Porelo calls otherwise than the forge: its own one by
 * the project's name, which the forge gives another of them.
 */
public final class RenamedRepositories {

    /** Its repositories, the own one first. */
    public static final List<ProjectRepository> ALL =
            List.of(
                    new ProjectRepository("porelo-project", "porelo"),
                    new ProjectRepository("porelo", "core"),
                    new ProjectRepository("porelo-frontend", "frontend"));

    /** A board of no story that names them. */
    public static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Backlog"), List.of(), List.of(), List.of()),
                    List.of(),
                    List.of(),
                    ALL);

    /** What Porelo calls them. */
    public static final RepositoryKeys KEYS = RepositoryKeys.of(BOARD);

    private RenamedRepositories() {}
}
