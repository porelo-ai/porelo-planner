package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** What Porelo calls a project's repositories. */
class RepositoryKeysTest {

    // Harm: a word that names one repository at the forge and another in Porelo is taken for the
    // wrong one, so a task works in another repository than its issue's.
    @Test
    void aNameAndAKeyStandEachForItsOwnRepositoryAndAnUnknownOneForNone() {
        final RepositoryKeys keys =
                RepositoryKeys.of(
                        new Board(
                                new Revision("r1"),
                                new Workflow(List.of("Backlog"), List.of(), List.of(), List.of()),
                                List.of(),
                                List.of(),
                                List.of(
                                        new ProjectRepository("porelo-project", "porelo"),
                                        new ProjectRepository("porelo", "core"),
                                        new ProjectRepository("porelo-frontend", "frontend"))));

        assertThat(keys.key("porelo-project")).isEqualTo("porelo");
        assertThat(keys.key("porelo")).isEqualTo("core");
        assertThat(keys.key("core")).as("a key is no name").isNull();
        assertThat(keys.name("porelo")).isEqualTo("porelo-project");
        assertThat(keys.name("core")).isEqualTo("porelo");
        assertThat(keys.name("porelo-frontend")).as("a name is no key").isNull();
    }
}
