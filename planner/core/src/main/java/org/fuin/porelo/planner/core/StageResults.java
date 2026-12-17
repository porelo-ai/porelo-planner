package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun.Mark;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * The results stages hand in: taken once per offer, saved through the store with the offer's
 * outcome recorded, and a repeated hand-in answered by the first outcome. The result goes to the
 * store itself and is marked and settled on the record; the run's saves, which know nothing of it,
 * read the record, record a refusal no run owns and abandon a mark that could not settle.
 */
final class StageResults {

    private final PlanningStore store;
    private final Record record;
    private final java.util.function.Consumer<String> told;
    private final RunSaves saves;

    StageResults(
            final PlanningStore store,
            final Record record,
            final java.util.function.Consumer<String> told,
            final RunSaves saves) {
        this.store = store;
        this.record = record;
        this.told = told;
        this.saves = saves;
    }

    /**
     * Takes the result a stage's task handed in for its offer, once per offer: a sound result is
     * saved through the store, which moves its issues to the rule's done state, those a readiness
     * check finds not ready back to the rule's from state, and the offer's outcome is recorded, so
     * a repeated hand-in answers the first outcome and writes nothing.
     *
     * @param task the task's name, as the offer was bound to it when it started
     * @param offer the offer
     * @param handIn the hand-in
     * @return the outcome, saved or missing
     * @throws WorkRefusal {@code InvalidSettings} for a malformed task name, {@code
     *     TaskNotAnswered} for an unknown, void or foreign offer, {@code ResultRefused} for an
     *     offer that takes no result now or a result that is refused
     */
    HandedResults.Answer result(
            final String task, final String offer, final HandedResults.HandIn handIn) {
        return result(task, offer, handIn, board -> {});
    }

