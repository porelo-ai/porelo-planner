package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.plan.StoryHolds;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * A project's drafts of plans, each a plan of its own id the person drafts from chosen issues, and
 * their release: a draft whose checks are all settled starts as a running plan of its own beside
 * the project's other plans, then each of its stories and each of its issues of no story is ordered
 * by itself into it, so a story refused at its order leaves the others running.
 */
public final class PlanReleases {

    /** Orders one story's work into a released plan, as {@link WorkRun#order} does. */
    @FunctionalInterface
    interface Orders {
        Order order(String story, String to, WorkOrder.Decision decision, Start start);
    }

    /** Refusals of an order that say nothing of the story, so it is ordered again at a start. */
    private static final Set<String> UNSURE =
            Set.of("WorkRecordUnavailable", "InstallationUnreadable", "PlansNeedHomeserver");

    private final PlanningStore store;
    private final ProjectRules rules;
    private final @Nullable PlanRecording recording;
    private final @Nullable PlanMarks marks;
    private final Orders orders;
    private final Consumer<String> told;
    private final FeatureHolder.Place features;

    PlanReleases(
            final PlanningStore store,
            final ProjectRules rules,
            final @Nullable PlanRecording recording,
            final @Nullable PlanMarks marks,
            final Orders orders,
            final Consumer<String> told,
            final FeatureHolder.Place features) {
        this.store = store;
        this.rules = rules;
        this.recording = recording;
        this.marks = marks;
        this.orders = orders;
        this.told = told;
        this.features = features;
    }

    /**
     * A draft with the checks that stand against it on the board read now.
     *
     * @param plan the draft as a release now would start it, placed on that board
     * @param checks its open checks, empty when it may be released
     * @param board that board, for what an answer names of its issues
     */
    public record Draft(Plan plan, List<DraftCheck.Check> checks, Board board) {

        /** Keeps the checks as they are. */
        public Draft {
            checks = List.copyOf(checks);
        }
    }

    /**
     * What became of the order of one story, or one issue of no story, of a released plan.
     *
     * @param run the story, or the issue of no story
     * @param story the story, or null for an issue of no story
     * @param issues the plan's issues the order named, those its run holds back among them
     * @param order the order made, or null where it was refused
     * @param refused the refusal, or null where the order was made
     */
    public record Ordered(
            String run,
            @Nullable String story,
            List<String> issues,
            @Nullable Order order,
            @Nullable WorkRefusal refused) {

        /** Keeps the issues as they are. */
        public Ordered {
            issues = List.copyOf(issues);
        }
    }

    /**
     * A released plan with the orders of its stories and issues of no story.
     *
     * @param plan the plan as it started
     * @param orders what became of each order, in the plan's order
     */
    public record Released(Plan plan, List<Ordered> orders) {

        /** Keeps the orders as they are. */
        public Released {
            orders = List.copyOf(orders);
        }
    }

    /**
     * Makes a new draft of chosen issues under an id made for it.
     *
     * @param scope the issues chosen, each with its story or none
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} for runs that write no plan
     */
    public Draft create(final Scope scope, final String project) {
        final PlanRecording plans = plans(project);
        final Plans made = plans.plans(plans.newId());
        return checked(made, made.setDraft(null, scope, project), project);
    }

    /**
     * Reads a draft with its checks on the board read now.
     *
     * @param draft the plan's operations
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft
     */
    public Draft read(final Plans draft, final String project) {
        return checked(draft, draft.draft(project), project);
    }

    /**
     * Sets a draft's scope the person saw.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param scope the issues chosen
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen
     */
    public Draft set(final Plans draft, final long seen, final Scope scope, final String project) {
        return checked(draft, draft.setDraft(seen, scope, project), project);
    }

    /** The draft placed and checked, both on the one board the store holds now. */
    private Draft checked(final Plans plans, final Plan draft, final String project) {
        final Board board = store.board();
        final PlanRecording recording = plans(project);
        return new Draft(
                plans.placedDraft(draft, board, rules.current()),
                DraftCheck.check(
                        draft,
                        board,
                        recording.host(),
                        store.keepsPlanMarks(),
                        held(recording, draft.id())),
                board);
    }

