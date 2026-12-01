package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.fuin.porelo.planner.store.Work;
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
                            issues: [WA]
                        """,
                        Set.of());
        assertThat(project.repositories().keySet())
                .as("the own repository and the one the file names")
                .containsExactly("plans", "widget-api");
    }

    // Prevents a native planner from failing to tell which tracker a project's planner.yml names.
    @Test
    void readsThePlannerFile() {
        assertThat(PlannerFile.tracker("tracker: {kind: github, project: porelo-ai/1}\n"))
                .as("the tracker the planner file names")
                .hasValue(new PlannerFile.Tracker("github", "porelo-ai", "1"));
    }

    // Prevents a native planner from losing a project's work rules, so no task could be started.
    @Test
    void readsTheWorkRules() {
        final Work work =
                WorkReader.read(
                        """
                        roles:
                          author: {end: push, workspace: own, rights: [push, reply]}
                        work:
                          Implementing:
                            from: [Backlog]
                            done: Review
                            per: repository
                            modes: [UNATTENDED]
                            order: "Build {issues}."
                            models: {claude-code: claude-opus-5-5}
                            role: author
                        """);
        assertThat(work.faults()).as("the work rules read without a fault").isEmpty();
        assertThat(work.rules().keySet()).as("the one rule").containsExactly("Implementing");
    }
}
