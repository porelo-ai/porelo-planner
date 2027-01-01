package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * Answers an issue of a plan that asks the person, for the plan's deputy or the person. Who calls,
 * whether the plan runs, what was seen and whether the answer fits are judged in the hold of the
 * work record that writes the answer, so nothing changes between the judgment and the write. The
 * answer changes the record alone; the plan starts what it has done again.
 */
public final class DeputyAnswers {

    /** Judges a call against the work record in the hold that writes. */
    @FunctionalInterface
    public interface Caller {

        /**
         * Judges the call.
         *
         * @param work the work record
         * @return the deputy's task, or null for the person
         * @throws WorkRefusal when the task may not answer in the plan
         */
        @Nullable TaskRole judge(Snapshot work);
    }

    /**
     * An answer as the caller gives it.
     *
     * @param answer the answer
     * @param reason why, one line
     * @param seenIssue the issue's version the caller saw
     * @param seenItem the item's mark the caller saw
     */
    public record Asked(DeputyAnswer answer, String reason, String seenIssue, String seenItem) {}

    /**
     * An answer as kept.
     *
     * @param issue the issue
     * @param answer the answer
     * @param revision the plan's revision that holds it
     */
    public record Given(String issue, DeputyAnswer answer, long revision) {}

    /** Whether a plan starts nothing now, as its project's last pass decided. */
    public enum Hold {
        /** It starts nothing. */
        HELD,
        /** It reached a usage bound of its own: it starts nothing, and an item may be left. */
        OVER_BOUND,
        /** Its work goes on. */
        GOES_ON,
        /** No pass was made yet, as right after the planner's start. */
        UNKNOWN
    }

    /**
     * An issue of a plan that asks, with what an answer to it names.
     *
     * @param issueVersion the issue's own version
     * @param itemMark the mark of what it asks
     * @param answers what the plan's deputy may answer now
     */
    public record Need(String issueVersion, String itemMark, List<DeputyAnswer> answers) {
        /** Copies the answers. */
        public Need {
            answers = List.copyOf(answers);
        }
    }

    /**
     * A plan's work as one read of the record and the board found it.
     *
     * @param work the work record
     * @param board the board, or null for an ended plan, for which none is read
     * @param revision the plan's revision
     * @param needs each issue of the plan's runs that asks, by its id
     */
    public record Open(
            Snapshot work, @Nullable Board board, long revision, Map<String, Need> needs) {
        /** Copies the issues. */
        public Open {
            needs = Map.copyOf(needs);
        }
    }

    private final PlanningStore store;
    private final ProjectRules rules;
    private final RunSaves saves;
    private final Clock clock;
    private final @Nullable PlanRecording recording;

    DeputyAnswers(
            final PlanningStore store,
            final ProjectRules rules,
            final RunSaves saves,
            final Clock clock,
            final @Nullable PlanRecording recording) {
        this.store = store;
        this.rules = rules;
        this.saves = saves;
        this.clock = clock;
        this.recording = recording;
    }