    /**
     * Releases a draft the person saw, then orders each of its stories and issues of no story into
     * it, one by one. Before it runs, its mark is written in the {@code Plan} field of each of its
     * issues, checked against the board it was judged on; a mark that cannot be written leaves it a
     * draft.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param project the project's name, for a refusal
     * @return the plan as it started, with what became of each order
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen, {@code DraftNotReady} with the open checks, {@code
     *     DraftEmpty} when it holds no issue, {@code HomeserverBeingRemoved} while the homeserver
     *     is being taken out, {@code InstallationUnreadable} when that cannot be told
     * @throws StoreException when a mark was refused: the draft is not released; a mark refused as
     *     changed is told as {@code DraftNotReady} with the checks the whole board read after it
     *     opens, such as another plan holding the issue, caused by that refusal
     */
    public Released release(final Plans draft, final long seen, final String project) {
        final @Nullable PlanMarks own = marks;
        if (own == null) {
            throw WorkRefusal.noPlan(project, "The project keeps no plan.");
        }
        final PlanRecording plans = plans(project);
        plans.requireRelease(project);
        // Held from here on, so the homeserver cannot go between this check and the plan's start.
        return switch (features.release()) {
            case FeatureHolder.Removed removed -> throw WorkRefusal.homeserverBeingRemoved(project);
            case FeatureHolder.Unknown unknown ->
                    throw WorkRefusal.installationUnreadable(unknown.reason());
            case FeatureHolder.Releasing held -> {
                try (held) {
                    if (!held.locked()) {
                        plans.requireRelease(project);
                    }
                    yield released(own, plans.host(), draft, seen, project);
                }
            }
        };
    }

    private Released released(
            final PlanMarks own,
            final String host,
            final Plans draft,
            final long seen,
            final String project) {
        final Board board = store.board();
        // Judged before any mark is written, so a draft that is not released marks nothing.
        final Plan judged = draft.draft(project);
        if (judged.revision() != seen) {
            throw WorkRefusal.planChanged(project);
        }
        if (judged.scope().issues().isEmpty()) {
            throw WorkRefusal.draftEmpty(project);
        }
        final PlanRecording recording = plans(project);
        final List<DraftCheck.Check> open =
                DraftCheck.check(
                        judged, board, host, store.keepsPlanMarks(), held(recording, judged.id()));
        if (!open.isEmpty()) {
            throw DraftRefusals.draftNotReady(project, open);
        }
        // Judged again where the start is recorded, as a plan that started meanwhile holds its
        // stories before its runs are ordered.
        final Plan plan;
        try {
            plan =
                    own.released(
                            judged,
                            board,
                            () ->
                                    draft.release(
                                            seen,
                                            board,
                                            project,
                                            () -> held(recording, judged.id())));
        } catch (final StoreException.Changed changed) {
            throw recheckedAfter(changed, judged, host, project);
        }
        return new Released(plan, order(draft, plan, plan.scope().runs(), project));
    }

    /**
     * What a release refused as changed answers, its marks already cleared: an issue changed since
     * the board was read, as when another planner marked it for its plan first, so the draft is
     * judged again on the whole board read now. Checks that are open then answer DraftNotReady,
     * caused by the refusal; with none, or when the board or the check fails, the refusal stands,
     * that failure added to it.
     */
    private RuntimeException recheckedAfter(
            final StoreException.Changed changed,
            final Plan judged,
            final String host,
            final String project) {
        final List<DraftCheck.Check> after;
        try {
            // A whole read: the board held may be the one from before the refusal, as a store
            // that refuses on a read of the items named throws before it lays them on its board.
            after = DraftCheck.check(judged, store.refresh(), host, store.keepsPlanMarks());
        } catch (final RuntimeException unread) {
            changed.addSuppressed(unread);
            return changed;
        }
        if (after.isEmpty()) {
            return changed;
        }
        final WorkRefusal notReady = DraftRefusals.draftNotReady(project, after);
        notReady.initCause(changed);
        return notReady;
    }

    /**
     * The running plan that holds each story or issue of no story, by the plans other than the
     * draft and the record.
     */
    private static Map<String, String> held(final PlanRecording recording, final String draft) {
        final List<Plan> plans = new ArrayList<>();
        for (final Plans each : recording.allPlans()) {
            if (each.id().equals(draft)) {
                continue;
            }
            final @Nullable Plan plan = each.plan();
            if (plan != null) {
                plans.add(plan);
            }
        }
        return StoryHolds.of(plans, recording.latest());
    }

