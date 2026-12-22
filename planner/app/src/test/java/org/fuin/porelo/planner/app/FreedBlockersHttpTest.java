package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** A blocker's links removed by the window's and an agent's moves that end its building. */
class FreedBlockersHttpTest {

    /** The project's work rules. */
    private static final Work RULES =
            new Work(
                    Map.of(
                            "Building",
                            new WorkRule(
                                    List.of("Backlog"),
                                    "Review",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Build it.",
                                    Map.of("claude", "claude-opus-5-5"),
                                    Roles.forRule(null, null))),
                    List.of());

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    /** Each issue's state, by its id. */
    private final Map<String, String> states = new LinkedHashMap<>();

    /** Each issue's blockers, by its id. */
    private final Map<String, List<String>> blockers = new LinkedHashMap<>();

    private int revision = 1;

    /** The project's work rules as they stand. */
    private org.fuin.porelo.planner.core.ProjectRules rules = () -> RULES;

    private MockMvc mvc;

    /** The body of the last move's answer. */
    private String last = "";

    private ChangesRegistry changes;

    private Board board() {
        return new Board(
                new Revision("r" + revision),
                new Workflow(
                                List.of("Backlog", "Building", "Reworking", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"),
                                List.of("Building", "Reworking", "Review"))
                        .marked(List.of("Building", "Reworking"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "A story",
                                "Backlog",
                                "High",
                                null,
                                List.copyOf(states.keySet()),
                                "",
                                null)),
                states.entrySet().stream()
                        .map(
                                e ->
                                        new Issue(
                                                e.getKey(),
                                                "porelo-store",
                                                "An issue",
                                                e.getValue(),
                                                "S",
                                                blockers.getOrDefault(e.getKey(), List.of()),
                                                null,
                                                null,
                                                ""))
                        .toList());
    }

    @BeforeEach
    void serve() throws Exception {
        states.put("AB01", "Building");
        states.put("AB02", "Backlog");
        states.put("AB03", "Backlog");
        states.put("AB04", "Building");
        blockers.put("AB02", List.of("AB01"));
        blockers.put("AB03", List.of("AB01", "AB04"));
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return FreedBlockersHttpTest.this.board();
                    }

                    @Override
                    public Board refresh() {
                        return board();
                    }

                    @Override
                    public Board save(final Revision seen, final Writes writes) {
                        states.putAll(writes.issues());
                        revision++;
                        return board();
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision seen, final String issue, final List<String> blockedBy) {
                        blockers.put(issue, List.copyOf(blockedBy));
                        revision++;
                        return board();
                    }
                };
        final Projects projects =
                TestProjects.of(Openers.ruled(() -> store, () -> rules.current()));
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker())),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    @Test
    void anAgentsMoveThatEndsABlockersBuildingFreesTheIssuesItBlocks() throws Exception {
        // Harm: an issue blocked by one whose building ended waits for its reading, rework and
        // review before its own work may start.
        states("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                .andExpect(status().isAccepted());
        ended();

        assertThat(blockers)
                .as("each issue AB01 blocked loses that link, and keeps its other blockers")
                .containsEntry("AB02", List.of())
                .containsEntry("AB03", List.of("AB04"));
    }

    @Test
    void theWindowsMoveThatEndsABlockersBuildingFreesTheIssuesItBlocks() throws Exception {
        // Harm: as above, for a move the person makes by hand on the board.
        moves("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                .andExpect(status().isAccepted());
        ended();

        assertThat(blockers)
                .as("each issue AB01 blocked loses that link, and keeps its other blockers")
                .containsEntry("AB02", List.of())
                .containsEntry("AB03", List.of("AB04"));
    }

    @Test
    void aMoveThatDoesNotEndABlockersBuildingChangesNoLink() throws Exception {
        // Harm: a link removed by a move that did not end its blocker's building frees work the
        // person still holds back.
        states("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Backlog\"}]}")
                .andExpect(status().isAccepted());
        ended();

        assertThat(blockers)
                .as("no link changed")
                .containsEntry("AB02", List.of("AB01"))
                .containsEntry("AB03", List.of("AB01", "AB04"));
    }

    @Test
    void theLinksGoAlsoWithWorkRulesThatAreMissingBrokenOrUnreadable() throws Exception {
        // Harm: a fault in the planner's own file keeps every issue blocked whose blocker is
        // built, though the tracker needs nothing of that file.
        final List<org.fuin.porelo.planner.core.ProjectRules> faulty =
                List.of(
                        () -> new Work(Map.of(), List.of("stories/work.yml is missing")),
                        () -> new Work(Map.of(), List.of("stories/work.yml: not YAML")),
                        () -> {
                            throw new IllegalStateException("stories/work.yml cannot be read");
                        });
        for (final org.fuin.porelo.planner.core.ProjectRules each : faulty) {
            rules = each;
            states.put("AB01", "Building");
            blockers.put("AB02", List.of("AB01"));

            states("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Review\"}]}")
                    .andExpect(status().isAccepted());
            ended();

            assertThat(blockers).as("AB02 starts").containsEntry("AB02", List.of());
        }
    }

    @Test
    void theLinksGoWhenAPersonMovesTheBlockerOnIntoAnotherWorkingState() throws Exception {
        // Harm: the links depend on which states the work rules name, not on the workflow.
        states("{\"moves\": [{\"issue\": \"AB01\", \"to\": \"Reworking\"}]}")
                .andExpect(status().isAccepted());
        ended();

        assertThat(blockers).containsEntry("AB02", List.of());
    }

    /** Waits for the last save answered to end, and checks that it was written. */
    private void ended() throws Exception {
        assertThat(SaveEnds.endedOf(mvc, "alpha", last).path("state").asString())
                .as("the save written")
                .isEqualTo("SAVED");
    }

    private ResultActions states(final String body) throws Exception {
        return kept(
                mvc.perform(
                        post("/projects/alpha/states")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body)));
    }

    /** Keeps the answer's body, to read its save from. */
    private ResultActions kept(final ResultActions answer) throws Exception {
        last = answer.andReturn().getResponse().getContentAsString();
        return answer;
    }

    private ResultActions moves(final String body) throws Exception {
        final String preview =
                mvc.perform(
                                post("/projects/alpha/moves/preview")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return kept(
                mvc.perform(
                        post("/projects/alpha/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(Previewed.moves(body, preview))));
    }
}