    /**
     * As {@link #result(String, String, HandedResults.HandIn)}, with the result's texts judged
     * under the record's lock: the refusals come in this order - a malformed task name, an unknown,
     * void or foreign offer, an offer in flight, taking no result or not at work, then whatever
     * {@code judge} throws, then the result's own faults. A refusal the judge throws records
     * nothing, so the result may be sent again, repaired or confirmed.
     *
     * @param task the task's name, as the offer was bound to it when it started
     * @param offer the offer
     * @param handIn the hand-in
     * @param judge judges the result's texts against the board read under the lock, the same board
     *     the result is then checked against, and throws to refuse them
     * @return the outcome, saved or missing
     * @throws WorkRefusal {@code InvalidSettings} for a malformed task name, {@code
     *     TaskNotAnswered} for an unknown, void or foreign offer, {@code ResultRefused} for an
     *     offer that takes no result now or a result that is refused
     */
    HandedResults.Answer result(
            final String task,
            final String offer,
            final HandedResults.HandIn handIn,
            final Consumer<Board> judge) {
        if (!Ids.isTask(task)) {
            throw WorkRefusal.invalidSettings();
        }
        HandedResults.offer(offer);
        return record.<Supplier<HandedResults.Answer>>locked(
                        session -> {
                            final Snapshot snapshot = saves.read(session);
                            final HandedResults.Handed known = snapshot.results().get(offer);
                            if (known != null && !known.task().equals(task)) {
                                throw WorkRefusal.taskNotAnswered(task, offer);
                            }
                            final boolean waiting =
                                    known != null && HandedResults.WAITING.equals(known.status());
                            if (known != null && !waiting) {
                                final HandedResults.Answer replayed =
                                        replayed(session, snapshot, offer, known);
                                return () -> replayed;
                            }
                            final Run run =
                                    snapshot.runs().values().stream()
                                            .filter(
                                                    r ->
                                                            r.offers().stream()
                                                                    .anyMatch(
                                                                            o ->
                                                                                    o.id().equals(
                                                                                                    offer)))
                                            .findFirst()
                                            .orElseThrow(
                                                    () -> WorkRefusal.taskNotAnswered(task, offer));
                            final Offer bound =
                                    run.offers().stream()
                                            .filter(o -> o.id().equals(offer))
                                            .findFirst()
                                            .orElseThrow();
                            if (bound.status().equals("VOID")
                                    || bound.task() != null && !task.equals(bound.task())) {
                                throw WorkRefusal.taskNotAnswered(task, offer);
                            }
                            final NextStep.Binding binding = bound.binding();
                            // A result is never judged on a run, or saved beside a save, still in
                            // flight.
                            RunGuards.refuseInFlight(
                                    snapshot,
                                    Set.copyOf(binding.issues()),
                                    Set.of(run.story()),
                                    null);
                            final WorkRule.Result kind = binding.rule().result();
                            if (kind == null || !binding.role().handsBackResult()) {
                                throw HandedResults.refused(
                                        "offer: The offer's task hands back no result.");
                            }
                            // A result the forge refused for access stays to be handed in after the
                            // end,
                            // as does one whose end the store refused before it wrote anything.
                            if (!(bound.status().equals("STARTED")
                                            || bound.status().equals("ENDED")
                                                    && (waiting
                                                            || ReportIntake.unsaved(run, bound)))
                                    || run.stopped()
                                    || run.halted()) {
                                throw HandedResults.refused(
                                        "offer: The offer's task is not at work.");
                            }
                            // The texts are judged against the board as it stands under the lock,
                            // so no write between a read and this one makes a line count as
                            // unchanged, and only once the offer is known to take this result.
                            final Board board = NoStoryRuns.with(store.board(), run);
                            judge.accept(board);
                            final List<String> faults =
                                    HandedResults.check(kind, binding.issues(), handIn);
                            if (!faults.isEmpty()) {
                                write(
                                        session,
                                        waitEnded(
                                                HandedResults.with(
                                                        snapshot,
                                                        offer,
                                                        HandedResults.REFUSED,
                                                        task,
                                                        binding.issues(),
                                                        faults,
                                                        ""),
                                                offer,
                                                binding.issues(),
                                                "its result was refused: " + faults.getFirst()));
                                throw HandedResults.refused(faults);
                            }
                            final String missing = handIn.missing();
                            if (missing != null) {
                                write(
                                        session,
                                        waitEnded(
                                                HandedResults.with(
                                                        snapshot,
                                                        offer,
                                                        HandedResults.MISSING,
                                                        task,
                                                        binding.issues(),
                                                        List.of(),
                                                        missing),
                                                offer,
                                                binding.issues(),
                                                "its result is missing: " + missing));
                                final HandedResults.Answer missed =
                                        new HandedResults.Answer(
                                                HandedResults.MISSING, board, binding.issues());
                                return () -> missed;
                            }
                            final String unowned = unowned(board, binding);
                            if (unowned != null) {
                                final List<String> said = List.of("issues: " + unowned);
                                final Snapshot refused =
                                        HandedResults.with(
                                                snapshot,
                                                offer,
                                                HandedResults.REFUSED,
                                                task,
                                                binding.issues(),
                                                said,
                                                "");
                                final Draft draft = new Draft(run);
                                for (final String id : binding.issues()) {
                                    final NextStep.Progress p = draft.progress.get(id);
                                    if (p != null) {
                                        draft.unavailable(
                                                id, p, "its result was refused: " + said.get(0));
                                    }
                                }
                                RunSaves.written(
                                        saves.save(
                                                session,
                                                refused,
                                                draft,
                                                RunGuards.NOTHING,
                                                offer,
                                                board,
                                                null,
                                                Basis.none()));
                                throw HandedResults.refused(said);
                            }
                            final ResultFlight flight =
                                    saved(session, snapshot, offer, task, binding, kind, handIn);
                            return () -> land(flight);
                        })
                .get();
    }

    /**
     * A stage result's save marked pending in the record under its id, to be written outside the
     * record's lock.
     *
     * @param mark the record's mark
     * @param save the save's id
     * @param offer the offer
     * @param task the task
     * @param binding the offer's binding
     * @param before the offer's result before the save
     * @param result the result
     */
    private record ResultFlight(
            Mark mark,
            String save,
            String offer,
            String task,
            NextStep.Binding binding,
            HandedResults.@Nullable Handed before,
            StageResult result) {}

    /**
     * Marks a checked result pending in one short step of the record, so no stop between saves it
     * twice and a close waits for it; its save is written by {@link #land(ResultFlight)}.
     */
    ResultFlight saved(
            final Session session,
            final Snapshot snapshot,
            final String offer,
            final String task,
            final NextStep.Binding binding,
            final WorkRule.Result kind,
            final HandedResults.HandIn handIn) {
        final StageResult result =
                HandedResults.result(
                        kind,
                        binding.state(),
                        binding.rule().done(),
                        // A readiness check's rule names its one from state, checked by WorkRules.
                        binding.rule().from().getFirst(),
                        java.util.Objects.requireNonNull(handIn.result()));
        final String save = UUID.randomUUID().toString();
        final HandedResults.@Nullable Handed before = snapshot.results().get(offer);
        session.preflight(HandedResults.pending(snapshot, offer, task, binding.issues(), save));
        final Mark mark =
                record.mark(
                        save,
                        now -> HandedResults.pending(now, offer, task, binding.issues(), save));
        return new ResultFlight(mark, save, offer, task, binding, before, result);
    }

