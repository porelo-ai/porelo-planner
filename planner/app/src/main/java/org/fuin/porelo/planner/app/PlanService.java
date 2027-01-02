package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.planner.Plan;
import org.fuin.porelo.contracts.planner.PlanBaseline;
import org.fuin.porelo.contracts.planner.PlanBounds;
import org.fuin.porelo.contracts.planner.PlanCalibration;
import org.fuin.porelo.contracts.planner.PlanCandidate;
import org.fuin.porelo.contracts.planner.PlanCandidateReason;
import org.fuin.porelo.contracts.planner.PlanCandidates;
import org.fuin.porelo.contracts.planner.PlanDone;
import org.fuin.porelo.contracts.planner.PlanDraft;
import org.fuin.porelo.contracts.planner.PlanDraftCheck;
import org.fuin.porelo.contracts.planner.PlanDraftIssue;
import org.fuin.porelo.contracts.planner.PlanEvent;
import org.fuin.porelo.contracts.planner.PlanEvents;
import org.fuin.porelo.contracts.planner.PlanInputsInForce;
import org.fuin.porelo.contracts.planner.PlanLane;
import org.fuin.porelo.contracts.planner.PlanList;
import org.fuin.porelo.contracts.planner.PlanListed;
import org.fuin.porelo.contracts.planner.PlanMaker;
import org.fuin.porelo.contracts.planner.PlanMove;
import org.fuin.porelo.contracts.planner.PlanOrder;
import org.fuin.porelo.contracts.planner.PlanPlacement;
import org.fuin.porelo.contracts.planner.PlanPlacementTask;
import org.fuin.porelo.contracts.planner.PlanPlacements;
import org.fuin.porelo.contracts.planner.PlanPreview;
import org.fuin.porelo.contracts.planner.PlanReadMark;
import org.fuin.porelo.contracts.planner.PlanReason;
import org.fuin.porelo.contracts.planner.PlanReleased;
import org.fuin.porelo.contracts.planner.PlanRemaining;
import org.fuin.porelo.contracts.planner.PlanReport;
import org.fuin.porelo.contracts.planner.PlanReportEntry;
import org.fuin.porelo.contracts.planner.PlanSpot;
import org.fuin.porelo.contracts.planner.PlanStory;
import org.fuin.porelo.contracts.planner.PlanStoryBound;
import org.fuin.porelo.contracts.planner.PlanStoryUsed;
import org.fuin.porelo.contracts.planner.PlanVariant;
import org.fuin.porelo.contracts.planner.PlanVariants;
import org.fuin.porelo.contracts.planner.ReleaseRepository;
import org.fuin.porelo.planner.core.DeputySwitches;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.plan.Baseline;
import org.fuin.porelo.planner.core.plan.Candidates;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Lists a project's plans, and reads, ends, renames and sets the inputs of the one a path names,
 * for the controller; a read never waits for a writer.
 */
@Service
public class PlanService {

    /** The most JSON characters a page of the plan's events holds, below which it stays. */
    static final int MOST_PAGE = 60_000;

    /** The characters a page holds besides its events: its members and the longest next. */
    private static final int ENVELOPE = "{\"events\":[],\"next\":}".length() + 20;

    /**
     * The characters a page of a report holds besides its entries, its numbers at their longest.
     */
    private static final int REPORT_ENVELOPE =
            "{\"since\":,\"sinceAt\":\"\",\"revision\":,\"readTo\":,\"entries\":[],\"next\":}"
                            .length()
                    + 4 * 20
                    + 40;

    private final WorkProjects projects;
    private final ChangesRegistry changes;

    private @Nullable FixedPlans fixed;

    private PlanListService.@Nullable Records records;

    private TaskHelds helds = new TaskHelds();

    private RunlessTasks runless = new RunlessTasks();

    private @Nullable PlanDeputyService deputies;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes the projects' change streams, told when the person ends a plan
     */
    public PlanService(final WorkProjects projects, final ChangesRegistry changes) {
        this.projects = projects;
        this.changes = changes;
    }

