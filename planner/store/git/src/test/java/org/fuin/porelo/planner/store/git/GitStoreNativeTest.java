package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The Git store's files read in a native image that holds no metadata but the jars' own, run by
 * {@code -Pnative}.
 */
class GitStoreNativeTest {

    // Prevents a native planner from failing to open a project whose project.yml it reads through
    // Jackson's tree, for want of metadata the Git store must ship.
    @Test
    void readsTheProjectFile() {
        final Project project =
                Project.read(
                        """
                        project:
                          central: "git@git.example.org:acme/plans.git"
                        repositories:
                          api:
                            central: "https://git.example.org/acme/widget-api.git"
                        """);
        assertThat(project.centrals().keySet())
                .as("the own repository and the one the file names")
                .containsExactly("plans", "widget-api");
    }

    // Prevents a native planner from failing to tell which tracker a project's planner.yml names.
    @Test
    void readsThePlannerFile() {
        assertThat(PlannerFile.tracker("tracker: {kind: local}\n"))
                .as("the tracker the planner file names")
                .hasValue(new PlannerFile.Tracker("local", "", ""));
    }
}
