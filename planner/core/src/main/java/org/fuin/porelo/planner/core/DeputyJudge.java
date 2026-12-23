package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/**
 * Judges whether an answer fits an issue that asks and plans what it does to the issue's run. What
 * only the person answers is refused as such: a reason the table gives the deputy nothing for, a
 * run that was stopped, an issue a person works or moved, and one the deputy left to the person.
 */
final class DeputyJudge {

    private final Snapshot work;
    private final Board board;
    private final Work rules;
    private final Run run;
    private final String plan;
    private final boolean deputy;

    /**
     * Judges the issues of one run as it stands.
     *
     * @param work the work record
     * @param board the board
     * @param rules the project's work rules
     * @param run the run
     * @param plan the run's plan
     * @param deputy whether the plan's deputy answers; the person is bound by no count
     */
    DeputyJudge(
            final Snapshot work,
            final Board board,
            final Work rules,
            final Run run,
            final String plan,
            final boolean deputy) {
        this.work = work;
        this.board = board;
        this.rules = rules;
        this.run = run;
        this.plan = plan;
        this.deputy = deputy;
    }

    /**
     * Plans an answer into the run's draft.
     *
     * @param draft the run, changed as the answer says; to be dropped when this refuses
     * @param issue the issue that asks
     * @param answer the answer
     * @return the issues it answers for: of a start tried again, each of the offer's
     * @throws WorkRefusal {@code PersonOnly}, {@code NotTheDeputys} or {@code DeputyLimit}
     */
    Set<String> judged(final Draft draft, final String issue, final DeputyAnswer answer) {
        final NextStep.Progress progress = draft.progress(issue);
        final Set<DeputyAnswer> fitting = DeputyAnswer.to(progress.reason());
        if (fitting.isEmpty() || run.stopped() || run.halted() || persons(issue)) {
            throw persons(issue, answer);
        }
        if (!fitting.contains(answer)) {
            throw WorkRefusal.notTheDeputys(issue, progress.reason(), answer.name());
        }
        final Set<String> answered =
                switch (answer) {
                    case LEAVE -> Set.of(issue);
                    case RETRY_START -> started(draft, issue);
                    case OFFER_REWORK -> reworked(draft, issue);
                    case RETURN_TO_WORKING -> returned(draft, issue);
                };
        final int most = rules.deputy().retries();
        if (deputy && answer.bounded()) {
            for (final String id : answered) {
                if (item(id).count(answer.name()) >= most) {
                    throw WorkRefusal.deputyLimit(id, answer.name(), most);
                }
            }
        }
        return answered;
    }

    private DeputyItem item(final String issue) {
        return work.deputy().getOrDefault(DeputyItem.key(plan, issue), DeputyItem.NONE);
    }

    /** Whether a person works the issue, or the deputy left it to the person. */
    private boolean persons(final String issue) {
        final DeputyItem.@Nullable Last last = item(issue).last();
        return RunGuards.manual(board, issue)
                || deputy
                        && last != null
                        && last.stands()
                        && last.answer().equals(DeputyAnswer.LEAVE.name());
    }

    /** Refuses the deputy what is the person's, and the person what cannot be done. */
    private WorkRefusal persons(final String issue, final DeputyAnswer answer) {
        final NextStep.@Nullable Progress progress = run.issues().get(issue);
        final String reason = progress == null ? "NONE" : progress.reason();
        return deputy
                ? WorkRefusal.personOnly(issue, reason)
                : WorkRefusal.notTheDeputys(issue, reason, answer.name());
    }

    /** Takes the refusal off each refused offer of the issue, with the asks it raised. */
    private Set<String> started(final Draft draft, final String issue) {
        final Set<String> answered = new LinkedHashSet<>();
        for (final Offer offer : run.offers()) {
            final @Nullable StartRefusal refusal = offer.startRefusal();
            if (refusal == null
                    || !offer.status().equals("OFFERED")
                    || !offer.binding().issues().contains(issue)) {
                continue;
            }
            // Porelo refused nothing where nobody knows whether the task started, nor where the
            // planner itself started none.
            if (Set.of(OfferStarts.START_UNKNOWN, OfferStarts.NOT_STARTED)
                    .contains(refusal.name())) {
                throw persons(issue, DeputyAnswer.RETRY_START);
            }
            draft.set(MoveReactions.withoutStartRefusal(offer));
            answered.addAll(offer.binding().issues());
        }
        if (answered.isEmpty()) {
            throw persons(issue, DeputyAnswer.RETRY_START);
        }
        for (final String id : answered) {
            final NextStep.@Nullable Progress each = draft.progress.get(id);
            if (each == null
                    || !each.needsYou()
                    || !each.reason().equals(WorkRun.START_REFUSED)
                    || persons(id)) {
                throw persons(id, DeputyAnswer.RETRY_START);
            }
            draft.progress.put(id, each.settled());
        }
        return answered;
    }