    /** Writes a marked result through the store, holding no lock of the record, and settles it. */
    HandedResults.Answer land(final ResultFlight flight) {
        final String offer = flight.offer();
        final String task = flight.task();
        final List<String> issues = flight.binding().issues();
        final Board saved;
        try {
            saved = store.saveResult(flight.result());
        } catch (final UnsupportedOperationException notOffered) {
            // A store that saves no result saved nothing, so the result is taken again.
            throw RunSaves.settledAfter(
                    notOffered,
                    () ->
                            settleResult(
                                    flight,
                                    now -> HandedResults.kept(now, offer, flight.before())));
        } catch (final StoreException.NoForgeAccess noAccess) {
            // Nothing was written; kept as waiting, so the task's end loses no result handed in
            // again once the owner account handed a token on.
            throw RunSaves.settledAfter(
                    noAccess,
                    () ->
                            settleResult(
                                    flight,
                                    now ->
                                            asking(
                                                    HandedResults.with(
                                                            now,
                                                            offer,
                                                            HandedResults.WAITING,
                                                            task,
                                                            issues,
                                                            List.of(),
                                                            ""),
                                                    offer,
                                                    issues,
                                                    WorkRun.RESULT_WAITS)));
        } catch (final StoreException.Busy | StoreException.StaleRevision notStarted) {
            // The store refuses these before it writes anything, so the result is taken again
            // later.
            throw RunSaves.settledAfter(
                    notStarted,
                    () ->
                            settleResult(
                                    flight,
                                    now -> HandedResults.kept(now, offer, flight.before())));
        } catch (final RuntimeException | Error failed) {
            final List<String> said =
                    List.of(
                            "result: The store did not save the result: "
                                    + HandedResults.bound(
                                            failed.getMessage() == null
                                                    ? failed.getClass().getSimpleName()
                                                    : failed.getMessage()));
            // An Error is thrown on as it is, after its result is recorded as refused.
            throw RunSaves.settledAfter(
                    failed instanceof Error ? failed : HandedResults.refused(said),
                    () ->
                            settleResult(
                                    flight,
                                    now ->
                                            waitEnded(
                                                    HandedResults.with(
                                                            now,
                                                            offer,
                                                            HandedResults.REFUSED,
                                                            task,
                                                            issues,
                                                            said,
                                                            ""),
                                                    offer,
                                                    issues,
                                                    "its result was refused: " + said.getFirst())));
        }
        settleResult(
                flight,
                now ->
                        unasked(
                                HandedResults.with(
                                        now,
                                        offer,
                                        HandedResults.SAVED,
                                        task,
                                        issues,
                                        List.of(),
                                        ""),
                                offer,
                                issues,
                                WorkRun.RESULT_WAITS));
        return new HandedResults.Answer(HandedResults.SAVED, saved, issues);
    }

    /** The issues of the story that ask nobody yet, asking the person under the reason. */
    private Snapshot asking(
            final Snapshot snapshot,
            final String offer,
            final List<String> issues,
            final String reason) {
        return progressed(
                snapshot,
                offer,
                draft ->
                        issues.forEach(
                                id ->
                                        draft.progress.computeIfPresent(
                                                id,
                                                (key, p) ->
                                                        p.needsYou() ? p : p.attention(reason))));
    }

    /** The issues that ask under the reason, asking nothing any more. */
    private Snapshot unasked(
            final Snapshot snapshot,
            final String offer,
            final List<String> issues,
            final String reason) {
        return progressed(
                snapshot,
                offer,
                draft ->
                        issues.forEach(
                                id ->
                                        draft.progress.computeIfPresent(
                                                id,
                                                (key, p) ->
                                                        p.reason().equals(reason)
                                                                ? new NextStep.Progress(
                                                                        p.rounds(),
                                                                        p.findings(),
                                                                        false,
                                                                        "NONE",
                                                                        p.answer())
                                                                : p)));
    }

