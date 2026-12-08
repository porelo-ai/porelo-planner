package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The running work of a project, read in one answer over two stories at work. */
class ProjectWorkHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Store store;
    private Projects projects;
    private ChangesRegistry changes;
    private WorkService service;
    private final Map<String, Integer> stocked = new java.util.HashMap<>();
    private MockMvc mvc;

    @BeforeEach
    void serveTwoStoriesOverAFakeStore() {
        store = new Store();
        projects = new Projects((project, repository, branch) -> store);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service =
                new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        org.fuin.porelo.planner.core.RunStops.unavailable(),
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                final Integer keys = stocked.get(purpose);
                                return keys == null
                                        ? new StockLeft.NotReadable()
                                        : new StockLeft.Count(keys);
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                return new EndStock.Done();
                            }
                        });
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        BoardService.of(
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT),
                                        service))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @AfterEach
    void close() {
        changes.close();
        projects.forgetAll();
    }

    // Harm: the window shows one story's run only, so a person misses a task at work in another.
    @Test
    void twoStoriesAtWorkAreBothReadWithTheirTasksInOneAnswer() throws Exception {
        final String first = order("ST1");
        final String second = order("ST2");
        service.taskEvent("project", "build-1", started(first));
        service.taskEvent("project", "build-2", started(second));

        final JsonNode answer = read();

        final List<String> stories = new ArrayList<>();
        answer.path("runs").forEach(run -> stories.add(run.path("story").asString()));
        assertThat(stories).as("both runs").containsExactlyInAnyOrder("ST1", "ST2");
        final JsonNode run = run(answer, "ST2");
        assertThat(run.path("tasks")).as("the run's one task").hasSize(1);
        final JsonNode task = run.path("tasks").get(0);
        assertThat(task.path("key").asString())
                .as("the key the offer was started by")
                .isEqualTo(second);
        assertThat(task.path("task").asString())
                .as("Porelo's name of the task")
                .isEqualTo("build-2");
        assertThat(task.path("issues").get(0).asString()).as("its issue").isEqualTo("BB1");
        assertThat(task.path("state").asString()).as("its working state").isEqualTo("Building");
        assertThat(answer.path("needsYou")).as("nothing asks the person").isEmpty();
    }

    // Harm: the window offers a start the stock cannot serve, or hides one still to start.
    @Test
    void eachRunsKeysWantedFallWithEachStart() throws Exception {
        final String first = order("ST1");
        final String second = order("ST2");
        final JsonNode before = read();
        assertThat(wanted(before, "ST1")).as("the first group not started").isEqualTo(1);
        assertThat(wanted(before, "ST2")).as("the second group not started").isEqualTo(1);
        assertThat(read()).as("a second read with nothing changed").isEqualTo(before);

        service.taskEvent("project", "build-1", started(first));
        assertThat(wanted(read(), "ST1")).as("the first group started").isZero();
        assertThat(wanted(read(), "ST2")).as("the second still waits").isEqualTo(1);

        service.taskEvent("project", "build-2", started(second));
        assertThat(wanted(read(), "ST2")).as("every group started").isZero();
    }

    // Harm: the window shows a plan as short of keys, or as fine, from a number nobody read.
    @Test
    void eachRunNamesItsIdAndTheKeysLeftOfItsStockAbsentWhereNoneWasRead() throws Exception {
        order("ST1");
        final String run = projects.work("project").snapshot().runs().get("ST1").id();

        final JsonNode unread = run(read(), "ST1");
        assertThat(unread.path("run").asString())
                .as("the id the stock's purpose names")
                .isEqualTo(run);
        assertThat(unread.has("keysLeft")).as("a stock Porelo did not answer").isFalse();

        stocked.put("planner/" + run, 0);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1))
                .as("an empty stock is none, not absent")
                .isZero();
        stocked.put("planner/" + run, 3);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1)).as("the keys left").isEqualTo(3);
        stocked.put("planner/other", 9);
        assertThat(run(read(), "ST1").path("keysLeft").asInt(-1))
                .as("another purpose's keys are never this plan's")
                .isEqualTo(3);
    }

    // Harm: a task that failed vanishes from the board while the person is still asked about it.
    @Test
    void anEndedTaskIsNamedWhileAnItemNamesItAndTheReasonIsTheBoards() throws Exception {
        final String first = order("ST1");
        service.taskEvent("project", "build-1", started(first));
        service.taskEvent(
                "project",
                "build-1",
                new Report(
                        first,
                        Event.ENDED,
                        "box-" + first,
                        "workstation",
                        new Ended(
                                Instant.EPOCH.toString(),
                                false,
                                "It broke.",
                                "",
                                0,
                                List.of(),
                                null)));

        final JsonNode answer = read();

        assertThat(answer.path("needsYou")).as("one item").hasSize(1);
        final JsonNode item = answer.path("needsYou").get(0);
        assertThat(List.of(item.path("issue").asString(), item.path("story").asString()))
                .as("the item names its issue and story")
                .containsExactly("AA1", "ST1");
        assertThat(item.path("reason").asString()).as("the board's reason").isEqualTo("FAILED");
        final JsonNode task = run(answer, "ST1").path("tasks").get(0);
        assertThat(task.path("key").asString())
                .as("the ended task is still named")
                .isEqualTo(first);
    }

    private JsonNode run(final JsonNode answer, final String story) {
        for (final JsonNode run : answer.path("runs")) {
            if (run.path("story").asString().equals(story)) {
                return run;
            }
        }
        throw new AssertionError("no run of " + story);
    }

    private int wanted(final JsonNode answer, final String story) {
        return run(answer, story).path("keysWanted").asInt(-1);
    }

    private JsonNode read() throws Exception {
        final var response =
                mvc.perform(get("/projects/project/work").with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response: %s", response.getContentAsString())
                .isEqualTo(200);
        return JSON.readTree(response.getContentAsString());
    }

    private String order(final String story) {
        service.orderStoryWork(
                "project",
                story,
                () ->
                        new WorkService.StartBody(
                                new WorkRequests.Request(
                                        "project",
                                        story,
                                        "Building",
                                        "AGENT",
                                        Basis.of(store.board()),
                                        null,
                                        null,
                                        1,
                                        null,
                                        null,
                                        null,
                                        null),
                                null));
        return projects.work("project").snapshot().runs().get(story).offers().getFirst().id();
    }

    private static Report started(final String offer) {
        return new Report(offer, Event.STARTED, "box-" + offer, "workstation", null);
    }

    /** Two stories of one issue each, built by one rule. */
    private static final class Store implements PlanningStore {
        private Board current;
        private int saves = 1;

        private Store() {
            final WorkRule build =
                    new WorkRule(
                            List.of("Backlog"),
                            "Review",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Build {story} {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(
                                    List.of("Backlog", "Building", "Review"), List.of(), List.of()),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "One",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null),
                                    new Story(
                                            "ST2",
                                            "Two",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("BB1"),
                                            "",
                                            null)),
                            List.of(issue("AA1", "Backlog"), issue("BB1", "Backlog")),
                            new Work(Map.of("Building", build), List.of()),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        private static Issue issue(final String id, final String state) {
            return new Issue(
                    id,
                    "alpha",
                    "Issue",
                    state,
                    null,
                    List.of(),
                    null,
                    null,
                    "",
                    Worker.AGENT,
                    Risk.ORDINARY);
        }

        /** Supplies the same snapshot to every read. */
        @Override
        public Board board() {
            return current;
        }

        /** Keeps refresh local to the fake. */
        @Override
        public Board refresh() {
            return current;
        }

        /** Makes a start's effect visible on the board, as the store would. */
        @Override
        public Board save(final Revision revision, final Writes writes) {
            final List<Issue> issues =
                    current.issues().stream()
                            .map(
                                    i ->
                                            issue(
                                                    i.id(),
                                                    writes.issues()
                                                            .getOrDefault(i.id(), i.state())))
                            .toList();
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            current.stories(),
                            issues,
                            current.work(),
                            current.repositories());
            return current;
        }

        /** The fixture's stories hold one issue each. */
        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
