package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.app.answers.PlanLane;
import org.fuin.porelo.planner.app.answers.PlanReason;
import org.fuin.porelo.planner.app.answers.PlanSummary;
import org.fuin.porelo.planner.app.answers.PlanSummaryBounds;
import org.fuin.porelo.planner.app.answers.PlanSummaryStory;
import org.fuin.porelo.planner.app.answers.PlansList;
import org.fuin.porelo.planner.app.answers.ProjectWorkNeed;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.mock.MockStore;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanList;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Lists every plan of every project the planner plans, each summed up; a read never waits for a
 * writer or a board.
 */
@Service
public class PlanListService {

    private static final Logger LOG = LoggerFactory.getLogger(PlanListService.class);

    /** The mock mode's five plans, their times counted from {@link #MOCK_START}. */
    static final String MOCK_PLANS = "mock/plans.json";

    /** The start of the mock round, which a read moves to 90 minutes before its own time. */
    private static final Instant MOCK_START = Instant.parse("2026-01-01T14:00:00Z");

    /** The mock plan getPlan answers, whose name a rename in the mock mode changes. */
    private static final String MOCK_PLAN_ID = "mock-plan";

    /** Porelo's task records of a project, from a time on. */
    @FunctionalInterface
    public interface Records {

        /**
         * The records of a project's tasks started since a time.
         *
         * @param project the project
         * @param since the time
         * @return the records
         * @throws TaskRecords.Unanswered when Porelo does not answer
         */
        List<TaskRecord> since(String project, Instant since);
    }

    private final Projects projects;
    private final Records records;
    private final Clock clock;

    private JsonMapper json = JsonMapper.builder().build();
    private @Nullable ObjectProvider<MockMode> mock;
    private @Nullable ObjectProvider<MockStore> mockStore;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param records Porelo's task records, which the tokens a plan used are summed from
     */
    @Autowired
    public PlanListService(final Projects projects, final Records records) {
        this(projects, records, Clock.systemUTC());
    }

    /**
     * Makes the service over a clock.
     *
     * @param projects the projects the planner plans
     * @param records Porelo's task records
     * @param clock the time source
     */
    PlanListService(final Projects projects, final Records records, final Clock clock) {
        this.projects = projects;
        this.records = records;
        this.clock = clock;
    }

    /**
     * Reads the mock plans with the application's HTTP mapper.
     *
     * @param json the mapper
     */
    @Autowired
    void json(final JsonMapper json) {
        this.json = json;
    }

    /**
     * Takes the mock mode, which answers five fixed plans.
     *
     * @param mock present only when the planner was started with {@code --mock}
     */
    @Autowired
    void mock(final ObjectProvider<MockMode> mock) {
        this.mock = mock;
    }

    /**
     * Takes the mock store, which keeps a rename of the mock plan until its reset.
     *
     * @param mockStore made only when the planner was started with {@code --mock}
     */
    @Autowired
    void mockStore(final ObjectProvider<MockStore> mockStore) {
        this.mockStore = mockStore;
    }

    /**
     * Every plan of every project, by project name, then in the order they started or were drafted.
     *
     * @return the plans
     * @throws WorkRefusal {@code PlansNeedHomeserver} without the Matrix homeserver, before
     *     anything is read, {@code InstallationUnreadable} while it cannot be read, {@code
     *     WorkRecordUnavailable} when a project's plans' files cannot be read
     */
    public PlansList list() {
        if (mock != null && mock.getIfAvailable() != null) {
            return mockList();
        }
        projects.installationForPlans().requirePlans();
        final List<PlanSummary> all = new ArrayList<>();
        for (final String project : projects.names()) {
            all.addAll(of(project));
        }
        return new PlansList(all);
    }

    /** One plan of a project as its files give it. */
    private record Read(Plan plan) {}

