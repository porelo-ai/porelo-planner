package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Ended;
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
    private final RunSaves saves;

    /**
     * Judges the issues of one run as it stands.
     *
     * @param work the work record
     * @param board the board
     * @param rules the project's work rules
     * @param run the run
     * @param plan the run's plan
     * @param deputy whether the plan's deputy answers; the person is bound by no count
     * @param saves makes the run's new offers
     */
    DeputyJudge(
            final Snapshot work,
            final Board board,
            final Work rules,
            final Run run,
            final String plan,
            final boolean deputy,
            final RunSaves saves) {
        this.work = work;
        this.board = board;
        this.rules = rules;
        this.run = run;
        this.plan = plan;
        this.deputy = deputy;
        this.saves = saves;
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
        if (fitting.isEmpty()
                || run.stopped()
                || run.halted()
                || persons(issue)
                || progress.reason().equals(WorkRun.START_REFUSED) && notPorelos(issue)) {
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

    /**
     * Whether Porelo refused no start of the issue though it asks for one: nobody knows whether the
     * task started, or the planner itself started none.
     */
    private boolean notPorelos(final String issue) {
        return run.offers().stream()
                .filter(offer -> offer.status().equals("OFFERED"))
                .filter(offer -> offer.binding().issues().contains(issue))
                .map(Offer::startRefusal)
                .anyMatch(
                        refusal ->
                                refusal != null
                                        && Set.of(
                                                        OfferStarts.START_UNKNOWN,
                                                        OfferStarts.NOT_STARTED)
                                                .contains(refusal.name()));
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
            if (!StartRule.drawn(offer.arguments().role(), offer.arguments().mode())) {
                // Only the person's press starts it, so nobody would send it again.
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

    /**
     * Sends the stopped reading to its rework, as the person's choice without words does; where the
     * rounds are used up it grants exactly one reading more.
     */
    private Set<String> reworked(final Draft draft, final String issue) {
        final Offer reading = last(issue, DeputyAnswer.OFFER_REWORK);
        try {
            if (reading.binding().reading()) {
                ReadingChoices.rework(
                        saves, work, board, rules, draft, run, reading, new ArrayList<>());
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
     * Offers the issue's work again in the state its last task worked it in, with that task's
     * settings; the issue stands there still, since such an end moves nothing. Work a task left
     * unpushed, finished or failed, goes on in that task, with every issue it worked. No reading is
     * granted by it.
     */
    private Set<String> returned(final Draft draft, final String issue) {
        final Offer ended = last(issue, DeputyAnswer.RETURN_TO_WORKING);
        final boolean unpushed = leftWork(ended);
        final List<String> issues = unpushed ? ended.binding().issues() : List.of(issue);
        final String state = ended.binding().state();
        final @Nullable WorkRule rule = WorkRules.check(board.workflow(), rules).rules().get(state);
        if (rule == null
                || unpushed && !goesOn(draft, ended, draft.progress(issue).reason())
                || issues.stream()
                        .anyMatch(
                                id ->
                                        run.places().containsKey(id)
                                                || !works(ended, draft.progress(id)))) {
            throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
        }
        try {
            final Offer again =
                    saves.offer(
                            NextStep.task(
                                    board,
                                    run.story(),
                                    issues.stream()
                                            .map(id -> board.issue(id).orElseThrow())
                                            .toList(),
                                    SharedTask.told(issues, before(issues)),
                                    state,
                                    rule,
                                    new NextStep.Settings(
                                            ended.binding().mode(),
                                            ended.arguments().agent(),
                                            ended.arguments().model()),
                                    run.comment(),
                                    issues.stream()
                                            .map(id -> draft.progress(id).findings())
                                            .map(NextStep::findingText)
                                            .filter(text -> !text.isEmpty())
                                            .collect(Collectors.joining("\n")),
                                    RunSaves.lastBuild(run, issue),
                                    null,
                                    PlanChat.of(plan, null),
                                    true),
                            run.story(),
                            run.plan());
            if (!rule.from().contains(state)
                    && !Takes.anothers(board, run.offers(), again).isEmpty()) {
                throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
            }
            draft.offers.add(again);
        } catch (final WorkRefusal | IllegalArgumentException cannotBuild) {
            throw persons(issue, DeputyAnswer.RETURN_TO_WORKING);
        }
        if (unpushed) {
            draft.leftWork.add(ended);
        }
        for (final String id : issues) {
            final NextStep.Progress before = draft.progress(id);
            final ReadingCycle.Rounds rounds = before.rounds();
            draft.progress.put(
                    id,
                    new NextStep.Progress(
                            new ReadingCycle.Rounds(rounds.rounds(), rounds.roundsMost(), false),
                            before.findings(),
                            false,
                            "NONE",
                            before.answer()));
        }
        return new LinkedHashSet<>(issues);
    }

    /**
     * Whether an issue is worked again without granting it a reading: no reading of it waits for a
     * choice, or the one that stopped is the very reading that failed, whose end brought a reading
     * of its own, and one is left.
     */
    private static boolean works(final Offer ended, final NextStep.Progress progress) {
        final ReadingCycle.Rounds rounds = progress.rounds();
        return !rounds.stopped()
                || ended.binding().reading()
                        && progress.unreadable()
                        && rounds.rounds() < rounds.roundsMost();
    }

    /**
     * Whether the task ended with commits it did not push. A reader delivers only its answer; what
     * it checked out to read is no work.
     */
    private static boolean leftWork(final Offer offer) {
        final @Nullable Ended ended = offer.ended();
        return ended != null && ended.unpushed() > 0 && !offer.binding().reading();
    }

    /**
     * Whether the task that left its work unpushed can go on with it: each issue it worked asks for
     * the one reason its end gave and is nobody else's, and the task ran unattended, since an
     * attended one takes no order.
     */
    private boolean goesOn(final Draft draft, final Offer ended, final String reason) {
        return ended.binding().mode().equals(NextStep.Settings.UNATTENDED)
                && ended.binding().issues().stream()
                        .allMatch(
                                id -> {
                                    final NextStep.@Nullable Progress each = draft.progress.get(id);
                                    return each != null
                                            && each.needsYou()
                                            && each.reason().equals(reason)
                                            && !persons(id)
                                            && last(id, DeputyAnswer.RETURN_TO_WORKING)
                                                    .id()
                                                    .equals(ended.id());
                                });
    }

    /** The blockers the run knew of that come before an issue in the same task, by the issue. */
    private Map<String, List<String>> before(final List<String> issues) {
        final Map<String, List<String>> before = new LinkedHashMap<>();
        for (final String id : issues) {
            final List<String> known = run.waitedFor().getOrDefault(id, List.of());
            final List<String> earlier =
                    issues.subList(0, issues.indexOf(id)).stream().filter(known::contains).toList();
            if (!earlier.isEmpty()) {
                before.put(id, earlier);
            }
        }
        return before;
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
