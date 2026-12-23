package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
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
     */
    public Given answer(
            final String project,
            final String plan,
            final String issue,
            final Asked asked,
            final Caller caller,
            final boolean held) {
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
                    final @Nullable Plans plans =
                            recording == null || !PlanIds.valid(plan)
                                    ? null
                                    : recording.plans(plan);
                    final @Nullable Plan now = plans == null ? null : plans.current(work);
                    if (plans == null || now == null || now.state() == PlanState.DRAFT) {
                        throw WorkRefusal.noPlan(project, "The project has no such plan.");
                    }
                    final String key = DeputyItem.key(plan, issue);
                    final DeputyItem item = work.deputy().getOrDefault(key, DeputyItem.NONE);
                    final DeputyItem.@Nullable Last last = item.last();
                    if (last != null && repeats(last, asked, role)) {
                        return new Given(issue, asked.answer(), last.revision());
                    }
                    if (!now.running() || !clock.instant().isBefore(now.bounds().end())) {
                        throw WorkRefusal.planNotRunning(plan, "ENDED");
                    }
                    if (held) {
                        throw WorkRefusal.planNotRunning(plan, "HELD");
                    }
                    final Run run = asking(work, plan, issue);
                    RunGuards.refuseInFlight(work, Set.of(issue), Set.of(run.story()));
                    final Board board = NoStoryRuns.with(store.board(), work.runs().values());
                    final Issue stands =
                            board.issue(issue).orElseThrow(() -> WorkRefusal.noSuchNeed(issue));
                    if (!asked.seenIssue().equals(stands.version().value())
                            || !asked.seenItem().equals(item.mark())) {
                        throw WorkRefusal.itemMoved(
                                issue, stands.state(), maker(plans, issue), now.revision());
                    }
                    final Draft draft = new Draft(run);
                    final Set<String> answered =
                            new DeputyJudge(work, board, rules.current(), run, plan, role != null)
                                    .judged(draft, issue, asked.answer());
                    final Map<String, DeputyItem> items = new LinkedHashMap<>(work.deputy());
                    for (final String id : answered) {
                        final DeputyItem of =
                                items.getOrDefault(DeputyItem.key(plan, id), DeputyItem.NONE);
                        items.put(
                                DeputyItem.key(plan, id),
                                of.answered(
                                        new DeputyItem.Last(
                                                asked.answer().name(),
                                                clock.instant().toString(),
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
                    session.write(RunSaves.replace(work, draft.freeze()).withDeputy(items));
                    final DeputyItem.Last kept =
                            Objects.requireNonNull(
                                    Objects.requireNonNull(session.read().deputy().get(key))
                                            .last());
                    return new Given(issue, asked.answer(), kept.revision());
                });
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