    /**
     * Orders, once, each story and issue of no story of a released plan whose order a stop of the
     * planner cut off, in every running plan of the project; a plan whose log cannot be read is
     * told and passed over.
     *
     * @param project the project's name, for a refusal
     * @return what became of each order made now
     */
    public List<Ordered> resume(final String project) {
        final List<Ordered> made = new ArrayList<>();
        if (recording == null) {
            return made;
        }
        for (final Plans plans : recording.allPlans()) {
            try {
                final @Nullable Plan plan = plans.plan();
                final List<String> left = plans.unordered();
                if (plan != null && !left.isEmpty()) {
                    made.addAll(order(plans, plan, left, project));
                }
            } catch (final PlanStore.Unavailable | WorkRefusal unread) {
                told.accept(
                        "The orders of the released plan "
                                + plans.id()
                                + " were not looked at: "
                                + unread.getMessage());
            }
        }
        return made;
    }

    /**
     * Orders each run named, writing each refusal to the plan's log; an order that failed for a
     * store or a record that could not be reached is not written, so the next start orders it.
     */
    private List<Ordered> order(
            final Plans plans, final Plan plan, final List<String> runs, final String project) {
        final Map<String, List<String>> byRun = plan.scope().byRun();
        final List<Ordered> made = new ArrayList<>();
        for (final String run : runs) {
            final List<String> issues = byRun.getOrDefault(run, List.of());
            final @Nullable String story = plan.scope().noStory(run) ? null : run;
            Ordered ordered;
            try {
                ordered =
                        new Ordered(
                                run, story, issues, orderOne(plan.id(), story, run, issues), null);
            } catch (final WorkRefusal refused) {
                ordered = new Ordered(run, story, issues, null, refused);
            } catch (final RuntimeException failed) {
                // A store or a record that fails leaves this order undone; the others go on.
                ordered =
                        new Ordered(
                                run,
                                story,
                                issues,
                                null,
                                WorkRefusal.recordUnavailable(
                                        project,
                                        "The order failed: " + failed.getClass().getSimpleName()));
            }
            final @Nullable WorkRefusal refused = ordered.refused();
            if (refused != null && !UNSURE.contains(refused.name())) {
                try {
                    plans.orderRefused(run, refused.name());
                } catch (final RuntimeException unwritten) {
                    told.accept(
                            "The refused order of "
                                    + run
                                    + " in plan "
                                    + plan.id()
                                    + " was not written: "
                                    + unwritten.getMessage());
                }
            }
            made.add(ordered);
        }
        return made;
    }

    /**
     * Orders one story's chosen issues into the released plan, toward the state its backlog leads
     * to, in the first mode its work rule offers; an issue whose blockers all go into one task goes
     * there with them, and any other only a blocker or a wait holds back waits in the run made,
     * which makes no offer where all of them wait. An issue of no story is ordered as a story of
     * that one issue, under the issue's id, unless its id cannot stand as a story's.
     */
    private Order orderOne(
            final String plan,
            final @Nullable String story,
            final String run,
            final List<String> issues) {
        if (story == null && !NoStoryRuns.workable(run)) {
            throw WorkRefusal.issueOfNoStory(run);
        }
        final String key = story == null ? run : story;
        final Board board = NoStoryRuns.with(store.board(), key);
        final String to =
                StoryState.of(board.workflow(), List.of())
                        .map(StoryState::building)
                        .orElseThrow(() -> WorkRefusal.invalidSettings(StoryState.NO_RULE));
        // The rule's modes alone: the order itself judges which issues start and which wait.
        final List<String> modes =
                WorkProposal.rule(
                                board, rules.current(), WorkProposal.story(board, key), to, issues)
                        .modes();
        if (modes.isEmpty()) {
            throw WorkRefusal.invalidSettings("The story's work rule offers no mode.");
        }
        return orders.order(
                key,
                to,
                new WorkOrder.Decision(
                        modes.getFirst(), Basis.of(board), null, "", null, null, issues, null),
                Start.into(plan));
    }

    private PlanRecording plans(final String project) {
        final @Nullable PlanRecording plans = recording;
        if (plans == null) {
            throw WorkRefusal.noPlan(project, "The project keeps no plan.");
        }
        return plans;
    }
}
