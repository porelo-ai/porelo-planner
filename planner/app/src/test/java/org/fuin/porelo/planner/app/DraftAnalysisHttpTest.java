package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.Journal;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.app.porelo.AnalysisTasks;
import org.fuin.porelo.planner.app.porelo.PoreloKeyStocks;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where the work rules ask for an analysis, a plan's draft is analyzed whole in the plan's chat:
 * its agents set the draft's order as revisions by the planner, the person accepts the analysis,
 * and only then is the draft released, the blockers its agents set written to the board.
 */
class DraftAnalysisHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Instant START = Instant.parse("2026-12-21T10:00:00Z");

    private static final String PLANS = "/projects/project/plans";

    private static final String ANALYSES = "/projects/project/analyses";

    /** ST1's two issues, in its order. */
    private static final String BOTH =
            "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},{\"issue\":\"AA2\",\"story\":\"ST1\"}]}";

    /** The analysis takes an issue from Idea to Analyzed; the build from the backlog. */
    private static final Work RULES =
            new Work(
                    Map.of(
                            "In analysis",
                            new WorkRule(
                                    List.of("Idea"),
                                    "Analyzed",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Analyze {story}: {issues}; {tasks}",
                                    Map.of("claude", "opus"),
                                    Map.of(),
                                    WorkRule.Result.ANALYSIS,
                                    Roles.forRule(null, WorkRule.Result.ANALYSIS)),
                            "Building",
                            new WorkRule(
                                    List.of("Backlog"),
                                    "Review",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Build {story}: {issues}; {tasks}",
                                    Map.of("codex", "model-a"),
                                    Map.of(),
                                    null,
                                    Roles.forRule(null, null))),
                    List.of(),
                    Map.of("analyst", Roles.ANALYST, "author", Roles.AUTHOR),
                    null,
                    new Work.AnalysisRules(
                            null, null, new Work.Lane(Roles.ANALYST, "claude", "opus"), List.of()));

    private final FakePorelo porelo = new FakePorelo();

    private final Map<String, String> results = new ConcurrentHashMap<>();

    private final List<TaskRecord> records = new CopyOnWriteArrayList<>();

    private final AtomicInteger containers = new AtomicInteger();

    private final Clock clock = Clock.fixed(START, ZoneOffset.UTC);

    private final StoppingJournal journal = new StoppingJournal();

    private volatile Board board = startBoard();

    /** The project's work rules as the planner reads them now. */
    private volatile Work rules = RULES;

    /** The blockers the store was asked to set, by issue. */
    private final Map<String, List<String>> blockersSet = new ConcurrentHashMap<>();

    /** Refuses the next blocker write while set, as a tracker that is down. */
    private volatile boolean refuseBlockers;

    /** What happens as an issue's text is written. */
    private volatile Runnable atText = () -> {};

    /** What is known of the installation. */
    private volatile Installation.Fact installation = Installation.Fact.ready();

    /** What happens between the read of the draft an order is formed on and its write. */
    private volatile Runnable beforeOrder = () -> {};

    private Projects projects;

    private ChangesRegistry changes;

    private AnalysisService service;

    private MockMvc mvc;

    @BeforeEach
    void serveDraftsAndAnalysesOverAFakePoreloAndBoard() {
        porelo.answers(this::answer);
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public boolean keepsPlanMarks() {
                        return true;
                    }

                    @Override
                    public Board board() {
                        return board;
                    }

                    @Override
                    public java.util.Optional<Revision> held() {
                        return java.util.Optional.of(board.revision());
                    }

                    @Override
                    public Board refresh() {
                        return board;
                    }

                    @Override
                    public Board save(final Revision revision, final Writes writes) {
                        board = PlanDraftHttpTest.written(board, writes);
                        return board;
                    }

                    @Override
                    public Board setText(
                            final Revision revision,
                            final String id,
                            final org.fuin.porelo.planner.store.TextEdit edit) {
                        atText.run();
                        return board;
                    }

                    @Override
                    public Board setFields(
                            final Revision revision,
                            final String id,
                            final org.fuin.porelo.planner.store.Fields edit) {
                        return board;
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision revision, final String issue, final List<String> by) {
                        if (refuseBlockers) {
                            throw new org.fuin.porelo.planner.store.StoreException.Unreachable(
                                    "alpha", "timed out");
                        }
                        blockersSet.put(issue, List.copyOf(by));
                        board =
                                new Board(
                                        new Revision(board.revision().value() + "b"),
                                        board.workflow(),
                                        board.stories(),
                                        board.issues().stream()
                                                .map(
                                                        i ->
                                                                i.id().equals(issue)
                                                                        ? i.withBlockedBy(by)
                                                                        : i)
                                                .toList(),
                                        board.repositories());
                        return board;
                    }
                };
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> rules),
                        new WorkRecord(Map.of(), true),
                        new RunnerQueues(),
                        () -> installation);
        projects.put("project", "https://example.org/p/project.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        restart();
    }

    @AfterEach
    void closeTheFollower() {
        changes.close();
    }

    /** A new analysis service over the same journal, plans and board, as after a stop. */
    private void restart() {
        final StockEnds stocks =
                new StockEnds(
                        new PoreloKeyStocks(
                                porelo, name -> RepositoryKeys.of(projects.store(name).board())));
        final AnalysisPorts ports =
                new AnalysisPorts() {
                    @Override
                    public boolean mock() {
                        return false;
                    }

                    @Override
                    public Journal journal(final String project) {
                        return journal;
                    }

                    @Override
                    public AgentTasks tasks(
                            final String project,
                            final java.util.function.Function<String, @Nullable Role> roles,
                            final java.util.function.Supplier<RepositoryKeys> repositories,
                            final java.util.function.UnaryOperator<String> numbers) {
                        return new AnalysisTasks(
                                porelo,
                                project,
                                "machine-a",
                                roles,
                                java.util.Set::of,
                                (name, since) -> List.copyOf(records),
                                repositories,
                                numbers);
                    }

                    @Override
                    public StockEnds stocks() {
                        return stocks;
                    }
                };
        service =
                new AnalysisService(
                        projects,
                        changes,
                        BoardService.of(
                                projects.tracker(),
                                changes,
                                CommandQueues.DIRECT,
                                Problems.ITEMS,
                                CallBudget.DEFAULT),
                        ports,
                        clock) {
                    @Override
                    boolean covers(
                            final String project, final String id, final List<String> stories) {
                        final boolean covers = super.covers(project, id, stories);
                        beforeOrder.run();
                        return covers;
                    }
                };
        projects.storyAnalyses(service::ofStory);
        projects.draftAnalyses(service::ofDraft);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new AnalysisController(service),
                                new PlanController(new PlanService(projects, changes)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    @Test
    void aDraftIsAnalyzedInThePlansChatAndReleasedOnlyOnceItsAnalysisIsAccepted() throws Exception {
        // Harm: a plan is released on an order and a scope nobody analyzed, or its analysis runs
        // in a chat the released plan does not keep.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();

        assertThat(analysis).as("the draft's analysis made with it").isNotBlank();
        assertThat(draft.path("checks"))
                .as("its one check names the analysis")
                .singleElement()
                .satisfies(
                        check -> {
                            assertThat(check.path("kind").asString())
                                    .isEqualTo("ANALYSIS_NOT_ACCEPTED");
                            assertThat(check.path("names").asString()).isEqualTo(analysis);
                        });
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("chat").asString())
                .as("in the plan's chat")
                .isEqualTo(PlanChat.name(id));
        assertThat(methods()).as("nothing started").doesNotContain("Start");
        assertThat(listedChecks(id))
                .as("the Plans page's words")
                .containsExactly("The plan's analysis is not accepted yet.");

        final JsonNode refused = json(release(id, draft.path("revision").asLong()), 409);
        assertThat(refused.path("title").asString() + refused.path("type").asString())
                .contains("DraftAnalysisNotAccepted");
        assertThat(refused.path("parameters").path("analysis").asString()).isEqualTo(analysis);
        assertThat(refused.path("parameters").path("checks").findValuesAsString("kind"))
                .as("naming the one check")
                .containsExactly("ANALYSIS_NOT_ACCEPTED");
        assertThat(board.issue("AA1").orElseThrow().plan()).as("no mark").isNull();

        accepted(analysis);

        final JsonNode again = json(send(get(PLANS + "/" + id + "/draft"), null), 200);
        assertThat(again.path("checks")).as("no check once accepted").isEmpty();
        json(release(id, again.path("revision").asLong()), 200);
        assertThat(board.issue("AA1").orElseThrow().plan()).as("marked").isNotNull();
    }

    @Test
    void theReleasedPlanKeepsTheDraftsChat() throws Exception {
        // Harm: the plan's agents talk in another chat than the analysis's, or the release ends
        // the analysis's tasks and their chat with them.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        final String chat = json(read(ANALYSES + "/" + analysis), 200).path("chat").asString();
        accepted(analysis);
        final int before = methods().size();

        json(release(id, draft.path("revision").asLong()), 200);

        assertThat(PlanChat.name(id)).as("the plan's chat is the analysis's").isEqualTo(chat);
        assertThat(methods().subList(before, methods().size()))
                .as("no task removed at the release")
                .doesNotContain("Remove");
    }

    @Test
    void anAgentsOrderIsARevisionOfTheDraftByThePlannerAndItsBlockerHoldsFromTheRelease()
            throws Exception {
        // Harm: the agents' order waits for the person, is not told as theirs, or its blocker
        // never reaches the board, so the blocked issue starts beside its blocker.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);

        giveAll(ORDER);

        final JsonNode ordered = json(send(get(PLANS + "/" + id + "/draft"), null), 200);
        assertThat(ordered.path("issues").findValuesAsString("issue"))
                .as("in the agent's order")
                .containsExactly("AA2", "AA1");
        final PlanEvent event = kept(id).getLast();
        assertThat(event.kind()).isEqualTo(EventKind.DRAFT_CHANGED);
        assertThat(event.maker().kind()).as("by the planner").isEqualTo(Maker.Kind.PLANNER);
        assertThat(event.reason().text()).as("naming the agent").contains("Agent ");
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .as("a revision of the analysis")
                .isEqualTo(2);
        assertThat(blockersSet).as("the board not written before the release").isEmpty();

        accepted(analysis);
        json(release(id, ordered.path("revision").asLong()), 200);

        assertThat(board.issue("AA1").orElseThrow().blockedBy())
                .as("the blocker written at the release")
                .containsExactly("AA2");
    }

    @Test
    void anOrderThatMeetsAChangeOfTheDraftStandsOnTheChangedDraft() throws Exception {
        // Harm: a person's change in just that moment drops the agent's order, and nobody is told.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        final Plans plans = Objects.requireNonNull(projects.work("project").plans(id));
        beforeOrder =
                () -> {
                    beforeOrder = () -> {};
                    changeMode(plans, "AGENT");
                };

        giveAll(ORDER);

        assertThat(ordersOf(id)).as("the order applied once").isEqualTo(1);
        final var changed = plans.draft("project");
        assertThat(changed.scope().ids()).as("in the agent's order").containsExactly("AA2", "AA1");
        assertThat(changed.inputs().blockers())
                .as("with the agent's blocker")
                .isEqualTo(Map.of("AA1", List.of("AA2")));
        assertThat(changed.modes())
                .as("the mode the person chose meanwhile stays")
                .isEqualTo(Map.of("ST1", "AGENT"));
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .as("a revision of the analysis")
                .isEqualTo(2);
    }

    @Test
    void anOrderThatComesWhileTheInstallationCannotBeReadIsAppliedOnceItCan() throws Exception {
        // Harm: the draft is taken as gone, so the agent's order is dropped and nobody is told.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        installation = Installation.Fact.unreadable("It did not answer.");
        giveAll(ORDER);
        installation = Installation.Fact.ready();
        assertThat(ordersOf(id)).as("nothing applied meanwhile").isZero();

        service.tick(List.of("project"));

        assertThat(ordersOf(id)).as("the order applied once").isEqualTo(1);
        assertThat(
                        Objects.requireNonNull(projects.work("project").plans(id))
                                .draft("project")
                                .scope()
                                .ids())
                .as("in the agent's order")
                .containsExactly("AA2", "AA1");
    }

    @Test
    void anOrderWithoutAHomeserverIsRefusedWithThatReason() throws Exception {
        // Harm: the order is tried without an end, and the analysis takes no other result.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        installation = Installation.Fact.homeserverMissing();

        giveAll(ORDER);

        installation = Installation.Fact.ready();
        final JsonNode view = json(read(ANALYSES + "/" + analysis), 200);
        assertThat(view.path("agents").path(0).path("refused").toString())
                .as("the reason the page shows")
                .contains("order: This computer has no homeserver");
    }

    @Test
    void anOrderThatMeetsAChangeOfTheDraftEachTimeIsShownAsRefusedAndNotAppliedLater()
            throws Exception {
        // Harm: the result counts as finished without its order, or the order is applied hours
        // later over what the person changed since.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        final Plans plans = Objects.requireNonNull(projects.work("project").plans(id));
        final AtomicInteger changed = new AtomicInteger();
        beforeOrder =
                () -> changeMode(plans, changed.incrementAndGet() % 2 == 0 ? "PERSON" : "AGENT");

        giveAll(ORDER);
        beforeOrder = () -> {};
        restart();

        final JsonNode view = json(read(ANALYSES + "/" + analysis), 200);
        assertThat(view.path("agents").path(0).path("refused").toString())
                .as("the reason the page shows")
                .contains("order: The plan's draft changed");
        assertThat(view.path("waiting").toString())
                .as("the acceptance waits for a corrected result")
                .contains("was refused");
        assertThat(ordersOf(id)).as("not applied, at the restart neither").isZero();
        assertThat(porelo.asked)
                .as("the agent told")
                .anySatisfy(
                        call ->
                                assertThat(call.method() + call.parameters())
                                        .contains("Tell", "order: The plan's draft changed"));
    }

    @Test
    void aProposedBlockerThatClosesACircleWithTheDraftsBlockersRefusesTheAccept() throws Exception {
        // Harm: the board takes a blocker that waits the other way round than the draft's own, and
        // the plan's release fails, or its issues wait for each other.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        giveAll(ORDER);
        hand(
                2,
                plans(json(read(ANALYSES + "/" + analysis), 200))
                        + ",\"proposals\":[{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\","
                        + "\"issue\":\"AA2\",\"blocker\":\"AA1\",\"text\":\"t\"}]");
        service.tick(List.of("project"));

        final JsonNode refused = json(accepting(analysis), 409);

        assertThat(refused.path("parameters").path("reasons").get(0).asString())
                .isEqualTo(
                        "AA2 waits on AA1: in the plan AA1 already waits on AA2, so each would wait"
                                + " for the other. Reject this proposal, then accept the analysis"
                                + " again.");
        assertThat(blockersSet).as("nothing written").isEmpty();
    }

    @Test
    void aCircleOfTheDraftsBlockersWithTheBoardsRefusesTheAcceptWithoutAnyProposal()
            throws Exception {
        // Harm: the analysis is accepted though its draft can never be released, since the board
        // got a blocker the other way round meanwhile.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        giveAll(ORDER);
        hand(2, plans(json(read(ANALYSES + "/" + analysis), 200)));
        service.tick(List.of("project"));
        board = ProposalChecks.with(board, Map.of("AA2", List.of("AA1")), "");

        final JsonNode refused = json(accepting(analysis), 409);

        assertThat(refused.path("parameters").path("reasons"))
                .extracting(JsonNode::asString)
                .containsExactly(
                        "In the plan AA1 waits on AA2: on the board AA2 already waits on AA1, so"
                                + " each would wait for the other. Take one of these blockers out"
                                + " of the plan or off the board, then accept the analysis again.");
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("state").asString())
                .as("the analysis is still open")
                .isEqualTo("RUNNING");
    }

    @Test
    void anOrderTheDraftHoldsAlreadyFormsNoRevision() throws Exception {
        // Harm: an agent that writes its order again makes a revision with nothing changed, and
        // every agent is told of it and reads the analysis anew.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        giveAll(ORDER);

        hand(2, ORDER);
        service.tick(List.of("project"));

        assertThat(ordersOf(id)).as("one change of the draft").isEqualTo(1);
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .as("no new revision")
                .isEqualTo(2);
    }

    @Test
    void eachLaneShowsAndTakesAtMostWhatItsAgentGaveAlsoAfterARestart() throws Exception {
        // Harm: a figure alone in a result is lost, or the released plan shows no bound, so a
        // person gives a lane sub-agents its agent found of no use.
        board = twoLanes();
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        assertThat(draft.path("plan").has("lanes")).as("no figure before the analysis").isFalse();
        assertThat(listedLanes(id)).as("none in the list either").isEmpty();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);

        handTo(1, 1, "\"order\":{\"subAgentsMost\":2}");
        service.tick(List.of("project"));

        assertThat(listedLanes(id))
                .as("the lane without a figure takes the most of all, and is not left out")
                .containsExactlyInAnyOrder("alpha=2", "beta=4");
        restart();
        handTo(2, 2, "\"order\":{\"subAgentsMost\":0,\"moves\":[{\"issue\":\"AA2\",\"place\":1}]}");
        service.tick(List.of("project"));

        final JsonNode ordered = json(send(get(PLANS + "/" + id + "/draft"), null), 200);
        assertThat(ordered.path("issues").findValuesAsString("issue"))
                .as("the order beside the figure")
                .containsExactly("AA2", "AA1");
        assertThat(lanes(ordered.path("plan")))
                .as("each lane's own")
                .containsExactlyInAnyOrder("alpha=2", "beta=0");
        final long changes = ordersOf(id);
        handTo(1, 3, "\"order\":{\"subAgentsMost\":2}");
        service.tick(List.of("project"));
        assertThat(ordersOf(id)).as("an unchanged figure changes nothing").isEqualTo(changes);

        accepted(analysis);
        json(release(id, ordered.path("revision").asLong()), 200);

        final JsonNode plan = json(read(PLANS + "/" + id), 200);
        assertThat(lanes(plan)).containsExactlyInAnyOrder("alpha=2", "beta=0");
        assertThat(listedLanes(id)).containsExactlyInAnyOrder("alpha=2", "beta=0");
        final String one =
                "{\"subAgents\":{\"beta\":1},\"seen\":{\"revision\":"
                        + plan.path("revision").asLong()
                        + "}}";
        final JsonNode refused = json(send(patch(PLANS + "/" + id + "/inputs"), one), 400);
        assertThat(refused.path("title").asString()).isEqualTo("InvalidInput");
        assertThat(refused.path("detail").asString()).as("naming the lane").contains("beta", "0");
    }

    @Test
    void theAnswerOfAReleaseNamesEveryLaneWithItsMost() throws Exception {
        // Harm: a lane left out of the answer reads as one that takes no sub-agent, though it
        // takes the most there is.
        board = twoLanes();
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        handTo(1, 1, "\"order\":{\"subAgentsMost\":2}");
        service.tick(List.of("project"));
        accepted(analysis);
        final long seen =
                json(send(get(PLANS + "/" + id + "/draft"), null), 200).path("revision").asLong();

        final JsonNode released = json(release(id, seen), 200);

        assertThat(lanes(released.path("plan")))
                .as("the lane whose agent gave no figure too")
                .containsExactlyInAnyOrder("alpha=2", "beta=4");
    }

    @Test
    void anAnalysisOfOtherStoriesOrdersNothingInTheDraft() throws Exception {
        // Harm: a planner stopped between the change of the draft's stories and the end of the
        // analysis they had lets that analysis bound the lanes of a plan it never saw.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        final Plans plans = Objects.requireNonNull(projects.work("project").plans(id));
        plans.setDraft(
                draft.path("revision").asLong(),
                new org.fuin.porelo.planner.core.plan.Scope(
                        List.of(
                                new org.fuin.porelo.planner.core.plan.Scope.Entry("AA1", "ST1"),
                                new org.fuin.porelo.planner.core.plan.Scope.Entry("AA3", "ST2"))),
                "project");

        handTo(1, 1, "\"order\":{\"subAgentsMost\":1}");
        service.tick(List.of("project"));

        assertThat(ordersOf(id)).as("nothing of the analysis of other stories").isZero();
        assertThat(plans.draft("project").inputs().subAgentsMost())
                .as("the changed draft's lanes stay without a figure")
                .isEmpty();
    }

    @Test
    void aFigureOfAReviewerOrOutsideItsRangeIsRefused() throws Exception {
        // Harm: a plan keeps a bound of a lane that does not exist, or one the scheduler never
        // takes.
        final Work.AnalysisRules asked = Objects.requireNonNull(RULES.analysis());
        rules =
                new Work(
                        RULES.rules(),
                        List.of(),
                        RULES.roles(),
                        null,
                        new Work.AnalysisRules(
                                null,
                                null,
                                asked.lane(),
                                List.of(
                                        new Work.Reviewer(
                                                "Architect", Roles.ANALYST, "claude", "opus"))));
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);

        handTo(2, 1, "\"order\":{\"subAgentsMost\":1}");
        service.tick(List.of("project"));
        assertThat(ordersOf(id)).as("a reviewer's").isZero();
        for (final String wrong : List.of("5", "-1", "1.5", "\"2\"", "null")) {
            handTo(1, 1, "\"order\":{\"subAgentsMost\":" + wrong + "}");
            service.tick(List.of("project"));
            assertThat(ordersOf(id)).as(wrong).isZero();
            assertThat(journal.events(analysis).getLast())
                    .as("%s is told to its agent, never passed over", wrong)
                    .isInstanceOfSatisfying(
                            Event.ResultTaken.class,
                            taken ->
                                    assertThat(taken.faults())
                                            .singleElement()
                                            .asString()
                                            .contains("subAgentsMost"));
        }
        handTo(1, 1, "\"order\":{\"subAgentsMost\":4}");
        service.tick(List.of("project"));
        assertThat(ordersOf(id)).as("the most there is, of the lane's agent").isEqualTo(1);
    }

    /** ST1's second issue in a repository of its own, so the draft has two lanes. */
    private static Board twoLanes() {
        final Board one = startBoard();
        return new Board(
                one.revision(),
                one.workflow(),
                one.stories(),
                one.issues().stream()
                        .map(
                                issue ->
                                        issue.id().equals("AA2")
                                                ? PlanDraftHttpTest.issue("AA2", "beta", 30.0)
                                                : issue)
                        .toList(),
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("project", "alpha", "beta")));
    }

    /** The lanes a plan's answer names, each with its most. */
    private static List<String> lanes(final JsonNode plan) {
        return plan.path("lanes")
                .valueStream()
                .map(
                        lane ->
                                lane.path("lane").asString()
                                        + "="
                                        + lane.path("subAgentsMost").asInt(-1))
                .toList();
    }

    /** The lanes the Plans page lists of a plan. */
    private List<String> listedLanes(final String id) {
        return new PlanListService(projects, (project, since) -> List.of())
                .list().plans().stream()
                        .filter(summary -> summary.id().equals(id))
                        .flatMap(summary -> summary.lanes().stream())
                        .map(lane -> lane.lane() + "=" + lane.subAgentsMost())
                        .toList();
    }

    @Test
    void anOrderWhoseBlockersCloseACircleIsRefused() throws Exception {
        // Harm: two issues of the plan wait on each other, so neither ever starts.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);

        giveAll(
                "\"order\":{\"blockers\":[{\"issue\":\"AA1\",\"blocker\":\"AA2\",\"added\":true},"
                        + "{\"issue\":\"AA2\",\"blocker\":\"AA1\",\"added\":true}]}");

        assertThat(ordersOf(id)).as("nothing applied").isZero();
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .isEqualTo(1);
    }

    @Test
    void anOrderLargerThanOneChangeOfTheDraftIsRefusedToItsAgentAndNotTriedAgain()
            throws Exception {
        // Harm: a result the draft can never take is kept as sound and applied again at every
        // start, failing each time, while its agent is told nothing.
        final List<String> ids = new ArrayList<>();
        final List<Map<String, String>> issues = new ArrayList<>();
        final List<Map<String, Object>> blockers = new ArrayList<>();
        for (int at = 0; at < 145; at++) {
            final String issue = "porelo-message-matrix#" + (1000 + at);
            ids.forEach(by -> blockers.add(Map.of("issue", issue, "blocker", by, "added", true)));
            ids.add(issue);
            issues.add(Map.of("issue", issue, "story", "ST1"));
        }
        board =
                new Board(
                        new Revision("board@2"),
                        board.workflow(),
                        List.of(PlanDraftHttpTest.story("ST1", ids.toArray(String[]::new))),
                        ids.stream().map(id -> PlanDraftHttpTest.issue(id, 30.0)).toList(),
                        board.repositories());
        final JsonNode draft =
                json(send(post(PLANS), JSON.writeValueAsString(Map.of("issues", issues))), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);

        giveAllStopped("\"order\":{\"blockers\":" + JSON.writeValueAsString(blockers) + "}");
        restart();

        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .as("no revision formed")
                .isEqualTo(1);
        assertThat(ordersOf(id)).as("nothing applied").isZero();
        assertThat(journal.events(analysis))
                .filteredOn(Event.ResultTaken.class::isInstance)
                .as("each result kept as refused, with its reason")
                .isNotEmpty()
                .allSatisfy(
                        event ->
                                assertThat(((Event.ResultTaken) event).faults())
                                        .singleElement()
                                        .asString()
                                        .startsWith("order: "));
    }

    @Test
    void aRefusedBlockerWriteReleasesNothing() throws Exception {
        // Harm: the plan runs without the blocker its analysis set.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        giveAll(ORDER);
        accepted(analysis);
        refuseBlockers = true;

        final long seen =
                json(send(get(PLANS + "/" + id + "/draft"), null), 200).path("revision").asLong();
        assertThat(release(id, seen).getStatus()).as("refused").isGreaterThanOrEqualTo(400);

        assertThat(board.issue("AA1").orElseThrow().plan()).as("its marks cleared").isNull();
        assertThat(json(send(get(PLANS + "/" + id + "/draft"), null), 200).path("id").asString())
                .as("still a draft")
                .isEqualTo(id);
    }

    @Test
    void aChangeOfTheDraftsStoriesEndsItsAnalysisAndMakesANewOneAlsoOnceAccepted()
            throws Exception {
        // Harm: a draft is released on the analysis of other stories than it holds.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String first = draft.path("draftAnalysis").asString();
        accepted(first);

        final JsonNode changed =
                json(
                        send(
                                put(PLANS + "/" + id + "/draft"),
                                "{\"seen\":{\"revision\":"
                                        + draft.path("revision").asLong()
                                        + "},\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA3\",\"story\":\"ST2\"}]}"),
                        200);

        final String second = changed.path("draftAnalysis").asString();
        assertThat(second).as("a new analysis").isNotBlank().isNotEqualTo(first);
        assertThat(json(read(ANALYSES + "/" + first), 200).path("state").asString())
                .as("the accepted one ended")
                .isEqualTo("ENDED");
        assertThat(changed.path("checks").findValuesAsString("kind"))
                .as("the gate open again")
                .contains("ANALYSIS_NOT_ACCEPTED");
    }

    @Test
    void anAcceptedDraftAnalysisMovesOnlyTheIssuesWaitingForAnAnalysis() throws Exception {
        // Harm: an issue the draft's analysis covered waits for an analysis of its own, or one
        // in the backlog leaves it, so the draft can never be released.
        final JsonNode draft =
                json(
                        send(
                                post(PLANS),
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA3\",\"story\":\"ST2\"}]}"),
                        200);

        final String analysis = draft.path("draftAnalysis").asString();
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("movesTo").asString())
                .as("where its acceptance moves them, told before it")
                .isEqualTo("Analyzed");

        accepted(analysis);

        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("movesTo").asString())
                .as("where it moved them")
                .isEqualTo("Analyzed");
        assertThat(board.issue("AA1").orElseThrow().state()).isEqualTo("Backlog");
        assertThat(board.issue("AA3").orElseThrow().state()).isEqualTo("Analyzed");
    }

    @Test
    void aDraftDeletedWhileItsAnalysisIsAcceptedKeepsItsIssuesWhereTheyStand() throws Exception {
        // Harm: the issues of a plan the person deleted move on all the same, at once or at a
        // later poll, or its analysis stands on with no draft.
        final JsonNode draft =
                json(
                        send(post(PLANS), "{\"issues\":[{\"issue\":\"AA3\",\"story\":\"ST2\"}]}"),
                        200);
        final String plan = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        final AtomicInteger deleted = new AtomicInteger();
        atText =
                () -> {
                    atText = () -> {};
                    final Thread person =
                            Thread.ofVirtual()
                                    .start(
                                            () -> {
                                                try {
                                                    deleted.set(
                                                            mvc.perform(
                                                                            delete(
                                                                                            PLANS
                                                                                                    + "/"
                                                                                                    + plan
                                                                                                    + "/draft?seen="
                                                                                                    + draft.path(
                                                                                                                    "revision")
                                                                                                            .asLong())
                                                                                    .with(
                                                                                            PersonCalls
                                                                                                    .mvc()))
                                                                    .andReturn()
                                                                    .getResponse()
                                                                    .getStatus());
                                                } catch (final Exception failed) {
                                                    throw new IllegalStateException(failed);
                                                }
                                            });
                    try {
                        person.join(java.time.Duration.ofSeconds(5));
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                    assertThat(deleted).as("the draft deleted meanwhile").hasValue(204);
                };

        accepted(analysis);
        service.tick(List.of("project"));

        assertThat(deleted).as("the draft was deleted during the acceptance").hasValue(204);
        assertThat(board.issue("AA3").orElseThrow().state()).as("not moved").isEqualTo("Idea");
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("state").asString())
                .as("the analysis ended with its draft")
                .isEqualTo("ENDED");
    }

    @Test
    void aStopAfterATakenOrderBeforeTheDraftChangedAppliesItOnceAtTheRestart() throws Exception {
        // Harm: an order the agent gave is lost at a stop, or applied twice.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        journal.stopAfter = Event.ResultTaken.class;

        giveAllStopped(ORDER);
        assertThat(ordersOf(id)).as("not applied before the stop").isZero();

        restart();
        json(read(ANALYSES + "/" + analysis), 200);

        assertThat(ordersOf(id)).as("applied once").isEqualTo(1);
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .isEqualTo(2);
    }

    @Test
    void aStopAfterTheDraftChangedBeforeTheRevisionFormsItOnceAtTheRestart() throws Exception {
        // Harm: the draft carries the order but the analysis never forms its revision, or forms
        // it with the order written twice.
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String analysis = draft.path("draftAnalysis").asString();
        json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        journal.refuse = Event.Revised.class;

        giveAllStopped(ORDER);
        assertThat(ordersOf(id)).as("applied before the stop").isEqualTo(1);
        journal.refuse = null;

        restart();
        json(read(ANALYSES + "/" + analysis), 200);

        assertThat(ordersOf(id)).as("not applied again").isEqualTo(1);
        assertThat(json(read(ANALYSES + "/" + analysis), 200).path("revision").asInt())
                .as("the revision formed")
                .isEqualTo(2);
    }

    @Test
    void aDeletedDraftsAnalysisLeavesTheProjectsOtherAnalysesOpenAfterARestart() throws Exception {
        // Harm: a restart fails on the analysis of a draft that is gone, and every analysis of
        // the project with it.
        final JsonNode gone = json(send(post(PLANS), BOTH), 200);
        final JsonNode kept =
                json(
                        send(post(PLANS), "{\"issues\":[{\"issue\":\"AA3\",\"story\":\"ST2\"}]}"),
                        200);
        final MockHttpServletResponse deleted =
                mvc.perform(
                                delete(
                                                PLANS
                                                        + "/"
                                                        + gone.path("id").asString()
                                                        + "/draft?seen="
                                                        + gone.path("revision").asLong())
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(deleted.getStatus()).as(deleted.getContentAsString()).isEqualTo(204);

        restart();

        assertThat(
                        json(read(ANALYSES + "/" + kept.path("draftAnalysis").asString()), 200)
                                .path("state")
                                .asString())
                .isEqualTo("MADE");
        assertThat(
                        json(read(ANALYSES + "/" + gone.path("draftAnalysis").asString()), 200)
                                .path("state")
                                .asString())
                .as("the deleted draft's analysis ended, and read again so")
                .isEqualTo("ENDED");
    }

    @Test
    void aDraftWhoseIdGivesNoChatNameCannotBeAnalyzed() {
        // Harm: a draft is written whose analysis can never be made, so it is never released.
        final org.fuin.porelo.planner.core.Plans draft =
                Objects.requireNonNull(projects.work("project").plans("x".repeat(60)));
        final long seen =
                draft.setDraft(
                                null,
                                new org.fuin.porelo.planner.core.plan.Scope(
                                        List.of(
                                                new org.fuin.porelo.planner.core.plan.Scope.Entry(
                                                        "AA3", null))),
                                "project")
                        .revision();
        assertThatThrownBy(
                        () ->
                                projects.work("project")
                                        .releases()
                                        .set(
                                                draft,
                                                seen,
                                                new org.fuin.porelo.planner.core.plan.Scope(
                                                        List.of(
                                                                new org.fuin.porelo.planner.core
                                                                        .plan.Scope.Entry(
                                                                        "AA1", "ST1"))),
                                                "project"))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.core.WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
    }

    @Test
    void onlyThePersonsReadMakesTheAnalysisADraftLacks() throws Exception {
        // Harm: an agent's read makes an analysis, which agents are refused to make; or the
        // person's makes none, and the draft can never be released.
        journal.failing =
                new java.io.UncheckedIOException(
                        "The analysis a1 could not be written: /home/x/analyses: No space left",
                        new java.io.IOException("No space left"));
        final JsonNode draft = json(send(post(PLANS), BOTH), 200);
        final String id = draft.path("id").asString();
        final String reason = "The planner could not read or write its analyses on this computer";
        assertNotMade(draft, reason);
        journal.failing = null;

        assertNotMade(readByATask(id), reason);
        assertThat(journal.analyses()).as("none made by the agent").isEmpty();
        assertThat(listedChecks(id))
                .as("the Plans page's words")
                .containsExactly("The plan's analysis could not be made: " + reason + ".");
        assertThat(journal.analyses()).as("none made by the list").isEmpty();

        final JsonNode read = json(send(get(PLANS + "/" + id + "/draft"), null), 200);

        assertThat(journal.analyses())
                .as("the one the person's read made")
                .containsExactly(read.path("draftAnalysis").asString());
        assertThat(read.path("checks").findValuesAsString("kind"))
                .containsExactly("ANALYSIS_NOT_ACCEPTED");
        assertThat(read.path("checks").findValuesAsString("names"))
                .containsExactly(read.path("draftAnalysis").asString());
    }

    @Test
    void aDraftOfAStoryTheBoardLostNamesThatStoryAsTheReason() throws Exception {
        // Harm: the person cannot tell what to change so that the draft gets its analysis.
        final JsonNode draft =
                json(
                        send(post(PLANS), "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST9\"}]}"),
                        200);

        assertThat(draft.path("checks").findValuesAsString("names"))
                .contains("The story ST9 is not on the board");
        assertThat(draft.path("checks").findValuesAsString("kind")).contains("ANALYSIS_NOT_MADE");
    }

    // -- Helpers --

    /** The draft's one open check says why it has no analysis, and the draft names none. */
    private static void assertNotMade(final JsonNode draft, final String reason) {
        assertThat(draft.has("draftAnalysis")).as("no analysis named").isFalse();
        assertThat(draft.path("checks"))
                .singleElement()
                .satisfies(
                        check -> {
                            assertThat(check.path("kind").asString())
                                    .isEqualTo("ANALYSIS_NOT_MADE");
                            assertThat(check.path("issue").asString()).isEqualTo("AA1");
                            assertThat(check.path("names").asString()).isEqualTo(reason);
                            assertThat(check.path("settles")).isEmpty();
                        });
    }

    /** The draft as a Porelo task reads it, its caller set as the access filter sets it. */
    private JsonNode readByATask(final String id) throws Exception {
        final MockMvc task =
                MockMvcBuilders.standaloneSetup(
                                new PlanController(new PlanService(projects, changes)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        return json(
                task.perform(
                                get(PLANS + "/" + id + "/draft")
                                        .requestAttr(
                                                Caller.ATTRIBUTE,
                                                new Caller("task:project:task-1")))
                        .andReturn()
                        .getResponse(),
                200);
    }

    /** AA2 first, AA1 blocked by AA2. */
    private static final String ORDER =
            "\"order\":{\"moves\":[{\"issue\":\"AA2\",\"place\":1}],"
                    + "\"blockers\":[{\"issue\":\"AA1\",\"blocker\":\"AA2\",\"added\":true}]}";

    private static Board startBoard() {
        return new Board(
                new Revision("board@1"),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "In analysis",
                                        "Analyzed",
                                        "Backlog",
                                        "Building",
                                        "Review",
                                        "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Building"))
                        .marked(List.of("In analysis", "Building"), "Review"),
                List.of(
                        PlanDraftHttpTest.story("ST1", "AA1", "AA2"),
                        PlanDraftHttpTest.story("ST2", "AA3")),
                List.of(
                        PlanDraftHttpTest.issue("AA1", 60.0),
                        PlanDraftHttpTest.issue("AA2", 30.0),
                        PlanDraftHttpTest.issue("AA3", 20.0).withState("Idea")),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")));
    }

    private Map<String, Object> answer(final FakePorelo.Asked call) {
        return switch (call.method()) {
            case "StockLeft" -> {
                final List<Map<String, Object>> left = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    left.add(Map.of());
                }
                yield Map.of("left", left);
            }
            case "Start" -> {
                final String container = "task-" + containers.incrementAndGet();
                records.add(
                        new TaskRecord(
                                        container, container, "project", null, List.of(), START,
                                        null, null, List.of(), null, null, null, null)
                                .withTokens(new TaskTokens(1000L, 1, 0)));
                yield Map.of("container", container);
            }
            case "Result" -> {
                final String content = results.get(String.valueOf(call.parameters().get("task")));
                yield content == null
                        ? Map.of("state", "none")
                        : Map.of("state", "handed", "content", content);
            }
            // Every task started goes on.
            case "List" ->
                    Map.of(
                            "tasks",
                            java.util.stream.IntStream.rangeClosed(1, containers.get())
                                    .mapToObj(
                                            number ->
                                                    Map.of(
                                                            "name",
                                                            "task-" + number,
                                                            "project",
                                                            "project",
                                                            "running",
                                                            true))
                                    .toList());
            case "Stop" -> {
                yield Map.of("outcome", "STOPPED");
            }
            default -> Map.of();
        };
    }

    /** Each started agent hands in a result with the member given, and the poll takes it. */
    private void giveAll(final String member) {
        hand(member);
        service.tick(List.of("project"));
    }

    /** As {@link #giveAll}, the poll stopped by the journal. */
    private void giveAllStopped(final String member) {
        hand(member);
        try {
            service.tick(List.of("project"));
        } catch (final RuntimeException | Stopped stopped) {
            // The stop the journal made.
        }
    }

    private void hand(final String member) {
        hand(1, member);
    }

    private void hand(final int revision, final String member) {
        for (int task = 1; task <= containers.get(); task++) {
            handTo(task, revision, member);
        }
    }

    /** One agent's result; the lanes' agents are started in their names' order, then reviewers. */
    private void handTo(final int task, final int revision, final String member) {
        results.put(
                "task-" + task,
                "{\"format\":\"porelo-analysis-result-1\",\"revision\":"
                        + revision
                        + ","
                        + "\"state\":\"DONE\","
                        + member
                        + "}");
    }

    /**
     * Accepts the analysis once its agents ran and each gave a result to its revision, with nothing
     * more to say.
     */
    private void accepted(final String analysis) throws Exception {
        final JsonNode view = json(read(ANALYSES + "/" + analysis), 200);
        if ("MADE".equals(view.path("state").asString())) {
            json(send(post(ANALYSES + "/" + analysis + "/start"), ""), 200);
        }
        hand(view.path("revision").asInt(), plans(view));
        service.tick(List.of("project"));
        json(accepting(analysis), 200);
    }

    /** An analysis of each issue of the analysis's stories. */
    private String plans(final JsonNode view) {
        final List<String> plans = new ArrayList<>();
        view.path("stories")
                .forEach(
                        story ->
                                board.story(story.asString())
                                        .orElseThrow()
                                        .issues()
                                        .forEach(
                                                issue ->
                                                        plans.add(
                                                                "{\"id\":\"i-"
                                                                        + issue
                                                                        + "\",\"issue\":\""
                                                                        + issue
                                                                        + "\",\"plan\":\"Do it.\","
                                                                        + "\"size\":\"S\","
                                                                        + "\"estimate\":30,"
                                                                        + "\"toCheck\":[]}")));
        return "\"issues\":[" + String.join(",", plans) + "]";
    }

    /** Accepts the analysis with each point the person has not decided. */
    private RequestBuilder accepting(final String analysis) throws Exception {
        final List<String> undecided = new ArrayList<>();
        for (final JsonNode point : json(read(ANALYSES + "/" + analysis), 200).path("points")) {
            if (point.path("standing").asString().equals("OPEN")) {
                undecided.add(point.path("key").asString());
            }
        }
        return send(
                post(ANALYSES + "/" + analysis + "/accept"),
                JSON.writeValueAsString(Map.of("undecided", undecided)));
    }

    private List<PlanEvent> kept(final String id) {
        final Plans plans = Objects.requireNonNull(projects.work("project").plans(id));
        return plans.kept();
    }

    /** The person's change of how ST1 is worked, its issues left as they are. */
    private static void changeMode(final Plans plans, final String mode) {
        final var draft = plans.draft("project");
        plans.setDraft(draft.revision(), draft.scope(), Map.of("ST1", mode), "project");
    }

    /** The draft changes the agents' order made. */
    private long ordersOf(final String id) {
        return kept(id).stream()
                .filter(event -> event.maker().kind() == Maker.Kind.PLANNER)
                .filter(event -> event.kind() == EventKind.DRAFT_CHANGED)
                .count();
    }

    /** The words of a draft's checks the Plans page lists. */
    private List<String> listedChecks(final String id) {
        final List<String> words = new ArrayList<>();
        for (final var summary :
                new PlanListService(projects, (project, since) -> List.of()).list().plans()) {
            if (summary.id().equals(id) && summary.checks() != null) {
                summary.checks().forEach(check -> words.add(check.text()));
            }
        }
        return words;
    }

    private List<String> methods() {
        return porelo.asked.stream().map(FakePorelo.Asked::method).toList();
    }

    private MockHttpServletResponse release(final String id, final long seen) throws Exception {
        return mvc.perform(
                        post(PLANS + "/" + id + "/release")
                                .contentType("application/json")
                                .content(
                                        "{\"seen\":{\"revision\":"
                                                + seen
                                                + "},\"end\":\""
                                                + PlanEnds.END
                                                + "\","
                                                + "\"tokens\":600000000,\"deputy\":false}")
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static RequestBuilder send(
            final org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
                    request,
            final @Nullable String body) {
        return body == null
                ? request.with(PersonCalls.mvc())
                : request.contentType("application/json").content(body).with(PersonCalls.mvc());
    }

    private static RequestBuilder read(final String path) {
        return get(path).with(PersonCalls.mvc());
    }

    private JsonNode json(final RequestBuilder request, final int status) throws Exception {
        return json(mvc.perform(request).andReturn().getResponse(), status);
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /** The planner stopped, which nothing on the way catches. */
    private static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** Keeps the analyses' events in memory, and stops as told. */
    private static final class StoppingJournal implements Journal {
        private final Map<String, List<Event>> events = new LinkedHashMap<>();

        /** Stops the planner once an event of this kind is kept. */
        volatile @Nullable Class<? extends Event> stopAfter;

        /** Refuses to keep an event of this kind, as a stop before it was written. */
        volatile @Nullable Class<? extends Event> refuse;

        /** What each write fails with while set, as on a full disk. */
        volatile @Nullable RuntimeException failing;

        @Override
        public synchronized void append(final String analysis, final Event event) {
            final @Nullable RuntimeException full = failing;
            if (full != null) {
                throw full;
            }
            final @Nullable Class<? extends Event> refused = refuse;
            if (refused != null && refused.isInstance(event)) {
                throw new Stopped();
            }
            events.computeIfAbsent(analysis, any -> new ArrayList<>())
                    .add(AnalysisCodec.read(AnalysisCodec.write(event)));
            final @Nullable Class<? extends Event> stop = stopAfter;
            if (stop != null && stop.isInstance(event)) {
                stopAfter = null;
                throw new Stopped();
            }
        }

        @Override
        public synchronized List<String> analyses() {
            return List.copyOf(events.keySet());
        }

        @Override
        public synchronized List<Event> events(final String analysis) {
            return List.copyOf(events.getOrDefault(analysis, List.of()));
        }

        @Override
        public String text(final Result.Point point) {
            return AnalysisCodec.text(point);
        }

        @Override
        public String text(final Result.Question question) {
            return AnalysisCodec.text(question);
        }
    }
}