    /** The plans of one project, summed up; none for a project retired meanwhile. */
    private List<PlanSummary> of(final String project) {
        final WorkRun work;
        try {
            work = projects.work(project);
        } catch (final Refusal retired) {
            return List.of();
        }
        final List<Read> read = new ArrayList<>();
        final Map<String, @Nullable Instant> ended = new LinkedHashMap<>();
        try {
            for (final Plans each : work.allPlans()) {
                // The plan and when it ended from one snapshot of the work record, so an end it
                // carries that the plan's log has not taken yet names when the plan ended.
                final Plans.@Nullable Listed listed = each.listed();
                // A deleted draft is answered by no plan path, so its row would open nothing.
                if (listed != null && !Plans.deleted(listed.plan())) {
                    read.add(new Read(listed.plan()));
                    ended.put(listed.plan().id(), listed.ended());
                }
            }
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException keepsNone) {
            // A work record that keeps no plan, as getPlan answers it: the project has none.
            return List.of();
        }
        if (read.isEmpty()) {
            return List.of();
        }
        read.sort(
                Comparator.comparing((Read each) -> each.plan().started())
                        .thenComparing(each -> each.plan().id()));
        final Snapshot snapshot = work.snapshot();
        final @Nullable Board board = held(project);
        final List<String> asking =
                ProjectWorks.of(
                                board,
                                work.rules().current(),
                                snapshot,
                                TaskHelds.Counts.NONE,
                                KeyStocks.unavailable(),
                                project,
                                null,
                                null,
                                null,
                                null)
                        .needsYou()
                        .stream()
                        .map(ProjectWorkNeed::issue)
                        .toList();
        final @Nullable List<TaskRecord> tasks = tasks(project, read);
        final Instant now = clock.instant();
        final List<PlanSummary> summaries = new ArrayList<>();
        for (final Read each : read) {
            final Plan plan = each.plan();
            final boolean draft = plan.state() == PlanState.DRAFT;
            final @Nullable Instant end = ended.get(plan.id());
            final @Nullable Reason why = plan.ended();
            summaries.add(
                    new PlanSummary(
                            plan.id(),
                            plan.name(),
                            PlanSummary.StateEnum.fromValue(plan.state().name()),
                            project,
                            plan.revision(),
                            stories(plan, board),
                            plan.scope().ids().size(),
                            built(plan, board),
                            new PlanSummaryBounds(
                                    plan.bounds().end().toString(), plan.bounds().tokens()),
                            draft ? null : plan.started().toString(),
                            end == null ? null : end.toString(),
                            why == null ? null : new PlanReason(why.code(), why.text()),
                            share(PlanList.timeUsed(plan, end, now)),
                            draft || tasks == null
                                    ? null
                                    : PlanList.tokensUsed(plan, snapshot.runs(), tasks),
                            (int) asking.stream().filter(plan.scope()::holds).count(),
                            List.<PlanLane>of(),
                            draft && board != null
                                    ? checks(plan, board, projects.host(), marks(project))
                                    : null));
        }
        return summaries;
    }

    /** A share as the answer writes it, to four places; none for none. */
    private static java.math.@Nullable BigDecimal share(final @Nullable Double share) {
        return share == null
                ? null
                : java.math.BigDecimal.valueOf(share).setScale(4, java.math.RoundingMode.HALF_UP);
    }

    /**
     * Whether the project's store keeps the field {@code Plan}; a store that cannot say keeps none,
     * so its drafts are not ready.
     */
    private boolean marks(final String project) {
        try {
            return projects.store(project).keepsPlanMarks();
        } catch (final StoreException | Refusal unread) {
            return false;
        }
    }

    /**
     * The board the project's store holds, without waiting for a read; none while it holds none or
     * cannot give it.
     */
    private @Nullable Board held(final String project) {
        try {
            final PlanningStore store = projects.store(project);
            if (store.held().isEmpty()) {
                return null;
            }
            return store.board();
        } catch (final StoreException | Refusal unread) {
            return null;
        }
    }

