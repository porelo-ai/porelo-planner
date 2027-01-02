package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.contracts.planner.PlanReason;
import org.fuin.porelo.contracts.planner.PlanStock;
import org.fuin.porelo.contracts.planner.PlanSummary;
import org.fuin.porelo.contracts.planner.PlanSummaryBounds;
import org.fuin.porelo.contracts.planner.PlanSummaryStory;
import org.fuin.porelo.contracts.planner.PlansList;
import org.fuin.porelo.contracts.planner.ProjectWorkNeed;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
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
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.plan.StoryHolds;
import org.fuin.porelo.planner.core.plan.UsageBoundSet;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Lists every plan of every project the planner plans, each summed up; a read never waits for a
 * writer or a board.
 */
@Service
public class PlanListService {

    private static final Logger LOG = LoggerFactory.getLogger(PlanListService.class);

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

    private final WorkProjects projects;
    private final Records records;
    private final Clock clock;

    private @Nullable FixedPlans fixed;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param records Porelo's task records, which the tokens a plan used are summed from
     */
    @Autowired
    public PlanListService(final WorkProjects projects, final Records records) {
        this(projects, records, Clock.systemUTC());
    }

    /**
     * Makes the service over a clock.
     *
     * @param projects the projects the planner plans
     * @param records Porelo's task records
     * @param clock the time source
     */
    PlanListService(final WorkProjects projects, final Records records, final Clock clock) {
        this.projects = projects;
        this.records = records;
        this.clock = clock;
    }

    /**
     * Takes the plans answered in place of the projects' own in the mock mode.
     *
     * @param plans the fixed plans
     */
    @Autowired
    void fixed(final FixedPlans plans) {
        this.fixed = plans;
    }

    /**
     * Refuses as {@link #list} does before it reads anything: nothing in the mock mode.
     *
     * @throws WorkRefusal {@code PlansNeedHomeserver} without the Matrix homeserver, {@code
     *     InstallationUnreadable} while it cannot be read
     */
    public void requirePlans() {
        if (FixedPlans.answered(fixed) == null) {
            projects.installationForPlans().requirePlans();
        }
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
        requirePlans();
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            return mock.plans();
        }
        final List<PlanSummary> all = new ArrayList<>();
        for (final String project : projects.names()) {
            all.addAll(of(project));
        }
        return new PlansList(all);
    }

    /** One plan of a project as its files give it. */
    private record Read(Plan plan, Plans plans) {}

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
                    read.add(new Read(listed.plan(), each));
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
        final ProjectWorkReply answered =
                ProjectWorks.of(
                        board,
                        work.rules().current(),
                        snapshot,
                        TaskHelds.Counts.NONE,
                        work.endedPlans(snapshot),
                        KeyStocks.unavailable(),
                        project,
                        null,
                        null,
                        null,
                        null);
        final List<String> asking =
                answered.needsYou().stream().map(ProjectWorkNeed::issue).toList();
        // A plan of which an issue waits for a key asks the person once.
        final java.util.Set<String> plansAsking = new java.util.HashSet<>();
        final @Nullable List<PlanStock> stocks = answered.planStocks();
        if (stocks != null) {
            stocks.stream()
                    .filter(PlanStock::needsYou)
                    .forEach(stock -> plansAsking.add(stock.plan()));
        }
        // Each log before the records, as the runs: a task started meanwhile has no record yet.
        final Map<String, java.util.@Nullable Set<String>> startedOf = new LinkedHashMap<>();
        for (final Read each : read) {
            if (each.plan().state() != PlanState.DRAFT) {
                startedOf.put(each.plan().id(), started(project, each));
            }
        }
        final @Nullable List<TaskRecord> tasks =
                PlanUsages.since(project, read.stream().map(Read::plan).toList(), records);
        final Instant now = clock.instant();
        final Map<String, String> held =
                StoryHolds.of(read.stream().map(Read::plan).toList(), snapshot);
        final List<PlanSummary> summaries = new ArrayList<>();
        for (final Read each : read) {
            final Plan plan = each.plan();
            final boolean draft = plan.state() == PlanState.DRAFT;
            final @Nullable Instant end = ended.get(plan.id());
            final @Nullable Reason why = plan.ended();
            final java.util.@Nullable Set<String> started = startedOf.get(plan.id());
            final @Nullable List<TaskRecord> counted =
                    draft ? tasks : UsageBoundSet.counted(boundSet(project, each), tasks);
            final @Nullable PlanUsage usage =
                    plan.running() ? PlanUsage.of(plan, snapshot.runs(), started, counted) : null;
            final boolean overBound = usage != null && !usage.reached().isEmpty();
            summaries.add(
                    new PlanSummary(
                            plan.id(),
                            plan.name(),
                            plan.state().name(),
                            project,
                            plan.revision(),
                            stories(plan, board),
                            plan.scope().ids().size(),
                            AnswerValues.whole(built(plan, board)),
                            new PlanSummaryBounds(
                                    plan.bounds().end().toString(), plan.bounds().tokens()),
                            draft ? plan.started().toString() : null,
                            draft ? null : plan.started().toString(),
                            end == null ? null : end.toString(),
                            why == null ? null : new PlanReason(why.code(), why.text()),
                            share(PlanList.timeUsed(plan, end, now)),
                            draft || counted == null
                                    ? null
                                    : PlanList.tokensUsed(plan, snapshot.runs(), started, counted),
                            (int) asking.stream().filter(plan.scope()::holds).count()
                                    + (overBound || plansAsking.contains(plan.id()) ? 1 : 0),
                            PlanService.lanes(
                                    plan, id -> board == null ? Optional.empty() : board.issue(id)),
                            draft && board != null
                                    ? checks(
                                            projects.work(project),
                                            plan,
                                            board,
                                            projects.host(),
                                            marks(project),
                                            held)
                                    : null));
        }
        return summaries;
    }

    /** The offers a plan's log names as started, or null where it does not tell them all. */
    private static java.util.@Nullable Set<String> started(final String project, final Read read) {
        try {
            return read.plans().startedOffers();
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        }
    }

    /** When the person last set the plan's usage bound, or null where they never did. */
    private static @Nullable UsageBoundSet boundSet(final String project, final Read read) {
        try {
            return read.plans().usageBoundSet();
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        }
    }

    /** A share as the answer writes it, to four places; none for none. */
    private static @Nullable Double share(final @Nullable Double share) {
        return share == null
                ? null
                : (Double)
                        java.math.BigDecimal.valueOf(share)
                                .setScale(4, java.math.RoundingMode.HALF_UP)
                                .doubleValue();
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
            final WorkRun work,
            final Plan draft,
            final Board board,
            final String host,
            final boolean marks,
            final Map<String, String> held) {
        return work.draftChecked(DraftCheck.check(draft, board, host, marks, held), draft).stream()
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
            case ANALYSIS_NOT_ACCEPTED -> "The plan's analysis is not accepted yet.";
            case ANALYSIS_NOT_MADE ->
                    "The plan's analysis could not be made"
                            + (names == null ? "" : ": " + names)
                            + ".";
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
            case STORY_HELD ->
                    issue
                            + "'s story is held by "
                            + (names == null ? "another running plan" : "the running plan " + names)
                            + ".";
        };
    }
}
