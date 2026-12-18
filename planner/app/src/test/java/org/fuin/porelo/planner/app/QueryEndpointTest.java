package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The question an agent asks of the planner's model, over a store that answers one board. */
class QueryEndpointTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MockMvc mvc;

    private Board current = board(3, "c1");

    private final WorkRecord work = new WorkRecord(Map.of(), true);

    @BeforeEach
    void serve() throws Exception {
        mvc = build(storeOf(current), QueryRecords.none());
    }

    private PlanningStore storeOf(final Board ignored) {
        return new PlanningStore() {
            @Override
            public Board board() {
                return current;
            }

            @Override
            public Board refresh() {
                return current;
            }

            @Override
            public @Nullable String storyState(final List<String> issueStates) {
                return null;
            }

            @Override
            public TextFormat textFormat() {
                return TextFormat.MARKDOWN;
            }
        };
    }

    private MockMvc build(final PlanningStore store, final QueryRecords records) throws Exception {
        final Projects projects = new Projects((project, repository, branch) -> store, work);
        final MockMvc built =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects,
                                        new ChangesRegistry(
                                                projects,
                                                Duration.ofHours(1),
                                                Executors.newSingleThreadScheduledExecutor())),
                                new TrackerQueryController(new BoardReads(projects)),
                                new PlanQueryController(
                                        new PlanQueries(projects::work, new TaskHelds(), records)))
                        .setControllerAdvice(new Problems(projects))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
        return built;
    }

    private static Board board(final int issues, final String revision) {
        return board(issues, revision, 40);
    }

    /** A board whose first issue has a title of the given length. */
    private static Board board(final int issues, final String revision, final int firstTitle) {
        final List<Issue> list = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        for (int i = 1; i <= issues; i++) {
            final String id = "own#" + i;
            ids.add(id);
            list.add(
                    new Issue(
                            id,
                            "own",
                            "Issue number " + i + " " + "x".repeat(i == 1 ? firstTitle : 40),
                            i % 2 == 0 ? "Implementing" : "Backlog",
                            "S",
                            List.of(),
                            null,
                            null,
                            "",
                            Worker.AGENT,
                            Risk.ORDINARY,
                            null,
                            null,
                            "High",
                            List.of(),
                            List.of()));
        }
        return new Board(
                new Revision(revision),
                new Workflow(
                                List.of("Backlog", "Implementing", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Implementing"), "Review"),
                List.of(
                        new Story(
                                "own#900", "A story", "Backlog", "High", null, ids, "", null,
                                true)),
                list,
                new Work(Map.of(), List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("own")),
                List.of(),
                null);
    }

    private static String body(final String text, final @Nullable String after) {
        final Map<String, Object> body = new HashMap<>();
        body.put("text", text);
        if (after != null) {
            body.put("after", after);
        }
        return JSON.writeValueAsString(body);
    }

    private org.springframework.test.web.servlet.ResultActions askBody(final String json)
            throws Exception {
        return mvc.perform(
                post("/projects/alpha/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json));
    }

    private org.springframework.test.web.servlet.ResultActions ask(final String text)
            throws Exception {
        return askBody(body(text, null));
    }

    private org.springframework.test.web.servlet.ResultActions askPlansBody(final String json)
            throws Exception {
        return mvc.perform(
                post("/projects/alpha/query/plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json));
    }

    // The shape an agent reads: columns, rows as arrays, the revision, no next.
    @Test
    void anAnswerHoldsItsColumnsRowsAndRevision() throws Exception {
        ask("SELECT id, state, size FROM issues WHERE state = 'Backlog' ORDER BY id")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("c1"))
                .andExpect(jsonPath("$.generation").doesNotExist())
                .andExpect(jsonPath("$.view").value("issues"))
                .andExpect(jsonPath("$.columns[0].name").value("id"))
                .andExpect(jsonPath("$.columns[0].type").value("STRING"))
                .andExpect(jsonPath("$.columns[2].nullable").value(true))
                .andExpect(jsonPath("$.rows[0][0]").value("own#1"))
                .andExpect(jsonPath("$.rows[1][0]").value("own#3"))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.next").doesNotExist());
    }

    // A cell keeps its JSON type: a number is a number, a list an array, a time its ISO text.
    @Test
    void cellsKeepTheirJsonTypes() throws Exception {
        ask("SELECT id, minutesLeft, labels FROM issues WHERE id = 'own#1'")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0][1]").doesNotExist())
                .andExpect(jsonPath("$.rows[0][2].length()").value(0));
    }

    // Each refusal must come with its name, its status and the parameters that say where.
    @Test
    void everyKindOfRefusalHasItsNameStatusAndParameters() throws Exception {
        ask("SELECT id FROM")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("QuerySyntax"))
                .andExpect(jsonPath("$.parameters.position").value(15))
                .andExpect(jsonPath("$.parameters.expected[0]").value("a view name"))
                .andExpect(jsonPath("$.parameters.found").value("end of text"));
        ask("SELECT id FROM nosuch")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("UnknownView"))
                .andExpect(jsonPath("$.parameters.view").value("nosuch"))
                .andExpect(jsonPath("$.parameters.views.length()").value(4));
        ask("SELECT nosuch FROM issues")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("UnknownColumn"))
                .andExpect(jsonPath("$.parameters.column").value("nosuch"))
                .andExpect(jsonPath("$.parameters.columns[0]").value("id"));
        ask("SELECT id FROM issues WHERE size = 5")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("WrongType"))
                .andExpect(jsonPath("$.parameters.expected[0]").value("STRING"))
                .andExpect(jsonPath("$.parameters.position").value(36));
        ask("SELECT id FROM issues WHERE title = '" + "x".repeat(4000) + "'")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("QueryTooLong"))
                .andExpect(jsonPath("$.parameters.most").value(4000));
    }

    // A body that is not one JSON object is the body's fault, said as the other bodies' are.
    @Test
    void aMalformedBodyIsInvalidSettings() throws Exception {
        for (final String json : List.of("[]", "x", "{}", "")) {
            askBody(json)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("InvalidSettings"));
        }
    }

    @Test
    void aMemberTheBodyDoesNotTakeIsInvalidSettings() throws Exception {
        askBody("{\"text\": \"SHOW VIEWS\", \"more\": 1}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("InvalidSettings"));
    }

    @Test
    void aTextOrCursorOfTheWrongTypeIsInvalidSettings() throws Exception {
        for (final String json :
                List.of(
                        "{\"text\": 5}",
                        "{\"text\": \"\"}",
                        "{\"text\": \"SHOW VIEWS\", \"after\": 5}")) {
            askBody(json)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("InvalidSettings"));
        }
    }

    // A view the planner cannot build now is the planner's to refuse, not the text's: 503.
    @Test
    void aViewPorelosSilenceBlocksIsRefusedWith503() throws Exception {
        final QueryRecords silent =
                new QueryRecords(
                        (project, since) -> {
                            throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                    "Porelo gave no answer");
                        });
        final PlanningStore store = storeOf(current);
        final MockMvc silentMvc = build(store, silent);

        silentMvc
                .perform(
                        post("/projects/alpha/query/plans")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body("SELECT size FROM durations", null)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.title").value("ViewUnavailable"))
                .andExpect(jsonPath("$.parameters.view").value("durations"));
        silentMvc
                .perform(
                        post("/projects/alpha/query")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body("SELECT id FROM issues", null)))
                .andExpect(status().isOk());
    }

    // A cursor of another generation of the work must not be followed.
    @Test
    void theCursorKeyHoldsTheRevisionAndTheGeneration() {
        assertThat(PlanQueryController.cursorKey("c1", 1))
                .isNotEqualTo(PlanQueryController.cursorKey("c1", 2))
                .isNotEqualTo(PlanQueryController.cursorKey("c2", 1));
    }

    // The durations view reads Porelo's records; without Porelo it claims nothing.
    @Test
    void durationsAnswerNoRowsWithoutPorelo() throws Exception {
        askPlansBody(body("SELECT repository, size FROM durations", null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(0))
                .andExpect(jsonPath("$.columns.length()").value(2));
    }

    // An answer over the bound must come in pages of whole rows, each page under the bound, that
    // together hold every row once; a cursor is the same text's and the same board's only.
    @Test
    void aLargeAnswerPagesByWholeRowsAndTheCursorIsTiedToTextAndRevision() throws Exception {
        current = board(3000, "c1");
        final String text = "SELECT id, title, state FROM issues ORDER BY id";
        final List<String> ids = new ArrayList<>();
        @Nullable String after = null;
        int pages = 0;
        @Nullable String first = null;
        do {
            final String answer =
                    askBody(body(text, after))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            assertThat(answer.length()).as("a page's size").isLessThanOrEqualTo(60000);
            final JsonNode page = JSON.readTree(answer);
            page.get("rows").forEach(row -> ids.add(row.get(0).asString()));
            assertThat(page.get("total").asInt()).isEqualTo(3000);
            after = page.get("next").isNull() ? null : page.get("next").asString();
            if (pages == 0) {
                first = after;
            }
            pages++;
        } while (after != null);
        assertThat(pages).as("more than one page").isGreaterThan(1);
        assertThat(ids).as("every row once").hasSize(3000).doesNotHaveDuplicates();

        askBody(body("SELECT id FROM issues", first))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("InvalidName"))
                .andExpect(jsonPath("$.parameters.part").value("next"))
                .andExpect(jsonPath("$.parameters.project").value("alpha"));
        current = board(3000, "c2");
        askBody(body(text, first))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("PageChanged"));
    }

    /** A run whose row alone is larger than half a page. */
    private static org.fuin.porelo.planner.core.work.Run run(final String id, final String story) {
        return new org.fuin.porelo.planner.core.work.Run(
                id,
                null,
                story,
                "Review",
                "UNATTENDED",
                "x".repeat(40000),
                "coordinator",
                3,
                List.of(),
                List.of(),
                "2026-11-01T10:00:00Z",
                List.of(),
                Map.of(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    private boolean plant(final long generation) throws Exception {
        return work.plant(
                "alpha",
                new org.fuin.porelo.planner.core.work.Snapshot(
                        generation,
                        Map.of(
                                "own#900",
                                run("00000000-0000-4000-8000-000000000001", "own#900"),
                                "own#1",
                                run("00000000-0000-4000-8000-000000000002", "own#1")),
                        Map.of(),
                        Map.of()));
    }

    // A cursor of the plans' side is the board's revision and the work's generation: a new
    // generation at the same revision is a changed answer too.
    @Test
    void aGenerationOfTheWorkChangedAtTheSameRevisionIsPageChangedForThePlans() throws Exception {
        assertThat(plant(1)).as("two runs, a page each").isTrue();
        final String text = "SELECT id, comment FROM runs ORDER BY id";
        final JsonNode page =
                JSON.readTree(
                        askPlansBody(body(text, null))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.generation").value(1))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        final String next = page.get("next").asString();
        askPlansBody(body(text, next)).andExpect(status().isOk());

        assertThat(plant(2)).as("the next generation of the work").isTrue();

        askPlansBody(body(text, next))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("PageChanged"));
        askPlansBody(body(text, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("c1"))
                .andExpect(jsonPath("$.generation").value(2));
    }

    // A run's change leaves the board as it was, so a question about the board goes on at its
    // cursor.
    @Test
    void aRunsChangeLeavesACursorOfTheBoardValidAndTheAnswerNamesNoGeneration() throws Exception {
        // Harm: an agent that pages through the issues starts anew with each step of any run.
        current = board(3000, "c1");
        final String text = "SELECT id, title FROM issues ORDER BY id";
        final JsonNode page =
                JSON.readTree(
                        askBody(body(text, null))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        assertThat(
                        work.plant(
                                "alpha",
                                new org.fuin.porelo.planner.core.work.Snapshot(
                                        1, Map.of(), Map.of(), Map.of())))
                .as("the record of the project is replaced by one of the next generation")
                .isTrue();

        askBody(body(text, page.get("next").asString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("c1"))
                .andExpect(jsonPath("$.generation").doesNotExist());
    }

    // Each side answers its own views alone, and a refused question names those it may ask.
    @Test
    void aViewOfThePlansIsUnknownToTheBoardAndTheRefusalListsTheBoardsViews() throws Exception {
        // Harm: a question about the board that reads the runs ties both sides together again.
        for (final String view :
                List.of(
                        "runs",
                        "runIssues",
                        "offers",
                        "plan",
                        "placements",
                        "planEvents",
                        "durations")) {
            ask("SHOW COLUMNS FROM " + view)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("UnknownView"))
                    .andExpect(jsonPath("$.parameters.view").value(view))
                    .andExpect(
                            jsonPath(
                                    "$.parameters.views",
                                    org.hamcrest.Matchers.contains(
                                            "issues", "stories", "blockers", "breaches")));
        }
    }

    @Test
    void aViewOfTheBoardIsUnknownToThePlansAndTheRefusalListsThePlansViews() throws Exception {
        // Harm: a caller asks the plans for the board and reads an answer tied to each run's step.
        for (final String view : List.of("issues", "stories", "blockers", "breaches")) {
            askPlansBody(body("SHOW COLUMNS FROM " + view, null))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("UnknownView"))
                    .andExpect(jsonPath("$.parameters.views.length()").value(7))
                    .andExpect(jsonPath("$.parameters.views[0]").value("runs"));
        }
    }

    // A time is its ISO-8601 text; a number is a number and a list an array, in the same row.
    @Test
    void aTimeCellIsIsoTextBesideANumberAndAList() throws Exception {
        final Story closed =
                new Story(
                        "own#900",
                        "A story",
                        "Finished",
                        "High",
                        null,
                        List.of("own#1", "own#2"),
                        "",
                        null,
                        true,
                        java.time.Instant.parse("2026-11-01T10:00:00Z"),
                        List.of(),
                        org.fuin.porelo.planner.store.Version.of("v1"));
        current =
                new Board(
                        current.revision(),
                        current.workflow(),
                        List.of(closed),
                        current.issues(),
                        current.work(),
                        current.repositories(),
                        List.of(),
                        null);

        ask("SELECT id, closedAt, issueCount, issues FROM stories")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns[1].type").value("TIME"))
                .andExpect(jsonPath("$.rows[0][1]").value("2026-11-01T10:00:00Z"))
                .andExpect(jsonPath("$.rows[0][2]").value(2))
                .andExpect(jsonPath("$.rows[0][3][1]").value("own#2"));
    }

    // The answer itself states a time as text, whatever the mapper would write of an instant.
    @Test
    void aRowsInstantIsItsIsoTextAndEveryOtherCellStaysAsItIs() {
        final List<@Nullable Object> list = List.of("a", "b");
        final List<@Nullable Object> cells =
                QueryCalls.cells(
                        java.util.Arrays.asList(
                                java.time.Instant.parse("2026-11-01T10:00:00Z"),
                                7L,
                                1.5,
                                list,
                                null));

        assertThat(cells).containsExactly("2026-11-01T10:00:00Z", 7L, 1.5, list, null);
    }

    // A row that cannot be divided is a page of its own, whatever its size, and the next follows.
    @Test
    void anIndivisibleRowOverTheBoundComesAloneWithTheNextPage() throws Exception {
        current = board(3, "c1", 70000);
        final String text = "SELECT id, title FROM issues ORDER BY id";

        final String first =
                askBody(body(text, null))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        final JsonNode page = JSON.readTree(first);
        assertThat(first.length()).as("the row alone exceeds the page bound").isGreaterThan(60000);
        assertThat(page.get("rows").size()).as("the row comes alone").isEqualTo(1);
        assertThat(page.get("total").asInt()).isEqualTo(3);
        assertThat(page.get("next").isNull()).as("a next page follows").isFalse();

        askBody(body(text, page.get("next").asString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[0][0]").value("own#2"))
                .andExpect(jsonPath("$.next").doesNotExist());
    }

    // A project name that is none is the name's fault; one the window never gave is not found.
    @Test
    void aBadProjectNameIsInvalidNameAndAnUnknownProjectIsNotFound() throws Exception {
        mvc.perform(
                        post("/projects/Not-A-Name/query")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body("SHOW VIEWS", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("InvalidName"));
        mvc.perform(
                        post("/projects/no.such/query")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body("SHOW VIEWS", null)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title").value("NoSuchProject"));
    }

    // 4000 code points escaped as surrogate pairs are 48000 bytes: a valid text, not a big body.
    @Test
    void aTextOfFourThousandCodePointsEscapedAsPairsIsReadAndOneOverTheBoundIsRefused()
            throws Exception {
        final String escaped = "\\uD83D\\uDE00".repeat(4000);
        askBody("{\"text\": \"" + escaped + "\", \"after\": \"" + "a".repeat(4096) + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("QuerySyntax"));

        askBody("{\"text\": \"" + "x".repeat(66000) + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("InvalidSettings"))
                .andExpect(jsonPath("$.detail").value("The query request is invalid."))
                .andExpect(jsonPath("$.parameters.detail").value("The query request is invalid."));
    }
}
