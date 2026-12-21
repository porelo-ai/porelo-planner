package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

class ReleaseRepositoriesTest {

    private static final Role READS_ALL =
            new Role(
                    "surveyor",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.ALL_REPOSITORIES,
                    false,
                    true,
                    List.of(Role.Right.REPLY));

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    private static Board board(final List<String> repositories) {
        return new Board(
                new Revision("board@1"),
                new Workflow(List.of("Backlog", "Done"), List.of(), List.of("Done"), List.of()),
                List.of(),
                List.of(),
                ProjectRepository.named(repositories));
    }

    private static WorkOrder.Task task(final String repository, final Role role) {
        return new WorkOrder.Task(
                repository, List.of(), role, "claude", "opus", null, "UNATTENDED", "go");
    }

    // Harm: a task that reads every repository and names none is counted in the keys a stock
    // wants but in no repository, so the person releases fewer keys than the plan needs.
    @Test
    void aTaskThatReadsEveryRepositoryAndNamesNoneCountsInTheProjectsOwnRepository() {
        final Board board = board(List.of("project", "alpha"));
        final ReleaseRepositories.Builder release = new ReleaseRepositories.Builder(board);
        final String own = ReleaseRepositories.ownRepository(board);

        release.wants(ReleaseNeed.of(task("", READS_ALL), own));
        release.wants(ReleaseNeed.of(task("alpha", AUTHOR), own));

        final ReleaseRepositories built = release.built();
        assertThat(built.wanted())
                .as("each task in one repository, adding up to the tasks wanted")
                .isEqualTo(Map.of("alpha", 1, "project", 1));
        assertThat(built.wholeProject()).as("a task reads every repository").isTrue();
        assertThat(built.known()).as("every task could be counted").isTrue();
    }

    // Harm: where a task's repository cannot be told, the person is shown a list that leaves it
    // out as though it were complete.
    @Test
    void aTaskThatReadsEveryRepositoryWhereTheProjectNamesNoneLeavesTheReleaseNotKnown() {
        final Board board = board(List.of());
        final ReleaseRepositories.Builder release = new ReleaseRepositories.Builder(board);

        release.wants(
                ReleaseNeed.of(task("", READS_ALL), ReleaseRepositories.ownRepository(board)));

        assertThat(release.built().known()).as("not known, never none").isFalse();
        assertThat(release.built().plus(ReleaseRepositories.NONE).known())
                .as("nor over a plan's runs together")
                .isFalse();
    }
}