    /**
     * The issues that wait for their result's save, asking the person under the reason that holds
     * once the result is refused or missing: its next step is not available.
     */
    private Snapshot waitEnded(
            final Snapshot snapshot,
            final String offer,
            final List<String> issues,
            final String why) {
        return progressed(
                snapshot,
                offer,
                draft ->
                        issues.forEach(
                                id -> {
                                    final NextStep.Progress p = draft.progress.get(id);
                                    if (p != null && p.reason().equals(WorkRun.RESULT_WAITS)) {
                                        draft.unavailable(id, p, why);
                                    }
                                }));
    }

    private Snapshot progressed(
            final Snapshot snapshot,
            final String offer,
            final java.util.function.Consumer<Draft> change) {
        Snapshot next = snapshot;
        for (final Run run : snapshot.runs().values()) {
            if (run.offers().stream().noneMatch(o -> o.id().equals(offer))) {
                continue;
            }
            final Draft draft = new Draft(run);
            change.accept(draft);
            final Run frozen = draft.freeze();
            if (!frozen.equals(run)) {
                // A flight of another issue of the story may be at the store: its settling keeps
                // this outcome.
                next =
                        run.pending() == null
                                ? RunSaves.replace(next, frozen)
                                : RunSaves.restated(next, frozen);
                saves.tell(draft);
            }
        }
        return next;
    }

    /**
     * Records a result save's outcome for its own offer alone, on the record as it stands now;
     * refused when the offer's pending result is not this save's. An outcome that cannot be
     * recorded ends the mark with the result left pending, for the repair at the next open, and is
     * told in one line.
     */
    private void settleResult(
            final ResultFlight flight, final java.util.function.UnaryOperator<Snapshot> outcome) {
        try {
            record.outcome(
                    flight.mark(),
                    now -> {
                        final HandedResults.Handed standing = now.results().get(flight.offer());
                        if (standing == null
                                || !HandedResults.PENDING.equals(standing.status())
                                || !flight.save().equals(standing.save())) {
                            throw new IllegalStateException("The result's mark is not this save's");
                        }
                        return outcome.apply(now);
                    });
        } catch (final RuntimeException | Error unsettled) {
            saves.abandon(flight.mark(), unsettled);
            try {
                told.accept(
                        "The outcome of the result save "
                                + flight.save()
                                + " of offer "
                                + flight.offer()
                                + " was not recorded, so the next open refuses it: "
                                + unsettled.getMessage());
            } catch (final RuntimeException untold) {
                // The result stays pending for the repair; only the line is lost.
            }
            throw unsettled;
        }
    }

    /** Answers an offer's recorded outcome; a save in flight is refused as in flight. */
    private HandedResults.Answer replayed(
            final Session session,
            final Snapshot snapshot,
            final String offer,
            final HandedResults.Handed known) {
        switch (known.status()) {
            case HandedResults.SAVED, HandedResults.MISSING -> {
                return new HandedResults.Answer(known.status(), store.board(), known.issues());
            }
            case HandedResults.PENDING ->
                    // Its own save is still at the store, which alone settles it; a save a stopped
                    // planner left is refused by the repair at open.
                    throw HandedResults.refused(List.of(HandedResults.IN_FLIGHT));
            default -> throw HandedResults.refused(known.faults());
        }
    }

    private static void write(final Session session, final Snapshot snapshot) {
        session.preflight(snapshot);
        session.write(snapshot);
    }

    /**
     * Why the offer's issues can no longer take its result: no longer its own, out of its working
     * state, or taken over by a person; null when they all can. An issue its tracker has closed
     * while it was in work still takes it, and the result leaves it closed.
     */
    private static @Nullable String unowned(final Board board, final NextStep.Binding binding) {
        java.util.Optional<String> held = board.holdsWork(binding.story());
        for (final String id : binding.issues()) {
            held = held.or(() -> board.holdsEdit(id));
        }
        if (held.isPresent()) {
            return held.get();
        }
        if (!NextStep.owns(board, binding)) {
            return "The issues no longer belong to story "
                    + binding.story()
                    + " in repository "
                    + binding.repository()
                    + ".";
        }
        for (final String id : binding.issues()) {
            final Issue issue = board.issue(id).orElseThrow();
            if (!issue.state().equals(binding.state())) {
                return id + " no longer stands in " + binding.state() + ".";
            }
            if (issue.worker() == Worker.MANUAL) {
                return id + " is now worked by a person.";
            }
        }
        return null;
    }
}