    /**
     * The task records of the project since the first of its plans that is not a draft started;
     * null when Porelo does not answer, so that no plan's tokens read as fewer than they were.
     */
    private @Nullable List<TaskRecord> tasks(final String project, final List<Read> read) {
        final Optional<Instant> first =
                read.stream()
                        .map(Read::plan)
                        .filter(plan -> plan.state() != PlanState.DRAFT)
                        .map(Plan::started)
                        .min(Comparator.naturalOrder());
        if (first.isEmpty()) {
            return List.of();
        }
        try {
            // A task of a plan starts after its plan; the minute covers a clock read twice.
            return records.since(project, first.get().minus(Duration.ofMinutes(1)));
        } catch (final TaskRecords.Unanswered unanswered) {
            LOG.info(
                    "The tokens of the plans of {} are not known: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unanswered.getMessage())));
            return null;
        }
    }

    /** Each story of the scope, then each issue of no story, with its title where the board has. */
    private static List<PlanSummaryStory> stories(final Plan plan, final @Nullable Board board) {
        return plan.scope().storiesThenAlone().stream()
                .map(
                        owner -> {
                            final boolean alone = plan.scope().noStory(owner);
                            final @Nullable String title =
                                    board == null
                                            ? null
                                            : alone
                                                    ? board.issue(owner)
                                                            .map(Issue::title)
                                                            .orElse(null)
                                                    : board.story(owner)
                                                            .map(Story::title)
                                                            .orElse(null);
                            return new PlanSummaryStory(
                                    alone ? null : owner, alone ? owner : null, title);
                        })
                .toList();
    }

    /** How many issues of the scope stand in review or later; null while no board is held. */
    private static @Nullable Integer built(final Plan plan, final @Nullable Board board) {
        if (board == null) {
            return null;
        }
        final Optional<StoryState> rule = StoryState.of(board.workflow(), List.of());
        if (rule.isEmpty()) {
            return null;
        }
        int built = 0;
        for (final String id : plan.scope().ids()) {
            final @Nullable Issue issue = board.issue(id).orElse(null);
            if (issue != null && rule.get().reviewOrLater(issue.state())) {
                built++;
            }
        }
        return built;
    }

    /** A draft's open checks over the board, each as its kind and its words. */
    private static List<PlanReason> checks(
            final Plan draft, final Board board, final String host, final boolean marks) {
        return DraftCheck.check(draft, board, host, marks).stream()
                .map(check -> new PlanReason(check.kind().name(), words(draft, check)))
                .toList();
    }

    /** The words of a check, naming its issue and what it names besides. */
    static String words(final Plan draft, final DraftCheck.Check check) {
        final String issue = check.issue();
        final @Nullable String names = check.names();
        return switch (check.kind()) {
            case NOT_ON_BOARD -> issue + " is not on the board.";
            case NOT_IN_STORY -> {
                final @Nullable String story = draft.scope().storyOf(issue);
                yield issue + " is not in its story" + (story == null ? "" : " " + story) + ".";
            }
            case NOT_IN_BACKLOG ->
                    issue
                            + " stands in "
                            + (names == null ? "another state" : names)
                            + ", not in the backlog.";
            case NO_PLAN_FIELD ->
                    "The project's board has no text field "
                            + (names == null ? "Plan" : names)
                            + ", which a released plan marks its issues in; add it to the board to"
                            + " release a plan. A project kept in a local directory keeps no"
                            + " plans.";
            case NO_ESTIMATE -> issue + " has no estimate.";
            case DEPENDENCY_OUTSIDE ->
                    issue
                            + " waits on "
                            + (names == null ? "an issue" : names)
                            + ", which neither the draft nor a running plan holds.";
            case HELD_BY_PLAN ->
                    issue
                            + "'s Plan field names "
                            + (names == null ? "another plan" : names)
                            + ", which holds it.";
        };
    }

    /**
     * The mock mode's five plans of its two open projects, their times moved so that the mock round
     * started 90 minutes before the read, the mock plan under the name a rename gave it.
     */
    private PlansList mockList() {
        final JsonNode tree;
        try (var in =
                new org.springframework.core.io.ClassPathResource(MOCK_PLANS).getInputStream()) {
            tree = json.readTree(in);
        } catch (final java.io.IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
        PlanService.moved(
                tree, Duration.between(MOCK_START, Instant.now().minus(Duration.ofMinutes(90))));
        final @Nullable String renamed =
                mockStore == null ? null : mockStore.getObject().planName();
        if (renamed != null) {
            for (final JsonNode plan : tree.path("plans")) {
                if (MOCK_PLAN_ID.equals(plan.path("id").asString())
                        && plan instanceof ObjectNode named) {
                    named.put("name", renamed);
                }
            }
        }
        return json.treeToValue(tree, PlansList.class);
    }
}
