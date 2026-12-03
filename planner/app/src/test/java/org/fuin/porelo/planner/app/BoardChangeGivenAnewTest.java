package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** A board change of a project given anew while it runs keeps to the one entry it began with. */
class BoardChangeGivenAnewTest {

    private final List<String> calls = new ArrayList<>();

    private Projects projects;

    private boolean armed;

    private static Issue issue(final String id) {
        return new Issue(
                id, "porelo-store", "Issue " + id, "Idea", null, List.of(), null, null, "");
    }

    private final Board board =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(),
                    List.of(issue("AB1"), issue("AB2")),
                    new Work(Map.of(), List.of()),
                    ProjectRepository.named(List.of("porelo-store")));

    private PlanningStore store(final String name, final boolean putsOnWrite) {
        return new PlanningStore() {
            @Override
            public Board board() {
                calls.add(name + " board");
                return board;
            }

            @Override
            public Board refresh() {
                return board;
            }

            @Override
            public Board setFields(
                    final Revision revision, final String issue, final Fields fields) {
                calls.add(name + " fields " + issue);
                if (putsOnWrite && armed) {
                    // The project is given anew between the first step of the change and the next.
                    armed = false;
                    projects.put("alpha", "git@example.org:a/porelo-new.git", null);
                }
                return board;
            }

            @Override
            public Board setBlockedBy(
                    final Revision revision, final String issue, final List<String> blockedBy) {
                calls.add(name + " blockers " + issue);
                return board;
            }
        };
    }

    @Test
    void aBoardChangeReadsOneStoreFromItsFirstStepToItsLast() throws Exception {
        // Harm: the first step of a change writes to the store of the project as it was and the
        // next to the store of a project given anew since, judged on a board it never read.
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
            final BoardController window = new BoardController(projects, changes);
            final MockMvc mvc =
                    MockMvcBuilders.standaloneSetup(
                                    window,
                                    new BoardChangeController(
                                            projects,
                                            changes,
                                            new BoardService(
                                                    projects,
                                                    changes,
                                                    CommandQueues.DIRECT,
                                                    Problems.ITEMS,
                                                    CallBudget.DEFAULT)))
                            .setControllerAdvice(new Problems(projects))
                            .build();
            armed = true;
            final org.springframework.mock.web.MockHttpServletResponse answer =
                    mvc.perform(
                                    post("/projects/alpha/changes")
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"updates\":[{\"issue\":\"AB1\",\"size\":\"M\"},"
                                                            + "{\"issue\":\"AB2\","
                                                            + "\"blockedBy\":[\"AB1\"]}]}"))
                            .andReturn()
                            .getResponse();

            assertThat(armed).as("the project was given anew during the change").isFalse();
            assertThat(calls).as("the old store took the first step").contains("old fields AB1");
            assertThat(calls)
                    .as("what the new store was asked")
                    .noneMatch(c -> c.startsWith("new"));
            assertThat(answer.getStatus()).as("the change answers").isEqualTo(200);
            assertThat(answer.getContentAsString())
                    .as("the blockers step, on the entry given anew since, is refused")
                    .contains("\"outcome\":\"REFUSED\"")
                    .contains("WorkRecordUnavailable");
            assertThat(calls)
                    .as("the refused step reached no store")
                    .doesNotContain("old blockers AB2");
        } finally {
            changes.close();
        }
    }
}