    /**
     * Refuses every plan operation, a task's tool among them, without the Matrix homeserver, before
     * its request is parsed or a plan is read; fixed plans are answered without it.
     *
     * @param project the project's checked name
     * @throws WorkRefusal PlansNeedHomeserver without the homeserver, or InstallationUnreadable
     *     with the reason the fact cannot be read
     */
    public void requireInstallation(final String project) {
        if (FixedPlans.answered(fixed) == null) {
            projects.installationForPlans().requirePlans(project);
        }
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
     * Takes Porelo's task records, which the tokens a plan used are summed from; without them the
     * figure is left out.
     *
     * @param read the records
     */
    @Autowired
    void records(final PlanListService.Records read) {
        this.records = read;
    }

    /**
     * Takes what was read of the tasks' protection, which a plan's groups and deputy show.
     *
     * @param read the tasks of the runs
     * @param others the tasks that stand in no run
     */
    @Autowired
    void protections(final TaskHelds read, final RunlessTasks others) {
        this.helds = read;
        this.runless = others;
    }

    /**
     * Takes what keeps the plans' deputies, which says how each stands; without it each is off.
     *
     * @param kept the deputies of the projects' plans
     */
    @Autowired
    void deputies(final PlanDeputyService kept) {
        this.deputies = kept;
    }

    /**
     * Switches a running plan's deputy on or off and answers the plan, without its placements.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param on whether the plan is to have a deputy
     * @return the plan after the switch
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that does not
     *     run, {@code InvalidSettings} where the work rules name no role of a deputy, {@code
     *     WorkRecordUnavailable} when the switch cannot be written
     */
    public Plan switchDeputy(final String project, final String id, final boolean on) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            throw WorkRefusal.invalidSettings("The mock board's plan has no deputy.");
        }
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan =
                    projects.work(project)
                            .deputySwitches()
                            .set(project, plans(project, id).id(), on);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        lookAfterDeputy(project);
        return alone(project, plan, false, facts(project), null);
    }

    /**
     * Has a project's deputies looked at now, and keeps it followed: a deputy starts and is stopped
     * with no window open too.
     */
    private void lookAfterDeputy(final String project) {
        changes.keepRunning(project);
        final @Nullable PlanDeputyService kept = deputies;
        if (kept != null) {
            kept.switched(project);
        }
    }

    /**
     * Gives a running plan the name the person chose and answers the plan, without its placements.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param name the new name
     * @return the plan at its revision after the rename
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that does not
     *     run, {@code PlanChanged} when the revision is not the one seen, {@code InvalidInput} for
     *     a name outside its rules, {@code WorkRecordUnavailable} when the plan's log cannot be
     *     written
     */
    public Plan rename(final String project, final String id, final long seen, final String name) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            // The mock reaches no store: it checks the name as a planner does and keeps it in
            // memory until the next reset.
            final String kept = org.fuin.porelo.planner.core.plan.PlanFold.checkedName(name);
            if (kept == null) {
                throw WorkRefusal.invalidInput(
                        project, "A plan's name is 1 to 120 characters on one line.", null);
            }
            mock.rename(kept);
            return mock.plan(false);
        }
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan = plans(project, id).rename(seen, name, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        // Nothing placed and nothing on the board changed, so no window or starter is told.
        return alone(project, plan, false, facts(project), null);
    }

    /**
     * Every plan of the project, in the order they started, the oldest first.
     *
     * @param project the project's checked name
     * @return the plans, none for a project that never had one
     * @throws WorkRefusal {@code WorkRecordUnavailable} when a plan's files cannot be read
     */
    public PlanList list(final String project) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            final Plan plan = mock.plan(false);
            return new PlanList(
                    List.of(
                            new PlanListed(
                                    plan.id(),
                                    plan.name(),
                                    plan.state(),
                                    mock.started().toString(),
                                    null)));
        }
        final List<PlanListed> listed = new java.util.ArrayList<>();
        try {
            for (final Plans plans : projects.work(project).allPlans()) {
                final Plans.@Nullable Listed read = plans.listed();
                if (read != null && !Plans.deleted(read.plan())) {
                    final org.fuin.porelo.planner.core.plan.Plan plan = read.plan();
                    final @Nullable Instant ended = read.ended();
                    listed.add(
                            new PlanListed(
                                    plan.id(),
                                    plan.name(),
                                    plan.state().name(),
                                    plan.started().toString(),
                                    ended == null ? null : ended.toString()));
                }
            }
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            // A record that keeps no plan lists none, as each plan's own read answers none.
            return new PlanList(List.of());
        }
        listed.sort(
                java.util.Comparator.comparing((PlanListed each) -> Instant.parse(each.started()))
                        .thenComparing(PlanListed::id));
        return new PlanList(listed);
    }

    /**
     * One plan of the project as last computed.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param placements whether the answer names the placements
     * @return the plan
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold, {@code
     *     WorkRecordUnavailable} when the plan's files cannot be read
     */
    public Plan plan(final String project, final String id, final boolean placements) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            return mock.plan(placements);
        }
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            final Plans found = plans(project, id);
            final org.fuin.porelo.planner.core.plan.@Nullable Plan read = found.plan();
            if (read == null) {
                throw noSuchPlan(project);
            }
            // A draft froze no calibration yet: it answers the one its release would use now, as
            // its draft's answer does.
            plan =
                    read.state() == org.fuin.porelo.planner.core.plan.PlanState.DRAFT
                            ? read.measured(
                                    found.calibrationNow(), read.analysisOf(), read.endedAt())
                            : read;
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
        return alone(project, plan, placements, facts(project), tokensUsed(project, plan));
    }

    /** The tokens a plan's tasks used, or null for a draft and where the sum is not known whole. */
    private @Nullable Long tokensUsed(
            final String project, final org.fuin.porelo.planner.core.plan.Plan plan) {
        final PlanListService.@Nullable Records read = records;
        if (read == null || plan.state() == org.fuin.porelo.planner.core.plan.PlanState.DRAFT) {
            return null;
        }
        // The runs and the log first: a task they name has its record when the records are read
        // after.
        final org.fuin.porelo.planner.core.work.Snapshot work = projects.work(project).snapshot();
        final java.util.@Nullable Set<String> started;
        final org.fuin.porelo.planner.core.plan.@Nullable UsageBoundSet set;
        try {
            started = plans(project, plan.id()).startedOffers();
            set = plans(project, plan.id()).usageBoundSet();
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        }
        final @Nullable List<org.fuin.porelo.planner.core.TaskRecord> tasks =
                org.fuin.porelo.planner.core.plan.UsageBoundSet.counted(
                        set, PlanUsages.since(project, List.of(plan), read));
        return tasks == null
                ? null
                : org.fuin.porelo.planner.core.plan.PlanList.tokensUsed(
                        plan, work.runs(), started, tasks);
    }

    /**
     * The facts of the board the store holds that a plan's answer names: each issue and story by
     * its id. A store that holds no board yet, or cannot give it, leaves them absent, as the
     * description allows; the plan is answered all the same.
     *
     * @param project the project
     * @return the facts
     */
    private Facts facts(final String project) {
        final org.fuin.porelo.planner.store.Board board;
        try {
            final org.fuin.porelo.planner.store.PlanningStore store = projects.store(project);
            // A store still reading its first board holds none: the plan is answered at once,
            // without the facts, rather than after the whole read.
            if (store.held().isEmpty()) {
                return Facts.NONE;
            }
            board = store.board();
        } catch (final org.fuin.porelo.planner.store.StoreException unread) {
            return Facts.NONE;
        }
        return facts(board);
    }

    /** A board's issues and stories by their ids. */
    private static Facts facts(final org.fuin.porelo.planner.store.Board board) {
        final Map<String, org.fuin.porelo.planner.store.Issue> issues = new LinkedHashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Map<String, org.fuin.porelo.planner.store.Story> stories = new LinkedHashMap<>();
        board.stories().forEach(story -> stories.put(story.id(), story));
        return new Facts(issues, stories);
    }

    /**
     * The board's issues and stories by their ids, which a plan's answer takes its titles, sizes,
     * priorities and links from.
     *
     * @param issues the issues
     * @param stories the stories
     */
    record Facts(
            Map<String, org.fuin.porelo.planner.store.Issue> issues,
            Map<String, org.fuin.porelo.planner.store.Story> stories) {

        /** No facts: every title, size, priority and link absent. */
        static final Facts NONE = new Facts(Map.of(), Map.of());

        /**
         * The issue a group names last: its issue, or for a sub-issue's step that sub-issue; a
         * group of an issue of no story is that issue's own id, and a step beside an issue's build
         * names that issue.
         *
         * @param group the group
         * @return the issue, or null where the board holds none of that id
         */
        org.fuin.porelo.planner.store.@Nullable Issue issueOf(final String group) {
            return issues.get(org.fuin.porelo.planner.core.plan.Placement.last(group));
        }
    }

    /**
     * Ends a running plan the person saw; the project's other plans stay as they are.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @return the plan as ended
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that does not
     *     run, {@code PlanChanged} when the revision is not the one seen, {@code
     *     WorkRecordUnavailable} when the plan's log cannot be written
     */
    public Plan end(final String project, final String id, final long seen) {
        try {
            final Plan ended =
                    alone(
                            project,
                            plans(project, id).end(seen, project),
                            false,
                            facts(project),
                            null);
            // The board names its running plan, so its windows learn of the end at once.
            changes.saved(project);
            // Its issues not built are free again; a field left is told and cleared at the next
            // pass over the project's offers.
            projects.work(project).clearEndedMarks();
            return ended;
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
    }

    /**
     * Sets a running plan's inputs the person saw and answers the placements they give.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param change the inputs to set
     * @return the placements at the plan's revision after them
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that does not
     *     run, {@code PlanChanged} when the revision is not the one seen, {@code InvalidInput} for
     *     a story or sub-agents refused, {@code InvalidSettings} for an end too late, also of a
     *     missing plan, {@code WorkRecordUnavailable} when the plan's log cannot be written
     */
    public PlanPlacements setInputs(
            final String project,
            final String id,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change) {
        return endJudged(
                change,
                () -> placed(project, () -> plans(project, id).setInputs(seen, change, project)));
    }

    /**
     * Answers a call that names inputs; where the plan is missing, a too late end is refused in its
     * place, as it can be taken by no plan. A plan found judges the end itself.
     */
    private static <T> T endJudged(
            final org.fuin.porelo.planner.core.plan.InputsChange change,
            final java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (final WorkRefusal refused) {
            final @Nullable Instant end = change.end();
            final @Nullable String problem =
                    end == null || !refused.name().equals("NoPlan")
                            ? null
                            : org.fuin.porelo.planner.core.plan.PlanDrafts.tooLate(
                                    end, Instant.now());
            throw problem == null ? refused : WorkRefusal.invalidSettings(problem);
        }
    }

    /** Sets a running plan's inputs, tells of it and answers the placements they give. */
    private PlanPlacements placed(
            final String project,
            final java.util.function.Supplier<org.fuin.porelo.planner.core.plan.Plan> set) {
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan = set.get();
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        // The new placements start or take back offers, so the starter and the windows look again.
        changes.saved(project);
        return placements(plan.revision(), plan);
    }

    /**
     * A plan's placements after a change of its inputs. They name no facts: a reader that draws the
     * plan reads it anew, and no board is read.
     *
     * @param revision the revision answered
     * @param plan the plan
     * @return the placements
     */
    static PlanPlacements placements(
            final long revision, final org.fuin.porelo.planner.core.plan.Plan plan) {
        return new PlanPlacements(
                revision,
                plan.placements().stream()
                        .map(placed -> placement(placed, null, Map.of()))
                        .toList());
    }

    /**
     * One page of the variants the person kept of a plan, by name.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param after the checked name the page starts after, or null for the first page
     * @return the page, its JSON under {@link #MOST_PAGE} characters unless one variant alone is
     *     longer
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan the project does not hold, {@code
     *     WorkRecordUnavailable} when the plan's files cannot be read
     */
    public PlanVariants variants(
            final String project, final String id, final @Nullable String after) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            return VariantAnswers.page(
                    org.fuin.porelo.planner.core.PlanVariants.page(
                            mock.variants(), after, VariantAnswers.MOST, VariantAnswers::size));
        }
        try {
            return VariantAnswers.page(
                    plans(project, id)
                            .variants(after, VariantAnswers.MOST, VariantAnswers::size, project));
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * Keeps inputs of a running plan under a name. No window is told: the plan did not change.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param name the variant's name
     * @param change the inputs, a member left out standing for the plan's own
     * @return the variant as kept
     * @throws WorkRefusal as {@link Plans#keepVariant}, {@code NoPlan} for a plan the project does
     *     not hold, {@code InvalidSettings} in its place for an end too late, {@code
     *     WorkRecordUnavailable} when the plan's file cannot be written
     */
    public PlanVariant keepVariant(
            final String project,
            final String id,
            final long seen,
            final String name,
            final org.fuin.porelo.planner.core.plan.InputsChange change) {
        return endJudged(change, () -> kept(project, id, seen, name, change));
    }

    private PlanVariant kept(
            final String project,
            final String id,
            final long seen,
            final String name,
            final org.fuin.porelo.planner.core.plan.InputsChange change) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            final String kept = org.fuin.porelo.planner.core.PlanVariants.name(name, project);
            final Plan plan = seenFixed(mock, project, id, seen);
            final org.fuin.porelo.planner.core.plan.PlanVariant made =
                    VariantAnswers.ofFixed(plan, kept, change, Instant.now());
            final org.fuin.porelo.planner.core.plan.@Nullable PlanVariant was =
                    org.fuin.porelo.planner.core.PlanVariants.find(mock.variants(), kept);
            if (was != null
                    && org.fuin.porelo.planner.core.PlanVariants.same(
                            was, VariantAnswers.endingAs(made, change, was))) {
                return VariantAnswers.answer(was);
            }
            mock.variants(
                    org.fuin.porelo.planner.core.PlanVariants.with(
                            mock.variants(), made, new PlanFileCodec().size(made), project));
            return VariantAnswers.answer(made);
        }
        try {
            return VariantAnswers.answer(
                    plans(project, id).keepVariant(seen, name, change, project));
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
    }

    /**
     * Removes a variant of a running plan.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param name the variant's name
     * @throws WorkRefusal as {@link Plans#removeVariant}, {@code NoPlan} for a plan the project
     *     does not hold, {@code WorkRecordUnavailable} when the plan's file cannot be written
     */
    public void removeVariant(final String project, final String id, final String name) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            requireVariant(mock, project, name);
            mock.variants(
                    org.fuin.porelo.planner.core.plan.PlanVariant.without(mock.variants(), name));
            return;
        }
        try {
            plans(project, id).removeVariant(name, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
    }

    /**
     * Makes a variant's inputs the running plan's and answers the placements they give; the fixed
     * plan stays as it is written down and answers its own.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param name the variant's name
     * @return the placements at the plan's revision after it
     * @throws WorkRefusal as {@link Plans#takeVariant}, {@code NoPlan} for a plan the project does
     *     not hold, {@code WorkRecordUnavailable} when the plan's log cannot be written
     */
    public PlanPlacements takeVariant(
            final String project, final String id, final long seen, final String name) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            final Plan plan = seenFixed(mock, project, id, seen);
            requireVariant(
                    mock, project, org.fuin.porelo.planner.core.PlanVariants.name(name, project));
            return new PlanPlacements(
                    plan.revision(),
                    java.util.Objects.requireNonNullElse(plan.placements(), List.of()));
        }
        return placed(project, () -> plans(project, id).takeVariant(seen, name, project));
    }

    /** The fixed plan with its placements, at the revision the person saw. */
    private static Plan seenFixed(
            final FixedPlans mock, final String project, final String id, final long seen) {
        requireFixed(mock, project, id);
        final Plan plan = mock.plan(true);
        if (plan.revision() != seen) {
            throw WorkRefusal.planChanged(project);
        }
        return plan;
    }

    private static void requireVariant(
            final FixedPlans mock, final String project, final String name) {
        if (org.fuin.porelo.planner.core.PlanVariants.find(mock.variants(), name) == null) {
            throw WorkRefusal.noVariant(project);
        }
    }

    /**
     * A running plan as given inputs and a further story would place it; nothing is saved and the
     * windows are not told.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the caller saw
     * @param change the inputs to weigh
     * @param story a story of the board to weigh as joined, or null for none
     * @param placements whether the answer names every placement
     * @return the preview
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that does not
     *     run, {@code PlanChanged} when the revision is not the one seen, {@code InvalidInput} for
     *     a story or sub-agents refused, {@code InvalidSettings} for an end too late, also of a
     *     missing plan, {@code WorkRecordUnavailable} when the plan's files cannot be read
     */
    public PlanPreview preview(
            final String project,
            final String id,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change,
            final @Nullable String story,
            final boolean placements) {
        return endJudged(change, () -> weighed(project, id, seen, change, story, placements));
    }

    private PlanPreview weighed(
            final String project,
            final String id,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change,
            final @Nullable String story,
            final boolean placements) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            return unmoved(mock.plan(true), placements);
        }
        final org.fuin.porelo.planner.core.plan.PlanPreview preview;
        try {
            preview = plans(project, id).preview(seen, change, story, project);
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        final org.fuin.porelo.planner.core.plan.Plan plan = preview.plan();
        // A preview names no facts: it reads no board, as the inputs it weighs are not saved.
        return new PlanPreview(
                plan.revision(),
                plan.runsInOrder().stream().map(each -> story(plan, each, Facts.NONE)).toList(),
                preview.critical(),
                preview.moved().stream()
                        .map(
                                moved ->
                                        new PlanMove(
                                                moved.group(),
                                                spot(moved.from()),
                                                spot(moved.to())))
                        .toList(),
                placements
                        ? plan.placements().stream()
                                .map(placed -> placement(placed, null, Map.of()))
                                .toList()
                        : null);
    }

    private static PlanSpot spot(final org.fuin.porelo.planner.core.plan.Placement placed) {
        final @Nullable Instant start = placed.start();
        final @Nullable Instant end = placed.end();
        return new PlanSpot(
                placed.lane(),
                null,
                start == null ? null : start.toString(),
                end == null ? null : end.toString());
    }

    /**
     * The preview of a fixed plan, nothing moved.
     *
     * @param plan the plan with its placements
     * @param placements whether the answer names every placement
     * @return the preview
     */
    private static PlanPreview unmoved(final Plan plan, final boolean placements) {
        final List<PlanPlacement> placed =
                java.util.Objects.requireNonNullElse(plan.placements(), List.of());
        return new PlanPreview(
                plan.revision(),
                plan.stories(),
                placed.stream()
                        .filter(each -> Boolean.TRUE.equals(each.critical()))
                        .sorted(
                                java.util.Comparator.comparing(
                                        (PlanPlacement each) -> {
                                            final @Nullable String end = each.end();
                                            return end == null ? Instant.MAX : Instant.parse(end);
                                        }))
                        .map(PlanPlacement::group)
                        .toList(),
                List.of(),
                placements ? placed : null);
    }

    /**
     * One page of a plan's events from a revision on: whole events in revision order, none skipped,
     * the page's JSON under {@link #MOST_PAGE} characters, {@code next} on every page but the last.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param since the first revision wanted
     * @return the page
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold, {@code RevisionGone}
     *     with the oldest kept when {@code since} lies below it, {@code WorkRecordUnavailable} when
     *     the plan's log cannot be read
     */
    public PlanEvents events(final String project, final String id, final long since) {
        final Plans plans = plans(project, id);
        try {
            if (plans.plan() == null) {
                throw noSuchPlan(project);
            }
            final Plans.EventPage page =
                    plans.page(
                            since,
                            MOST_PAGE - 1 - ENVELOPE,
                            event -> AnswerJson.write(event(event)).length());
            return new PlanEvents(
                    page.events().stream().map(PlanService::event).toList(), page.next());
        } catch (final PlanStore.Gone gone) {
            throw WorkRefusal.revisionGone(project, gone.oldest());
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * One page of what happened under a plan, running or ended: whole entries, the page's JSON
     * under {@link #MOST_PAGE} characters; the last page also names the tokens used and each
     * story's ends, which alone may take more.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param since the first revision wanted, or null for where the caller's report starts
     * @param person whether the person asks, whose report starts after the revision they marked as
     *     read; a task's starts at the plan's start
     * @return the page
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan the project does not hold, {@code
     *     RevisionGone} with the oldest kept when the page's start lies below it, {@code
     *     WorkRecordUnavailable} when the plan's files cannot be read
     */
    public PlanReport report(
            final String project,
            final String id,
            final @Nullable Long since,
            final boolean person) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            // The mock's plan has no events, so nothing happened under it.
            final Plan plan = mock.plan(false);
            final long from = since == null ? 1 : since;
            return new PlanReport(
                    from,
                    from == 1 ? mock.started().toString() : null,
                    Math.max(from - 1, plan.revision()),
                    null,
                    List.of(),
                    null,
                    plan.tokensUsed(),
                    plan.stories());
        }
        final Plans plans = plans(project, id);
        try {
            final int most = MOST_PAGE - 1 - REPORT_ENVELOPE;
            final Plans.Report read = report(plans, project, since, person, most);
            if (read.page().next() != null) {
                return report(read, null, null);
            }
            final org.fuin.porelo.planner.core.plan.@Nullable Plan plan = plans.plan();
            if (plan == null) {
                throw noSuchPlan(project);
            }
            final @Nullable Long tokens = tokensUsed(project, plan);
            final List<PlanStory> stories = answer(plan, false, facts(project)).stories();
            final PlanReport last = report(read, tokens, stories);
            final int over = AnswerJson.write(last).length() - (MOST_PAGE - 1);
            if (over <= 0) {
                return last;
            }
            // The stories take the room of the last entries, which then follow on a page of theirs.
            final int left = most - AnswerJson.write(stories).length();
            final Plans.Report fewer = report(plans, project, since, person, Math.max(0, left));
            return fewer.page().next() != null
                    ? report(fewer, null, null)
                    : report(fewer, tokens, stories);
        } catch (final PlanStore.Gone gone) {
            throw WorkRefusal.revisionGone(project, gone.oldest());
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    private static Plans.Report report(
            final Plans plans,
            final String project,
            final @Nullable Long since,
            final boolean person,
            final int most) {
        return plans.report(
                since, person, most, entry -> AnswerJson.write(entry(entry)).length(), project);
    }

    private static PlanReport report(
            final Plans.Report read,
            final @Nullable Long tokensUsed,
            final @Nullable List<PlanStory> stories) {
        final org.fuin.porelo.planner.core.plan.PlanReport page = read.page();
        final @Nullable Instant sinceAt = page.sinceAt();
        return new PlanReport(
                page.since(),
                sinceAt == null ? null : sinceAt.toString(),
                page.revision(),
                read.readTo(),
                page.entries().stream().map(PlanService::entry).toList(),
                page.next(),
                tokensUsed,
                stories);
    }

    private static PlanReportEntry entry(
            final org.fuin.porelo.planner.core.plan.PlanReport.Entry entry) {
        final org.fuin.porelo.planner.core.plan.@Nullable PlanEvent cause = entry.cause();
        return new PlanReportEntry(
                entry.group().name(), event(entry.event()), cause == null ? null : event(cause));
    }

    /**
     * Marks a plan's report as read by the person up to a revision; the mark moves only forward.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param revision the last revision read
     * @return the mark as it then stands
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan the project does not hold, {@code
     *     InvalidInput} for a revision the plan does not have, {@code WorkRecordUnavailable} when
     *     the plan's file cannot be written
     */
    public PlanReadMark markRead(final String project, final String id, final long revision) {
        final @Nullable FixedPlans mock = FixedPlans.answered(fixed);
        if (mock != null) {
            requireFixed(mock, project, id);
            if (revision < 1 || revision > mock.plan(false).revision()) {
                throw WorkRefusal.invalidInput(project, "The plan has no such revision.", null);
            }
            // The mock keeps no mark, as nothing happens under its plan.
            return new PlanReadMark(revision);
        }
        try {
            return new PlanReadMark(plans(project, id).markRead(revision, project));
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * An event as the description answers it.
     *
     * @param event the event
     * @return the answer
     */
    static PlanEvent event(final org.fuin.porelo.planner.core.plan.PlanEvent event) {
        final Maker maker = event.maker();
        return new PlanEvent(
                event.revision(),
                event.at().toString(),
                event.kind().name(),
                new PlanMaker(maker.kind().name(), maker.role(), maker.task()),
                reason(event.reason()),
                event.rule(),
                event.subject(),
                new LinkedHashMap<>(event.change()));
    }

    /**
     * Drafts a new plan from the issues the person chose, under an id made for it.
     *
     * @param project the project's checked name
     * @param scope the issues chosen
     * @return the new draft with its open checks, its plan placed
     * @throws WorkRefusal {@code NoPlan} in the mock mode, which keeps no draft, {@code
     *     WorkRecordUnavailable} when the plan's log cannot be written
     */
    public PlanDraft createDraft(final String project, final Scope scope) {
        refuseMockDraft(project);
        try {
            final WorkRun work = projects.work(project);
            final PlanReleases.Draft made = work.releases().create(scope, project);
            return draft(
                    made,
                    true,
                    work.draftAnalysis(made.plan()),
                    deputy(project, made.plan().id(), false));
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        }
    }

    /**
     * A plan's draft with its open checks and its plan placed, on the board as last read.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param placements whether the plan names its placements
     * @param person whether the person reads it, whose read makes the draft's missing analysis; a
     *     task's makes none
     * @return the draft
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that is no
     *     draft, {@code WorkRecordUnavailable} when the plan's log cannot be read
     */
    public PlanDraft draft(
            final String project, final String id, final boolean placements, final boolean person) {
        refuseMockDraft(project);
        try {
            final WorkRun work = projects.work(project);
            final PlanReleases.Draft read =
                    work.releases().read(plans(project, id), person, project);
            return draft(
                    read, placements, work.draftAnalysis(read.plan()), deputy(project, id, false));
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * Sets a draft's issues the person saw.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param scope the issues chosen
     * @param modes the work mode chosen for each story and issue of no story, by its id, judged
     *     against the work rules before anything is written
     * @return the draft with its open checks, its plan placed
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that is no
     *     draft, {@code PlanChanged} when the revision is not the one seen, {@code InvalidSettings}
     *     for a mode its story or issue cannot take, {@code WorkRecordUnavailable} when the plan's
     *     log cannot be written
     */
    public PlanDraft setDraft(
            final String project,
            final String id,
            final long seen,
            final Scope scope,
            final Map<String, String> modes) {
        refuseMockDraft(project);
        try {
            final WorkRun work = projects.work(project);
            final PlanReleases.Draft set =
                    work.releases().set(plans(project, id), seen, scope, modes, project);
            return draft(set, true, work.draftAnalysis(set.plan()), deputy(project, id, false));
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * Deletes a draft the person saw.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that is no
     *     draft, {@code PlanChanged} when the revision is not the one seen, {@code
     *     WorkRecordUnavailable} when the plan's log cannot be written
     */
    public void deleteDraft(final String project, final String id, final long seen) {
        refuseMockDraft(project);
        try {
            projects.work(project).releases().delete(plans(project, id), seen, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        }
    }

    /**
     * Releases a draft the person saw as a running plan of its own, then orders each of its stories
     * into it; a story refused at its order is named and the others run.
     *
     * @param project the project's checked name
     * @param id the plan's checked id
     * @param seen the revision the person saw
     * @param given the end and tokens the person released it with
     * @return the plan as it started, with what became of each order
     * @throws WorkRefusal {@code NoPlan} for a plan the project does not hold or one that is no
     *     draft, {@code PlanChanged} when the revision is not the one seen, {@code ToolNotReleased}
     *     for a role its orders use whose tools the project does not release, {@code DraftNotReady}
     *     while a check is open, also one a mark refused as changed opens on the board read after
     *     it, such as another plan holding the issue, {@code InvalidSettings} for an end or tokens
     *     it cannot take, {@code HomeserverBeingRemoved} while the homeserver is being taken out,
     *     {@code WorkRecordUnavailable} when the plan's log cannot be written
     */
    public PlanReleased release(
            final String project,
            final String id,
            final long seen,
            final org.fuin.porelo.planner.core.plan.PlanDrafts.Given given) {
        refuseMockDraft(project);
        final PlanReleases.Released released;
        boolean asked = false;
        try {
            final WorkRun work = projects.work(project);
            final Plans draft = plans(project, id);
            final org.fuin.porelo.planner.core.plan.Plan judged = draft.draft(project);
            if (given.deputy()) {
                // Before the tools, as a missing role is what the person can set right first.
                DeputySwitches.requireRole(work.rules().current());
            }
            // A draft changed since is refused as that by the release itself.
            if (judged.revision() == seen) {
                projects.tools()
                        .release(
                                project,
                                work.rules().current(),
                                projects.store(project).board(),
                                judged.scope());
            }
            asked = true;
            released = work.releases().release(draft, seen, given, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw noSuchPlan(project);
        } finally {
            // The board names its running plans and the runs ordered, so its windows learn of both
            // at once; a release refused after its marks were written and cleared again changed
            // the board all the same.
            if (asked) {
                changes.saved(project);
            }
        }
        // The plan goes on with no window, so the project stays read and polled.
        lookAfterDeputy(project);
        return new PlanReleased(
                alone(project, released.plan(), false, facts(project), null),
                released.orders().stream().map(PlanService::order).toList());
    }

    /**
     * Which issues of the board a draft can release, on the board the store holds.
     *
     * @param project the project's checked name
     * @param parts what to look for in the issues and their stories, empty for every issue
     * @return the issues, each with what stands against it
     * @throws WorkRefusal {@code WorkRecordUnavailable} when a plan's files cannot be read
     */
    public PlanCandidates candidates(final String project, final List<String> parts) {
        final org.fuin.porelo.planner.store.PlanningStore store = projects.store(project);
        if (FixedPlans.answered(fixed) != null) {
            // The mock's plan runs, so its project counts as one that has the field.
            return candidates(store.board(), true, Map.of(), parts);
        }
        final org.fuin.porelo.planner.store.Board board = store.board();
        Map<String, String> held;
        try {
            held = projects.work(project).storiesHeld();
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException keepsNone) {
            held = Map.of();
        }
        return candidates(board, store.keepsPlanMarks(), held, parts);
    }

    private PlanCandidates candidates(
            final org.fuin.porelo.planner.store.Board board,
            final boolean planField,
            final Map<String, String> held,
            final List<String> parts) {
        return new PlanCandidates(
                board.revision().value(),
                planField,
                Candidates.of(board, projects.host(), held, parts).stream()
                        .map(
                                each ->
                                        new PlanCandidate(
                                                each.issue(),
                                                each.estimate(),
                                                each.built(),
                                                each.ready(),
                                                each.reasons().stream()
                                                        .map(
                                                                check ->
                                                                        new PlanCandidateReason(
                                                                                check.kind().name(),
                                                                                check.names()))
                                                        .toList()))
                        .toList());
    }

    /** Refuses every draft path in the mock mode, which keeps no draft. */
    private void refuseMockDraft(final String project) {
        if (FixedPlans.answered(fixed) != null) {
            throw WorkRefusal.noPlan(project, "The mock mode keeps no draft.");
        }
    }

    /**
     * A draft as the description answers it.
     *
     * @param draft the draft, placed, with its checks
     * @param placements whether its plan names the placements
     * @param analysis the draft's analysis, or null for none
     * @param deputy its plan's deputy, or null where the work rules name none
     * @return the answer
     */
    static PlanDraft draft(
            final PlanReleases.Draft draft,
            final boolean placements,
            final @Nullable String analysis,
            final org.fuin.porelo.contracts.planner.@Nullable PlanDeputy deputy) {
        final org.fuin.porelo.planner.core.plan.Plan plan = draft.plan();
        return new PlanDraft(
                plan.id(),
                plan.name(),
                plan.revision(),
                plan.started().toString(),
                analysis,
                plan.scope().issues().stream()
                        .map(entry -> new PlanDraftIssue(entry.issue(), entry.story()))
                        .toList(),
                draft.checks().stream()
                        .map(
                                check ->
                                        new PlanDraftCheck(
                                                check.kind().name(),
                                                check.issue(),
                                                check.names(),
                                                check.settles().stream()
                                                        .map(settle -> settle.name())
                                                        .toList()))
                        .toList(),
                draft.release().modes().stream()
                        .map(
                                modes ->
                                        new org.fuin.porelo.contracts.planner.PlanDraftModes(
                                                modes.run(),
                                                modes.offered(),
                                                modes.chosen(),
                                                modes.picked()))
                        .toList(),
                answer(plan, placements, facts(draft.board()), null, deputy, null, Map.of()),
                release(draft.release(), RepositoryKeys.of(draft.board())));
    }

    /** What a draft's release has to name, as the description answers it. */
    private static org.fuin.porelo.contracts.planner.PlanDraftRelease release(
            final PlanReleases.DraftRelease release, final RepositoryKeys keys) {
        final @Nullable List<ReleaseRepository> names =
                ProjectWorks.repositories(release.repositories(), null, keys);
        return new org.fuin.porelo.contracts.planner.PlanDraftRelease(
                release.firstTasks(),
                release.heldBack(),
                release.laterTasks(),
                release.deputyStarts(),
                release.assistantStarts(),
                names,
                names == null ? null : release.repositories().wholeProject(),
                release.byPerson());
    }

    /**
     * What became of one order of a release, as the description answers it.
     *
     * @param ordered the order
     * @return the answer
     */
    static PlanOrder order(final PlanReleases.Ordered ordered) {
        final org.fuin.porelo.planner.core.work.@Nullable Order made = ordered.order();
        final @Nullable WorkRefusal refused = ordered.refused();
        return new PlanOrder(
                ordered.run(),
                ordered.story(),
                ordered.issues(),
                made == null
                        ? List.of()
                        : made.tasks().stream()
                                .map(org.fuin.porelo.planner.core.work.Offered::offer)
                                .toList(),
                refused == null ? null : refused.name(),
                refused == null ? null : String.valueOf(refused.getMessage()));
    }

    /**
     * The plan of the project a path names, found among those it holds, so an id it never had makes
     * no plan.
     */
    private Plans plans(final String project, final String id) {
        final WorkRun work = projects.work(project);
        for (final Plans plans : work.allPlans()) {
            if (plans.id().equals(id)) {
                if (deleted(plans)) {
                    break;
                }
                return plans;
            }
        }
        throw noSuchPlan(project);
    }

    /** Whether a plan is a deleted draft, which no path answers; one not read is not taken so. */
    private static boolean deleted(final Plans plans) {
        final org.fuin.porelo.planner.core.plan.@Nullable Plan plan;
        try {
            plan = plans.plan();
        } catch (final RuntimeException unread) {
            // The path's own read says why the plan cannot be read.
            return false;
        }
        return plan != null && Plans.deleted(plan);
    }

    private static WorkRefusal noSuchPlan(final String project) {
        return WorkRefusal.noPlan(project, "The project holds no such plan.");
    }

    /** Refuses every id but the fixed plan's. */
    private static void requireFixed(final FixedPlans mock, final String project, final String id) {
        if (!mock.plan(false).id().equals(id)) {
            throw noSuchPlan(project);
        }
    }

    /**
     * The plan as the description answers it.
     *
     * @param plan the plan
     * @param placements whether to name the placements
     * @param facts the board's facts the answer names
     * @return the answer, without the tokens used
     */
    static Plan answer(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final boolean placements,
            final Facts facts) {
        return answer(plan, placements, facts, null, null, null, Map.of());
    }

    private org.fuin.porelo.contracts.planner.@Nullable PlanDeputy deputy(
            final String project, final String plan, final boolean running) {
        final WorkRun work = projects.work(project);
        final @Nullable PlanDeputyService kept = deputies;
        return PlanDeputyView.of(
                work.rules().current(),
                work.snapshot(),
                plan,
                kept == null ? DeputyState.OFF : kept.state(project, plan, running),
                ran -> runless.deputy(project, plan, ran.since()));
    }

    /**
     * The tasks a plan's runs started, by each issue they work, every task once with its newest
     * start.
     */
    private Map<String, Map<String, PlanPlacementTask>> tasks(
            final String project, final String plan) {
        return tasks(
                projects.work(project).snapshot().runs().values().stream()
                        .filter(run -> plan.equals(run.plan()))
                        .flatMap(run -> run.offers().stream())
                        .toList(),
                helds.in(project));
    }

    /**
     * The tasks started for offers, by each issue they work. Porelo keeps what its last start gave
     * a task, so a task that ran more than once stands with that one alone.
     *
     * @param offers the offers, in any order
     * @param read what was read of the tasks
     * @return each issue's tasks by their names
     */
    static Map<String, Map<String, PlanPlacementTask>> tasks(
            final List<org.fuin.porelo.planner.core.work.Offer> offers,
            final TaskHelds.Counts read) {
        final List<org.fuin.porelo.planner.core.work.Offer> started =
                offers.stream()
                        .filter(offer -> offer.task() != null)
                        .sorted(java.util.Comparator.comparing(offer -> startedAt(offer.since())))
                        .toList();
        final Map<String, Map<String, PlanPlacementTask>> tasks = new LinkedHashMap<>();
        for (final org.fuin.porelo.planner.core.work.Offer offer : started) {
            final String task = String.valueOf(offer.task());
            final org.fuin.porelo.planner.core.TaskProtection protection =
                    read.protection(offer.id());
            final PlanPlacementTask placed =
                    PlanPlacementTask.builder()
                            .task(task)
                            .weaker(protection.weaker())
                            .runtime(protection.runtime())
                            .lacks(protection.lacks())
                            .build();
            offer.binding()
                    .issues()
                    .forEach(
                            issue ->
                                    tasks.computeIfAbsent(issue, i -> new LinkedHashMap<>())
                                            .put(task, placed));
        }
        return tasks;
    }

    /** When an offer's task started; one whose start cannot be read is the oldest. */
    private static Instant startedAt(final @Nullable String since) {
        try {
            return since == null ? Instant.MIN : Instant.parse(since);
        } catch (final java.time.DateTimeException unreadable) {
            return Instant.MIN;
        }
    }

    /** One plan answered by itself, which names its deputy as no list of plans does. */
    private Plan alone(
            final String project,
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final boolean placements,
            final Facts facts,
            final @Nullable Long tokensUsed) {
        return answer(
                plan,
                placements,
                facts,
                tokensUsed,
                deputy(project, plan.id(), plan.running()),
                plan.running() ? inForce(plan.inputs()) : null,
                placements ? tasks(project, plan.id()) : Map.of());
    }

    private static PlanInputsInForce inForce(
            final org.fuin.porelo.planner.core.plan.Inputs inputs) {
        final Map<String, Long> subAgents = new LinkedHashMap<>();
        inputs.subAgents().forEach((lane, count) -> subAgents.put(lane, count.longValue()));
        final Map<String, PlanRemaining> remaining = new LinkedHashMap<>();
        inputs.remaining()
                .forEach(
                        (issue, left) ->
                                remaining.put(
                                        issue,
                                        new PlanRemaining(left.minutes(), left.at().toString())));
        final @Nullable Integer wip = inputs.wip();
        return new PlanInputsInForce(
                wip == null ? null : wip.longValue(), subAgents, remaining, inputs.planBlockers());
    }

    private static Plan answer(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final boolean placements,
            final Facts facts,
            final @Nullable Long tokensUsed,
            final org.fuin.porelo.contracts.planner.@Nullable PlanDeputy deputy,
            final @Nullable PlanInputsInForce inputs,
            final Map<String, Map<String, PlanPlacementTask>> tasks) {
        final Map<String, PlanStoryBound> storyBounds = new LinkedHashMap<>();
        plan.bounds()
                .storyBounds()
                .forEach(
                        (story, bound) ->
                                storyBounds.put(
                                        story,
                                        new PlanStoryBound(bound.issues(), bound.minutes())));
        final Map<String, PlanStoryUsed> storyUsed = new LinkedHashMap<>();
        plan.bounds()
                .used()
                .forEach(
                        (story, used) ->
                                storyUsed.put(
                                        story, new PlanStoryUsed(used.issues(), used.minutes())));
        final List<PlanStory> stories =
                plan.runsInOrder().stream().map(owner -> story(plan, owner, facts)).toList();
        final @Nullable Reason ended = plan.ended();
        final List<PlanLane> lanes =
                lanes(plan, id -> java.util.Optional.ofNullable(facts.issues().get(id)));
        // Frozen at the plan's start, so the window's colors rest on it whoever has work now.
        final List<String> agents = plan.bounds().owners().values().stream().distinct().toList();
        return new Plan(
                plan.id(),
                plan.name(),
                plan.state().name(),
                plan.revision(),
                new PlanBounds(
                        plan.bounds().end().toString(),
                        plan.bounds().tokens(),
                        plan.bounds().perModel().isEmpty()
                                ? null
                                : new LinkedHashMap<>(plan.bounds().perModel()),
                        storyBounds.isEmpty() ? null : storyBounds,
                        storyUsed.isEmpty() ? null : storyUsed),
                plan.held().stream().map(PlanService::reason).toList(),
                ended == null ? null : reason(ended),
                stories,
                placements
                        ? plan.placements().stream()
                                .map(
                                        placed ->
                                                placement(
                                                        placed,
                                                        facts.issueOf(placed.group()),
                                                        tasks))
                                .toList()
                        : null,
                placements && plan.running()
                        ? org.fuin.porelo.planner.core.plan.Done.rows(plan).stream()
                                .map(row -> done(row, facts.issues().get(row.done().issue())))
                                .toList()
                        : null,
                placements && !agents.isEmpty() ? agents : null,
                lanes.isEmpty() ? null : lanes,
                tokensUsed,
                new PlanCalibration(
                        plan.calibration().factor(),
                        plan.calibration().source().name(),
                        plan.calibration().stories(),
                        plan.calibration().plans()),
                plan.state() == org.fuin.porelo.planner.core.plan.PlanState.DRAFT
                        ? null
                        : org.fuin.porelo.planner.core.porelo.PlanChat.name(plan.id()),
                deputy,
                inputs);
    }

    /**
     * The most sub-agents of each lane of a plan, as both answers of a plan name them.
     *
     * @param plan the plan
     * @param issues finds an issue of the board by its id
     * @return the lanes, empty while no lane's agent gave a figure
     */
    static List<PlanLane> lanes(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final java.util.function.Function<
                            String, java.util.Optional<org.fuin.porelo.planner.store.Issue>>
                    issues) {
        final List<String> repositories =
                plan.scope().ids().stream()
                        .flatMap(id -> issues.apply(id).stream())
                        .map(org.fuin.porelo.planner.store.Issue::repository)
                        .toList();
        return plan.mostPerLane(repositories).entrySet().stream()
                .map(lane -> new PlanLane(lane.getKey(), lane.getValue()))
                .toList();
    }

    private static PlanPlacement placement(
            final org.fuin.porelo.planner.core.plan.Placement placed,
            final org.fuin.porelo.planner.store.@Nullable Issue issue,
            final Map<String, Map<String, PlanPlacementTask>> tasks) {
        // Only a group starts a task; a step beside the build has none of its own.
        final @Nullable Map<String, PlanPlacementTask> its =
                placed.kind().equals(org.fuin.porelo.planner.core.plan.Placement.GROUP)
                        ? tasks.get(
                                org.fuin.porelo.planner.core.plan.Placement.last(placed.group()))
                        : null;
        final @Nullable String size = issue == null ? null : issue.size();
        final @Nullable String priority = issue == null ? null : issue.priority();
        final @Nullable Instant start = placed.start();
        final @Nullable Instant end = placed.end();
        return PlanPlacement.builder()
                .group(placed.group())
                .issue(placed.issue())
                .shortName(issue == null ? null : issue.shortName())
                .lane(placed.lane())
                .subLane(placed.subLane())
                .repository(placed.repository())
                .kind(placed.kind())
                // Absent where it says nothing, as the contract writes no null.
                .needs(placed.needs().isEmpty() ? null : placed.needs())
                .critical(placed.critical() ? Boolean.TRUE : null)
                .unestimated(placed.unestimated() ? Boolean.TRUE : null)
                .title(issue == null ? null : issue.title())
                .size(size == null || !SIZES.contains(size) ? null : size)
                .priority(priority == null || !PRIORITIES.contains(priority) ? null : priority)
                .link(issue == null ? null : AnswerValues.text(issue.link()))
                .parent(placed.parent())
                .step(placed.step())
                .order(placed.order())
                .reason(reason(placed.reason()))
                .startsNow(placed.startsNow())
                .start(start == null ? null : start.toString())
                .end(end == null ? null : end.toString())
                .tasks(its == null ? null : List.copyOf(its.values()))
                .build();
    }

    private static PlanDone done(
            final org.fuin.porelo.planner.core.plan.Done.Row row,
            final org.fuin.porelo.planner.store.@Nullable Issue issue) {
        final org.fuin.porelo.planner.core.plan.Done done = row.done();
        final @Nullable String size = issue == null ? null : issue.size();
        return PlanDone.builder()
                .group(done.group())
                .issue(done.issue())
                .shortName(issue == null ? null : issue.shortName())
                .title(issue == null ? null : issue.title())
                .size(size == null || !SIZES.contains(size) ? null : size)
                .link(issue == null ? null : AnswerValues.text(issue.link()))
                .lane(row.lane())
                .subLane(row.subLane())
                .repository(done.repository())
                .start(done.start().toString())
                .end(done.end().toString())
                .build();
    }

    /** The sizes and priorities the description names; another the store holds is left out. */
    private static final java.util.Set<String> SIZES = java.util.Set.of("XS", "S", "M", "L", "XL");

    private static final java.util.Set<String> PRIORITIES =
            java.util.Set.of("Highest", "High", "Medium", "Low", "Lowest");

    /** A story of the plan's scope, or an issue of no story it holds, with its ends. */
    private static PlanStory story(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final String story,
            final Facts board) {
        final boolean alone = plan.scope().noStory(story);
        final org.fuin.porelo.planner.store.@Nullable Issue issue =
                alone ? board.issues().get(story) : null;
        final org.fuin.porelo.planner.store.@Nullable Story facts =
                alone ? null : board.stories().get(story);
        final Instant end = plan.bounds().end();
        final @Nullable Baseline baseline = plan.baselines().get(story);
        final @Nullable Forecast forecast = plan.forecasts().get(story);
        final @Nullable Instant p80 = forecast == null ? null : forecast.endWithEveryIssueAtP80();
        final Instant planned = baseline == null ? null : baseline.planned();
        final Instant reached = forecast == null ? null : forecast.reached();
        return new PlanStory(
                alone ? null : story,
                alone ? story : null,
                issue != null ? issue.shortName() : facts == null ? null : facts.shortName(),
                baseline == null
                        ? new PlanBaseline(plan.started().toString(), end.toString())
                        : new PlanBaseline(baseline.at().toString(), baseline.end().toString()),
                (forecast == null ? end : forecast.endByEstimates()).toString(),
                p80 == null ? null : p80.toString(),
                issue != null ? issue.title() : facts == null ? null : facts.title(),
                issue != null
                        ? AnswerValues.text(issue.link())
                        : facts == null ? null : AnswerValues.text(facts.link()),
                planned == null ? null : planned.toString(),
                reached == null ? null : reached.toString(),
                planned == null || reached == null
                        ? null
                        : java.time.Duration.between(planned, reached).toMillis() / 60000.0,
                (forecast == null ? List.<String>of() : forecast.milestones()).stream().toList());
    }

    private static PlanReason reason(final Reason reason) {
        return new PlanReason(reason.code(), reason.text());
    }
}