    /**
     * Gives an answer once; the same answer of the same caller on the same versions answers what
     * the first one did and writes nothing.
     *
     * @param project the project's name, for a refusal
     * @param plan the plan's id
     * @param issue the issue
     * @param asked the answer
     * @param caller judges who answers
     * @param held whether the plan starts nothing now
     * @return the answer as kept
     * @throws WorkRefusal when the answer is refused, the record then being as it was
     * @throws StoreException.Busy when a deputy answers while it is not known whether the plan is
     *     held
     */
    public Given answer(
            final String project,
            final String plan,
            final String issue,
            final Asked asked,
            final Caller caller,
            final Hold held) {
        Ids.issue(issue);
        try {
            new Reason(asked.answer().name(), asked.reason());
        } catch (final IllegalArgumentException notALine) {
            throw WorkRefusal.invalidSettings("The reason is one line of 1 to 400 characters.");
        }
        return saves.locked(
                session -> {
                    final Snapshot work = saves.read(session);
                    final @Nullable TaskRole role = caller.judge(work);
                    final Plan now = released(project, plan, work);
                    final String key = DeputyItem.key(plan, issue);
                    final DeputyItem item = work.deputy().getOrDefault(key, DeputyItem.NONE);
                    final DeputyItem.@Nullable Last last = item.last();
                    if (last != null && repeats(last, asked, role)) {
                        return new Given(issue, asked.answer(), last.revision());
                    }
                    refuseAtRest(project, plan, now, held, asked.answer(), role != null);
                    final Run run = asking(work, plan, issue);
                    final Board board = NoStoryRuns.with(store.board(), work.runs().values());
                    final Issue stands =
                            board.issue(issue).orElseThrow(() -> WorkRefusal.noSuchNeed(issue));
                    if (!asked.seenIssue().equals(stands.version().value())
                            || !asked.seenItem().equals(item.mark())) {
                        throw WorkRefusal.itemMoved(
                                issue,
                                stands.state(),
                                maker(Objects.requireNonNull(recording).plans(plan), issue),
                                now.revision());
                    }
                    final Draft draft = new Draft(run);
                    final Set<String> answered =
                            judged(
                                    work,
                                    board,
                                    plan,
                                    draft,
                                    run,
                                    issue,
                                    asked.answer(),
                                    role != null);
                    final Map<String, DeputyItem> items = new LinkedHashMap<>(work.deputy());
                    final Instant at = clock.instant();
                    for (final String id : answered) {
                        final DeputyItem of =
                                items.getOrDefault(DeputyItem.key(plan, id), DeputyItem.NONE);
                        items.put(
                                DeputyItem.key(plan, id),
                                of.answered(
                                        new DeputyItem.Last(
                                                asked.answer().name(),
                                                at.toString(),
                                                asked.reason(),
                                                Objects.requireNonNull(run.issues().get(id))
                                                        .reason(),
                                                role == null ? null : role.role().name(),
                                                role == null ? null : role.offer(),
                                                board.issue(id)
                                                        .map(found -> found.version().value())
                                                        .orElse(""),
                                                of.mark(),
                                                0,
                                                true)));
                    }
                    try {
                        Snapshot after =
                                IssueBuilds.goingOn(
                                                RunSaves.replace(work, draft.freeze()),
                                                draft.leftWork)
                                        .withDeputy(items);
                        if (role != null) {
                            for (final String id : answered) {
                                after =
                                        DeputyRecord.noted(
                                                after,
                                                plan,
                                                PlanDeputy.Act.answer(
                                                        at, id, asked.answer().name()));
                            }
                        }
                        session.write(after);
                    } catch (final DeputyItems.Unrecorded e) {
                        throw WorkRefusal.recordUnavailable(
                                project,
                                "The plan's event of the answer could not be written, so nothing"
                                        + " was.");
                    }
                    final DeputyItem.Last kept =
                            Objects.requireNonNull(
                                    Objects.requireNonNull(session.read().deputy().get(key))
                                            .last());
                    return new Given(issue, asked.answer(), kept.revision());
                });
    }

    /**
     * Reads what the issues of a plan ask and what its deputy may answer to each now: an answer is
     * named only where {@link #answer} would take it from the deputy on the versions read.
     *
     * @param project the project's name, for a refusal
     * @param plan the plan's id
     * @param caller judges who reads, before anything of the plan is told
     * @param held whether the plan starts nothing now
     * @return the plan's work, no issue asking in a plan that ended
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan the project does not hold
     */
    public Open open(
            final String project, final String plan, final Caller caller, final Hold held) {
        final Snapshot work = saves.standing();
        caller.judge(work);
        final Plan now = released(project, plan, work);
        if (ended(now)) {
            return new Open(work, null, now.revision(), Map.of());
        }
        final Board board = NoStoryRuns.with(store.board(), work.runs().values());
        final Map<String, Need> needs = new LinkedHashMap<>();
        for (final Run run : work.runs().values()) {
            if (!plan.equals(run.plan())) {
                continue;
            }
            for (final String issue : run.issues().keySet()) {
                final @Nullable Issue stands = board.issue(issue).orElse(null);
                if (stands != null
                        && !needs.containsKey(issue)
                        && Objects.requireNonNull(run.issues().get(issue)).needsYou()) {
                    needs.put(
                            issue,
                            new Need(
                                    stands.version().value(),
                                    work.deputy()
                                            .getOrDefault(
                                                    DeputyItem.key(plan, issue), DeputyItem.NONE)
                                            .mark(),
                                    Stream.of(DeputyAnswer.values())
                                            .filter(
                                                    answer ->
                                                            takes(
                                                                    project, plan, now, held, work,
                                                                    board, issue, answer))
                                            .toList()));
                }
            }
        }
        return new Open(work, board, now.revision(), needs);
    }