    /** Sends the stopped reading to its rework, as the person's choice without words does. */
    private Set<String> reworked(final Draft draft, final String issue) {
        final Offer reading = last(issue, DeputyAnswer.OFFER_REWORK);
        try {
            if (reading.binding().reading()) {
                ReadingChoices.rework(work, board, rules, draft, run, reading, new ArrayList<>());
            }
        } catch (final ReadingCycle.Refused notStopped) {
            throw persons(issue, DeputyAnswer.OFFER_REWORK);
        }
        if (draft.progress(issue).needsYou()) {
            // Nothing could be offered, so the reading waits for the person's choice.
            throw persons(issue, DeputyAnswer.OFFER_REWORK);
        }
        return Set.of(issue);
    }

    /**
     * Offers the issue's work again in the state its failed task worked it in, with that task's
     * settings; the issue stands there still, since a failed end moves nothing.
     */
    private Set<String> returned(final Draft draft, final String issue) {
        final Offer failed = last(issue, DeputyAnswer.RETURN_TO_WORKING);
        final NextStep.Progress before = draft.progress(issue);
        final String state = failed.binding().state();
        final @Nullable WorkRule rule = WorkRules.check(board.workflow(), rules).rules().get(state);
        if (rule == null || run.places().containsKey(issue)) {
            throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
        }
        try {
            final ReadingCycle.Rounds rounds =
                    before.rounds().stopped()
                            ? ReadingCycle.choose(
                                            before.rounds(),
                                            before.rounds().rounds(),
                                            ReadingCycle.Choice.ONE_MORE_ROUND,
                                            "",
                                            before.findings(),
                                            before.unreadable())
                                    .rounds()
                            : before.rounds();
            final Offer again =
                    RunSaves.offer(
                            NextStep.task(
                                    board,
                                    run.story(),
                                    board.issue(issue).orElseThrow(),
                                    state,
                                    rule,
                                    new NextStep.Settings(
                                            failed.binding().mode(),
                                            failed.arguments().agent(),
                                            failed.arguments().model()),
                                    run.comment(),
                                    NextStep.findingText(before.findings()),
                                    RunSaves.lastBuild(run, issue),
                                    PlanChat.of(plan, null),
                                    true),
                            run.story());
            if (!rule.from().contains(state)
                    && !Takes.anothers(board, run.offers(), again).isEmpty()) {
                throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
            }
            draft.offers.add(again);
            draft.progress.put(
                    issue,
                    new NextStep.Progress(
                            rounds, before.findings(), false, "NONE", before.answer()));
        } catch (final WorkRefusal | IllegalArgumentException | ReadingCycle.Refused cannotBuild) {
            throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
        }
        return Set.of(issue);
    }

    /**
     * The task that worked the issue last, ended, with the issue still where it worked and free to
     * be worked again; an issue that stands elsewhere was moved by somebody.
     */
    private Offer last(final String issue, final DeputyAnswer answer) {
        final List<Offer> offers =
                run.offers().stream()
                        .filter(offer -> offer.binding().issues().contains(issue))
                        .toList();
        final @Nullable Offer last = offers.isEmpty() ? null : offers.getLast();
        final @Nullable Issue now = board.issue(issue).orElse(null);
        if (last == null
                || now == null
                || !last.status().equals("ENDED")
                || !last.binding().state().equals(now.state())
                || !NextStep.keeps(board, last.binding())
                || board.holdsWork(issue).isPresent()
                || NextStep.heldStory(board, run.story(), List.of(issue)).isPresent()
                || RunGuards.elsewhere(work, RunKeys.of(run), issue).isPresent()) {
            throw persons(issue, answer);
        }
        return last;
    }
}
