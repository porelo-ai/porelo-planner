package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** An edit of a project given anew while it is judged keeps to the one entry it began with. */
class BoardServiceGivenAnewTest {

    private final List<String> writes = new ArrayList<>();

    private Projects projects;

    private boolean armed;

    private final Board board =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1", "One", "Idea", "High", null, List.of("AB1"), "", null)),
                    List.of(
                            new Issue(
                                    "AB1",
                                    "porelo-store",
                                    "Issue AB1",
                                    "Idea",
                                    null,
                                    List.of(),
                                    null,
                                    null,
                                    "")),
                    new Work(Map.of(), List.of()),
                    ProjectRepository.named(List.of("porelo-store")));

    private PlanningStore store(final String name, final boolean putsOnRead) {
        return new PlanningStore() {
            @Override
            public Board board() {
                if (putsOnRead && armed) {
                    armed = false;
                    projects.put("alpha", "git@example.org:a/porelo-new.git", null);
                }
                return board;
            }

            @Override
            public Board refresh() {
                return board;
            }

            @Override
            public Board setFields(
                    final Revision revision, final String issue, final Fields fields) {
                writes.add(name + " fields " + issue);
                return board;
            }
        };
    }

    @Test
    void anEditWritesToTheStoreOfTheEntryItReadNotOneGivenAnewInBetween() {
        // Harm: the board and the run came from the project as it was while the write went to the
        // store of a project given anew since, so the new store took an edit judged on the old.
        final PlanningStore old = store("old", true);
        final PlanningStore fresh = store("new", false);
        projects =
                new Projects(
                        (project, repository, branch) ->
                                repository.contains("porelo-new") ? fresh : old);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        try {
            final BoardService edits =
                    new BoardService(
                            projects,
                            changes,
                            CommandQueues.DIRECT,
                            Problems.ITEMS,
                            CallBudget.DEFAULT);
            armed = true;
            final Fields fields =
                    new Fields(java.util.Set.of(Fields.Field.SIZE), "M", null, null, null);
            final Throwable refused =
                    catchThrowable(() -> edits.setFields("alpha", "AB1", Basis.of(board), fields));
            assertThat(refused).as("the edit's own outcome: written, none refused").isNull();
            assertThat(writes)
                    .as("the edit written to the store it was judged on, none to the new one")
                    .containsExactly("old fields AB1");
        } finally {
            changes.close();
        }
    }
}