    /** Whether the deputy's answer would be taken now. */
    private boolean takes(
            final String project,
            final String plan,
            final Plan now,
            final Hold held,
            final Snapshot work,
            final Board board,
            final String issue,
            final DeputyAnswer answer) {
        try {
            refuseAtRest(project, plan, now, held, answer, true);
            final Run run = asking(work, plan, issue);
            judged(work, board, plan, new Draft(run), run, issue, answer, true);
            return true;
        } catch (final WorkRefusal | StoreException.Busy refused) {
            return false;
        }
    }

    private boolean ended(final Plan plan) {
        return !plan.running() || !clock.instant().isBefore(plan.bounds().end());
    }

    /**
     * Refuses an answer in a plan of which nothing starts; one over a usage bound of its own still
     * takes that an item is left. While no pass of the project decided that yet, the deputy's waits
     * for it, since the plan may be held.
     */
    private void refuseAtRest(
            final String project,
            final String plan,
            final Plan now,
            final Hold held,
            final DeputyAnswer answer,
            final boolean deputy) {
        refuseAtRest(
                project,
                plan,
                ended(now),
                held == Hold.OVER_BOUND && answer == DeputyAnswer.LEAVE ? Hold.GOES_ON : held,
                deputy);
    }

    /**
     * Refuses a call in a plan of which nothing starts; a task's waits while no pass of the project
     * decided that yet, since the plan may be held.
     */
    static void refuseAtRest(
            final String project,
            final String plan,
            final boolean ended,
            final Hold held,
            final boolean task) {
        if (ended) {
            throw WorkRefusal.planNotRunning(plan, "ENDED");
        }
        if (held == Hold.HELD || held == Hold.OVER_BOUND) {
            throw WorkRefusal.planNotRunning(plan, "HELD");
        }
        if (task && held == Hold.UNKNOWN) {
            throw new StoreException.Busy(project);
        }
    }

    /** Plans the answer into the draft, refused while a save of the issue's run is under way. */
    private Set<String> judged(
            final Snapshot work,
            final Board board,
            final String plan,
            final Draft draft,
            final Run run,
            final String issue,
            final DeputyAnswer answer,
            final boolean deputy) {
        RunGuards.refuseInFlight(work, Set.of(issue), Set.of(run.story()));
        return new DeputyJudge(work, board, rules.current(), run, plan, deputy, saves)
                .judged(draft, issue, answer);
    }

    /** A plan that is no draft. */
    private Plan released(final String project, final String plan, final Snapshot work) {
        final @Nullable Plan now =
                recording == null || !PlanIds.valid(plan)
                        ? null
                        : recording.plans(plan).current(work);
        if (now == null || now.state() == PlanState.DRAFT) {
            throw WorkRefusal.noPlan(project, "The project has no such plan.");
        }
        return now;
    }

    /** Whether a caller gives the answer it gave last, on the versions it named then. */
    private static boolean repeats(
            final DeputyItem.Last last, final Asked asked, final @Nullable TaskRole role) {
        return last.answer().equals(asked.answer().name())
                && last.seenIssue().equals(asked.seenIssue())
                && last.seenItem().equals(asked.seenItem())
                && Objects.equals(last.offer(), role == null ? null : role.offer());
    }

    /** The plan's run whose issue asks. */
    private static Run asking(final Snapshot work, final String plan, final String issue) {
        return work.runs().values().stream()
                .filter(run -> plan.equals(run.plan()))
                .filter(
                        run -> {
                            final NextStep.@Nullable Progress progress = run.issues().get(issue);
                            return progress != null && progress.needsYou();
                        })
                .findFirst()
                .orElseThrow(() -> WorkRefusal.noSuchNeed(issue));
    }

    /** Who made the last change of the issue the plan's log keeps. */
    private static String maker(final Plans plans, final String issue) {
        final List<PlanEvent> kept = new ArrayList<>(plans.kept());
        java.util.Collections.reverse(kept);
        return kept.stream()
                .filter(
                        event ->
                                event.subject().equals(issue)
                                        || List.of(
                                                        event.change()
                                                                .getOrDefault("issues", "")
                                                                .split(","))
                                                .contains(issue))
                .map(event -> event.maker().kind())
                .findFirst()
                .orElse(Maker.Kind.OUTSIDE)
                .name();
    }
}
