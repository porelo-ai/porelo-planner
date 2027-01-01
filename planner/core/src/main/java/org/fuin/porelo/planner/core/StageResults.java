package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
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
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * The results stages hand in: taken once per offer, saved through the queue with the offer's
 * outcome recorded, and a repeated hand-in answered by the first outcome. The result is one command
 * for each of its issues, judged on the versions the board showed; it is marked and settled on the
 * record; the run's saves, which know nothing of it, read the record, record a refusal no run owns
 * and abandon a mark that could not settle.
 */
final class StageResults {

    /** How often a result refused as changed is worked out anew and sent again for one hand-in. */
    static final int MOST_AGAIN = 3;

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
        final HandedResults.@Nullable Handed readFor = readAnew(task, offer);
        return saves.<Supplier<HandedResults.Answer>>locked(
                        session -> {
                            final Snapshot snapshot = saves.read(session);
                            final HandedResults.Handed known = snapshot.results().get(offer);
                            if (known != null && !known.task().equals(task)) {
                                throw WorkRefusal.taskNotAnswered(task, offer);
                            }
                            final boolean waiting = HandedResults.again(known);
                            final boolean unsure = unsure(known);
                            if (unsure && !java.util.Objects.equals(known, readFor)) {
                                // Another hand-in ended unanswered since the issues were read, so
                                // this one would be judged on a board without its write.
                                throw HandedResults.refused(List.of(HandedResults.IN_FLIGHT));
                            }
                            if (known != null && !waiting && !HandedResults.putOff(known)) {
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
                                    snapshot, Set.copyOf(binding.issues()), Set.of(run.story()));
                            final WorkRule.Result asked = binding.rule().result();
                            final StageResult.Kind kind = asked == null ? null : asked.stage();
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
                                                saves,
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
                                                saves,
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
                            final StageResult result = stageResult(binding, kind, handIn);
                            // Of a result that may stand, what surely does is not made again.
                            final List<String> left =
                                    known != null && unsure
                                            ? binding.issues().stream()
                                                    .filter(known.issues()::contains)
                                                    .toList()
                                            : binding.issues();
                            final String save = save(offer, result);
                            if (unsure && wrote(saves.queue(), save)) {
                                // The queue wrote this very result, whatever was made of its
                                // issues since: it is never written again over that.
                                write(
                                        session,
                                        savedNow(saves, snapshot, offer, task, binding.issues()));
                                final HandedResults.Answer stands =
                                        new HandedResults.Answer(
                                                HandedResults.SAVED, board, binding.issues());
                                return () -> stands;
                            }
                            final String unowned =
                                    unowned(
                                            board,
                                            binding.of(left),
                                            unsure ? reached(result) : Map.of());
                            if (unowned != null) {
                                final List<String> said = said("issues: " + unowned, binding, left);
                                final Snapshot refused =
                                        HandedResults.with(
                                                snapshot,
                                                offer,
                                                HandedResults.REFUSED,
                                                task,
                                                left,
                                                said,
                                                "");
                                final Draft draft = new Draft(run);
                                for (final String id : left) {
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
                                    saved(
                                            session,
                                            snapshot,
                                            offer,
                                            task,
                                            run.story(),
                                            binding,
                                            left,
                                            result,
                                            board,
                                            judge);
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
     * @param story the story whose run the offer is of
     * @param binding the offer's binding
     * @param asked the issues the save writes, fewer than the offer's once some surely stand
     * @param before the offer's result before the save
     * @param result the result
     * @param board the board it was judged on
     * @param judge judges the result's texts against a board
     * @param stood by each issue asked, how the parts a result writes over stood when the offer's
     *     first result was judged, which every later try and hand-in is held to
     */
    private record ResultFlight(
            CommandQueue.Placed place,
            Mark mark,
            String save,
            String offer,
            String task,
            String story,
            NextStep.Binding binding,
            List<String> asked,
            HandedResults.@Nullable Handed before,
            StageResult result,
            Board board,
            Consumer<Board> judge,
            Map<String, Map<String, String>> stood) {}

    /** The id of a result's save, which the same result of the same offer has each time. */
    private static String save(final String offer, final StageResult result) {
        return UUID.nameUUIDFromBytes(
                        (offer + "/" + result).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    /** Whether the queue surely wrote the whole save. */
    static boolean wrote(final CommandQueue queue, final String save) {
        return !save.isEmpty() && queue.known(save) instanceof CommandQueue.Known.Written;
    }

    /**
     * Reads the issues of a result that may stand at the tracker anew, outside the record's lock,
     * since the board held does not show a write whose answer was lost; a read that fails leaves
     * the result as it is, to be handed in again.
     *
     * @return what the record kept of the offer when its issues were read, or null when none were
     */
    private HandedResults.@Nullable Handed readAnew(final String task, final String offer) {
        final HandedResults.Handed known = record.latest().results().get(offer);
        if (known == null || !unsure(known) || !known.task().equals(task)) {
            return null;
        }
        if (saves.queue().settling(java.util.Set.copyOf(known.issues()))) {
            // Read or sent now, it would be judged on issues that do not show yet what its last try
            // wrote; nothing is recorded, so it is asked for again.
            throw HandedResults.refused(List.of(HandedResults.IN_FLIGHT));
        }
        readAnew(known.issues());
        return known;
    }

    private void readAnew(final List<String> issues) {
        // An item is read onto the board held, which a refused access dropped.
        store.board();
        try {
            for (final String id : issues) {
                try {
                    store.refreshItem(id);
                } catch (final StoreException.NoSuchIssue gone) {
                    // The judgment under the lock says what that means for the result.
                }
            }
        } catch (final UnsupportedOperationException wholeOnly) {
            store.refresh();
        }
    }

    private static boolean unsure(final HandedResults.@Nullable Handed handed) {
        return handed != null && HandedResults.UNSURE.equals(handed.status());
    }

    /**
     * Whether a save that failed may stand in whole or in part, though nothing of the result itself
     * was refused: the tracker gave no answer, or a limit, a change or a lost access cut the save
     * short.
     */
    private static boolean mayStand(final StoreException failed) {
        if (failed instanceof StoreException.PartlySaved) {
            return failed.getCause() instanceof StoreException.Unreachable
                    || failed.getCause() instanceof StoreException.Changed
                    || failed.getCause() instanceof StoreException.NoForgeAccess;
        }
        return failed instanceof StoreException.Unreachable
                && !(failed instanceof StoreException.RateLimited);
    }

    private static StageResult stageResult(
            final NextStep.Binding binding,
            final StageResult.Kind kind,
            final HandedResults.HandIn handIn) {
        return HandedResults.result(
                kind,
                binding.state(),
                binding.rule().done(),
                // A readiness check's rule names its one from state, checked by WorkRules.
                binding.rule().from().getFirst(),
                java.util.Objects.requireNonNull(handIn.result()));
    }

    /** The state the result moves each of its issues to. */
    private static Map<String, String> reached(final StageResult result) {
        final Map<String, String> states = new java.util.HashMap<>();
        result.issues().forEach(issue -> states.put(issue.id(), issue.to()));
        result.verdicts().forEach(verdict -> states.put(verdict.id(), verdict.to()));
        return states;
    }

    /**
     * Marks a checked result pending in one short step of the record, so no stop between saves it
     * twice and a close waits for it; its save is written by {@link #land(ResultFlight)}.
     */
    ResultFlight saved(
            final Session session,
            final Snapshot snapshot,
            final String offer,
            final String task,
            final String story,
            final NextStep.Binding binding,
            final List<String> asked,
            final StageResult result,
            final Board board,
            final Consumer<Board> judge) {
        final String save = save(offer, result);
        final HandedResults.@Nullable Handed before = snapshot.results().get(offer);
        final Map<String, Map<String, String>> stood = new java.util.LinkedHashMap<>();
        for (final String id : asked) {
            final Map<String, String> first = before == null ? null : before.stood().get(id);
            final Map<String, String> parts =
                    first != null ? first : board.issue(id).map(store::stood).orElse(Map.of());
            if (!parts.isEmpty()) {
                stood.put(id, parts);
            }
        }
        session.preflight(HandedResults.pending(snapshot, offer, task, asked, save, stood));
        final CommandQueue.Placed place =
                saves.place(group(save, result, stood, asked, board, binding.state()));
        final Mark mark =
                RunSaves.markedIn(
                        place,
                        () ->
                                record.mark(
                                        save,
                                        now ->
                                                HandedResults.pending(
                                                        now, offer, task, asked, save, stood)));
        return new ResultFlight(
                place, mark, save, offer, task, story, binding, asked, before, result, board, judge,
                stood);
    }

    /**
     * Writes a marked result through the queue, holding no lock of the record, and settles it. One
     * refused as changed is judged on its issues read anew and what of it does not stand yet is
     * sent again, at most {@value #MOST_AGAIN} times; the person is asked only when its issues can
     * no longer take it.
     */
    HandedResults.Answer land(final ResultFlight flight) {
        try {
            return sent(flight);
        } finally {
            // A result that is not sent after all gives up the place it has had since its mark.
            flight.place().close();
        }
    }

    private HandedResults.Answer sent(final ResultFlight flight) {
        final List<String> left = new java.util.ArrayList<>(flight.asked());
        Board board = flight.board();
        for (int again = 0; ; again++) {
            final CommandGroup group;
            try {
                group =
                        group(
                                flight.save(),
                                flight.result(),
                                flight.stood(),
                                left,
                                board,
                                flight.binding().state());
            } catch (final RuntimeException | Error notBuilt) {
                // Nothing of it was sent, so it is refused; only an earlier try may still stand.
                throw ended(flight, notBuilt, left, unsure(flight.before()));
            }
            final CommandOutcome outcome;
            try {
                if (again > 0 || flight.before() != null) {
                    // What an earlier try left there is sent again by this one, never beside it.
                    saves.queue().forget(flight.save());
                }
                outcome = saves.queue().submit(group);
            } catch (final StoreException | WorkRefusal | Error refused) {
                throw ended(flight, refused, left, false);
            } catch (final RuntimeException untold) {
                // The queue's own refusal, as of a group it still has: what became of it is unsure.
                throw ended(flight, untold, left, true);
            }
            switch (outcome) {
                case CommandOutcome.Done done -> {
                    final List<String> issues = flight.binding().issues();
                    settleResult(
                            flight,
                            now -> savedNow(saves, now, flight.offer(), flight.task(), issues));
                    final Board after = done.board();
                    return new HandedResults.Answer(
                            HandedResults.SAVED, after == null ? store.board() : after, issues);
                }
                case CommandOutcome.Held held -> {
                    written(held.done(), left);
                    throw ended(
                            flight,
                            held.mayHaveWritten()
                                    ? SaveOutcomes.heldInPart(held)
                                    : new StoreException.Busy(""),
                            left,
                            held.mayHaveWritten());
                }
                case CommandOutcome.Refused refused -> {
                    written(refused.done(), left);
                    final Throwable cause = refused.cause();
                    if (!(cause instanceof StoreException.Changed)) {
                        throw ended(flight, cause, left, false);
                    }
                    board = judgedAnew(flight, left, cause, again >= MOST_AGAIN);
                }
            }
        }
    }

    /** Takes the issues whose commands stand from those left. */
    private static void written(final List<Command> done, final List<String> left) {
        done.forEach(command -> left.remove(((Command.SaveResult) command).issue()));
    }

    /**
     * The commands of a result's issues, each on the version the board shows of its issue and none
     * needing another, so one that is held keeps none of the others from its save.
     *
     * @param state the working state the stage completes, whose rule moves each issue on
     */
    private CommandGroup group(
            final String save,
            final StageResult result,
            final Map<String, Map<String, String>> stood,
            final List<String> issues,
            final Board board,
            final String state) {
        final Basis all = Basis.of(board);
        final List<Command> commands = new java.util.ArrayList<>();
        for (final String id : issues) {
            final Version version = all.of(id);
            commands.add(
                    new Command.SaveResult(
                            save + "/" + commands.size(),
                            id,
                            result.only(id),
                            null,
                            version == null ? Basis.none() : new Basis(Map.of(id, version)),
                            Recheck.none(),
                            stood.getOrDefault(id, Map.of())));
        }
        final Map<String, List<String>> alone = new java.util.HashMap<>();
        commands.forEach(command -> alone.put(command.id(), List.of()));
        final Map<String, String> rules = new java.util.HashMap<>();
        issues.forEach(id -> rules.put(id, state));
        return new CommandGroup(save, commands, true).needing(alone).under(rules);
    }

    /**
     * Judges a result refused as changed on its issues read anew. One in which a person wrote what
     * the result would write over is refused naming it, once nothing else is left to be sent.
     *
     * @param left the issues not written yet
     * @param changed the refusal
     * @param last whether the result is not sent again
     * @return the board it was judged on, to be sent on
     */
    private Board judgedAnew(
            final ResultFlight flight,
            final List<String> left,
            final Throwable changed,
            final boolean last) {
        final Board board;
        try {
            readAnew(left);
            final Board read = store.board();
            final Run run = run(record.latest(), flight.offer());
            board = run == null ? read : NoStoryRuns.with(read, run);
        } catch (final RuntimeException unread) {
            changed.addSuppressed(unread);
            throw ended(flight, changed, left, false);
        }
        try {
            flight.judge().accept(board);
        } catch (final RuntimeException texts) {
            // Refused for its texts, which records nothing: it may be sent again repaired.
            throw later(flight, texts, left);
        }
        // One of several may have moved its issue though the queue names another as changed. What
        // stands is settled, whatever was made of it since.
        final String unowned =
                unowned(
                        board,
                        flight.binding().of(left),
                        flight.before() != null && !HandedResults.putOff(flight.before())
                                        || flight.result().ids().size() > 1
                                ? reached(flight.result())
                                : Map.of());
        if (unowned == null) {
            final Map<String, List<String>> theirs = theirs(flight, left, board);
            if (!theirs.isEmpty() && (last || theirs.size() == left.size())) {
                final List<String> issues = flight.binding().issues();
                throw settledAfter(
                        flight,
                        HandedResults.refused(said(changed(theirs), issues, left)),
                        now ->
                                changedSince(
                                        saves,
                                        now,
                                        flight.offer(),
                                        flight.task(),
                                        issues,
                                        left,
                                        theirs));
            }
            if (last) {
                throw ended(flight, changed, left, false);
            }
            return board;
        }
        final List<String> said = said("issues: " + unowned, flight.binding(), left);
        throw settledAfter(
                flight, HandedResults.refused(said), now -> refused(now, flight, left, said));
    }

    /** The parts a person wrote since the result was judged, by the issue left they stand in. */
    private Map<String, List<String>> theirs(
            final ResultFlight flight, final List<String> left, final Board board) {
        final Map<String, List<String>> theirs = new java.util.LinkedHashMap<>();
        for (final String id : left) {
            final List<String> taken =
                    board.issue(id)
                            .map(
                                    issue ->
                                            store.taken(
                                                    issue,
                                                    flight.result().only(id),
                                                    flight.stood().getOrDefault(id, Map.of())))
                            .orElse(List.of());
            if (!taken.isEmpty()) {
                theirs.put(id, taken);
            }
        }
        return theirs;
    }

    /** The fault naming what changed in each issue, as many issues as leave it within its bound. */
    private static String changed(final Map<String, List<String>> parts) {
        final List<String> each = new java.util.ArrayList<>();
        parts.forEach(
                (id, named) ->
                        each.add(
                                id
                                        + ": "
                                        + (named.isEmpty()
                                                ? "it"
                                                : "its " + String.join(", ", named))
                                        + " was changed since the result was judged"));
        return HandedResults.bound("issues: " + String.join("; ", each));
    }

    /**
     * The result recorded as refused since a person changed issues left, which is the offer's
     * outcome, so the same result is never sent over their words later. Once the task ended, or a
     * part of the result stands, the person is asked.
     *
     * @param issues the offer's issues
     * @param left those that do not surely stand
     * @param parts by each issue changed, the parts; none when they are not known
     */
    static Snapshot changedSince(
            final RunSaves saves,
            final Snapshot now,
            final String offer,
            final String task,
            final List<String> issues,
            final List<String> left,
            final Map<String, List<String>> parts) {
        final List<String> said = said(changed(parts), issues, left);
        if (!atWork(now, offer) || left.size() < issues.size()) {
            return refused(saves, now, offer, task, issues, left, said);
        }
        return waitEnded(
                saves,
                HandedResults.with(now, offer, HandedResults.REFUSED, task, left, said, ""),
                offer,
                issues,
                "its result was refused: " + said.getFirst());
    }

    /** A refusal's faults: what was refused, then the issues whose part is saved and stands. */
    private static List<String> said(
            final String refused, final NextStep.Binding binding, final List<String> left) {
        return said(refused, binding.issues(), left);
    }

    private static List<String> said(
            final String refused, final List<String> issues, final List<String> left) {
        final List<String> stand = standing(issues, left);
        return stand.isEmpty()
                ? List.of(refused)
                : List.of(
                        refused,
                        "issues: "
                                + names(stand)
                                + (stand.size() == 1
                                        ? " is saved and stands."
                                        : " are saved and stand."));
    }

    /** The issues named in a fault, as many as leave it within its bound. */
    private static String names(final List<String> issues) {
        final StringBuilder names = new StringBuilder(issues.getFirst());
        int named = 1;
        while (named < issues.size()
                && names.length() + issues.get(named).length() <= HandedResults.MOST_LINE / 2) {
            names.append(", ").append(issues.get(named++));
        }
        return named == issues.size()
                ? names.toString()
                : names + " and " + (issues.size() - named) + " more";
    }

    private static List<String> standing(final NextStep.Binding binding, final List<String> left) {
        return standing(binding.issues(), left);
    }

    private static List<String> standing(final List<String> issues, final List<String> left) {
        return issues.stream().filter(id -> !left.contains(id)).toList();
    }

    /**
     * The result recorded as refused for the issues left alone, which ask the person; those that
     * stand ask nothing for it.
     */
    private Snapshot refused(
            final Snapshot now,
            final ResultFlight flight,
            final List<String> left,
            final List<String> said) {
        return refused(
                saves, now, flight.offer(), flight.task(), flight.binding().issues(), left, said);
    }

    private static Snapshot refused(
            final RunSaves saves,
            final Snapshot now,
            final String offer,
            final String task,
            final List<String> issues,
            final List<String> left,
            final List<String> said) {
        final boolean ended = !atWork(now, offer);
        return progressed(
                saves,
                HandedResults.with(
                        now, offer, HandedResults.REFUSED, task, List.copyOf(left), said, ""),
                offer,
                draft -> {
                    unavailable(draft, left, "its result was refused: " + said.getFirst());
                    asksNothing(draft, standing(issues, left), ended);
                });
    }

    /** The issues an offer of the run is bound to. */
    static List<String> bound(final Run run, final String offer) {
        return run.offers().stream()
                .filter(o -> o.id().equals(offer))
                .findFirst()
                .orElseThrow()
                .binding()
                .issues();
    }

    static @Nullable Run run(final Snapshot snapshot, final String offer) {
        return snapshot.runs().values().stream()
                .filter(r -> r.offers().stream().anyMatch(o -> o.id().equals(offer)))
                .findFirst()
                .orElse(null);
    }

    /** Settles a failed save and gives up what the queue keeps of it, since the record has it. */
    private RuntimeException settledAfter(
            final ResultFlight flight,
            final Throwable failure,
            final java.util.function.UnaryOperator<Snapshot> outcome) {
        final RuntimeException told =
                RunSaves.settledAfter(failure, () -> settleResult(flight, outcome));
        try {
            saves.queue().forget(flight.save());
        } catch (final RuntimeException kept) {
            // It stays held there, and the next hand-in of the result gives it up.
            told.addSuppressed(kept);
        }
        return told;
    }

    /**
     * Settles a result that was not written whole by what its failure says: handed in again after a
     * refusal of the moment, or when it may stand, and refused for good otherwise.
     *
     * @param failure what ended it
     * @param left the issues not written, fewer than the result's once some of it stands
     * @param untold whether the queue did not tell what became of it
     * @return the failure to throw
     */
    private RuntimeException ended(
            final ResultFlight flight,
            final Throwable failure,
            final List<String> left,
            final boolean untold) {
        final String offer = flight.offer();
        final boolean stands = left.size() < flight.result().ids().size();
        final Throwable failed =
                stands
                                && failure instanceof StoreException refused
                                && StoreException.refusedBeforeWriting(refused)
                        ? cutShort(refused)
                        : failure;
        if (failed instanceof StoreException.NoForgeAccess) {
            // Nothing was written; kept as waiting, so the task's end loses no result handed in
            // again once the owner account handed a token on. A try before that may stand stays so.
            return settledAfter(
                    flight,
                    failed,
                    now ->
                            asking(
                                    recorded(
                                            now,
                                            flight,
                                            unsure(flight.before())
                                                    ? HandedResults.UNSURE
                                                    : HandedResults.WAITING,
                                            left,
                                            List.of()),
                                    offer,
                                    left,
                                    WorkRun.RESULT_WAITS));
        }
        if (untold
                || failed instanceof StoreException unanswered && mayStand(unanswered)
                || stands && ofTheMoment(failure)) {
            final boolean access = failed.getCause() instanceof StoreException.NoForgeAccess;
            return settledAfter(
                    flight,
                    failed,
                    now -> {
                        if (access) {
                            return asking(
                                    recorded(now, flight, HandedResults.UNSURE, left, List.of()),
                                    offer,
                                    left,
                                    WorkRun.RESULT_WAITS);
                        }
                        return again(now, flight, left, HandedResults.UNTOLD);
                    });
        }
        if (ofTheMoment(failed)) {
            return later(flight, failed, left);
        }
        final List<String> said =
                said(
                        "result: The store did not save the result"
                                + (stands ? " of " + names(left) : "")
                                + ": "
                                + HandedResults.bound(
                                        failure.getMessage() == null
                                                ? failure.getClass().getSimpleName()
                                                : failure.getMessage()),
                        flight.binding(),
                        left);
        // An Error is thrown on as it is, after its result is recorded as refused.
        return settledAfter(
                flight,
                failed instanceof Error ? failed : HandedResults.refused(said),
                now -> {
                    final String why = "its result was refused: " + said.getFirst();
                    // Once a part stands no hand-in makes the rest again, so the person is asked.
                    return atWork(now, offer) && !stands
                            ? waitEnded(
                                    saves,
                                    recorded(now, flight, HandedResults.REFUSED, left, said),
                                    offer,
                                    flight.binding().issues(),
                                    why)
                            : refused(now, flight, left, said);
                });
    }

    /**
     * Settles a result refused before anything more of it was written, to be taken again later: as
     * it was before, or as one that may stand once a part of it does.
     */
    private RuntimeException later(
            final ResultFlight flight, final Throwable failed, final List<String> left) {
        final boolean stands = left.size() < flight.result().ids().size();
        return settledAfter(
                flight,
                failed,
                now ->
                        !stands && atWork(now, flight.offer())
                                ? putOff(now, flight)
                                : again(
                                        now,
                                        flight,
                                        left,
                                        "its task ended before its result could be saved"));
    }

    /** The result as it was before, with how its parts stood at the offer's first judging. */
    private static Snapshot putOff(final Snapshot now, final ResultFlight flight) {
        final HandedResults.Handed before = flight.before();
        if (before != null) {
            return HandedResults.kept(now, flight.offer(), before.withStood(flight.stood()));
        }
        return flight.stood().isEmpty()
                ? HandedResults.kept(now, flight.offer(), null)
                : HandedResults.waits(
                        now,
                        flight.offer(),
                        HandedResults.PUT_OFF,
                        flight.task(),
                        flight.asked(),
                        flight.stood());
    }

    /**
     * Whether a failure says nothing of the result itself: the store or the queue refused it before
     * writing anything, or the store saves none.
     */
    private static boolean ofTheMoment(final Throwable failed) {
        return failed instanceof StoreException.Busy
                || failed instanceof StoreException.StaleRevision
                || failed instanceof StoreException.RateLimited
                || failed instanceof StoreException.Changed
                || failed instanceof UnsupportedOperationException
                || failed instanceof WorkRefusal;
    }

    /** A refusal of one issue's part while another's stands, told as a result saved in part. */
    private static StoreException cutShort(final StoreException why) {
        final StoreException.PartlySaved saved =
                new StoreException.PartlySaved(
                        "", List.of(), "a part of the result is written: " + why.getMessage());
        saved.initCause(why);
        return saved;
    }

    private static Snapshot recorded(
            final Snapshot now,
            final ResultFlight flight,
            final String status,
            final List<String> issues,
            final List<String> faults) {
        return HandedResults.REFUSED.equals(status)
                ? HandedResults.with(now, flight.offer(), status, flight.task(), issues, faults, "")
                : HandedResults.waits(
                        now, flight.offer(), status, flight.task(), issues, flight.stood());
    }

    /**
     * The result to be handed in again, as one that may stand: by its task while that is at work;
     * once it ended nobody does on their own, so the issues ask the person.
     *
     * @param left the issues that do not surely stand, which alone are handed in again
     */
    private Snapshot again(
            final Snapshot now,
            final ResultFlight flight,
            final List<String> left,
            final String why) {
        final List<String> issues = List.copyOf(left);
        final Snapshot unsure = recorded(now, flight, HandedResults.UNSURE, issues, List.of());
        final boolean ended = !atWork(now, flight.offer());
        return progressed(
                saves,
                unsure,
                flight.offer(),
                draft -> {
                    if (ended) {
                        unavailable(draft, issues, why);
                    }
                    asksNothing(draft, standing(flight.binding(), issues), ended);
                });
    }

    /** Has the issues ask the person for the reason, but those that ask for another already. */
    static void unavailable(final Draft draft, final List<String> issues, final String why) {
        for (final String id : issues) {
            final NextStep.Progress p = draft.progress.get(id);
            if (p != null && (!p.needsYou() || p.reason().equals(WorkRun.RESULT_WAITS))) {
                draft.unavailable(id, p, why);
            }
        }
    }

    /** Whether the offer's task is still at work, so it hands its result in again itself. */
    static boolean atWork(final Snapshot snapshot, final String offer) {
        return snapshot.runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .anyMatch(o -> o.id().equals(offer) && o.status().equals("STARTED"));
    }

    /** The result recorded as saved, its issues asking nothing for it any more. */
    static Snapshot savedNow(
            final RunSaves saves,
            final Snapshot now,
            final String offer,
            final String task,
            final List<String> issues) {
        // Once the task ended, nothing else of the offer asks for a next step but its result.
        final boolean ended = !atWork(now, offer);
        return progressed(
                saves,
                HandedResults.with(now, offer, HandedResults.SAVED, task, issues, List.of(), ""),
                offer,
                draft -> asksNothing(draft, issues, ended));
    }

    /**
     * Has the issues ask nothing for a result that is saved.
     *
     * @param ended whether the offer's task ended, so a next step missing was the result's alone
     */
    static void asksNothing(final Draft draft, final List<String> issues, final boolean ended) {
        for (final String id : issues) {
            draft.progress.computeIfPresent(
                    id,
                    (key, p) ->
                            p.reason().equals(WorkRun.RESULT_WAITS)
                                            || ended && p.reason().equals("NEXT_STEP_UNAVAILABLE")
                                    ? new NextStep.Progress(
                                            p.rounds(), p.findings(), false, "NONE", p.answer())
                                    : p);
        }
    }

    /** The issues of the story that ask nobody yet, asking the person under the reason. */
    private Snapshot asking(
            final Snapshot snapshot,
            final String offer,
            final List<String> issues,
            final String reason) {
        return progressed(
                saves,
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

    /**
     * The issues that wait for their result's save, asking the person under the reason that holds
     * once the result is refused or missing: its next step is not available.
     */
    private static Snapshot waitEnded(
            final RunSaves saves,
            final Snapshot snapshot,
            final String offer,
            final List<String> issues,
            final String why) {
        return progressed(
                saves,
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

    /** The record with a change of what the offer's issues ask. */
    static Snapshot progressed(
            final RunSaves saves,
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
                                + " was not recorded, so the next open settles it: "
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
                    // planner left is settled at the next open.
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
     *
     * @param reached the state a try before may have moved each issue to, empty when none may have
     */
    private static @Nullable String unowned(
            final Board board, final NextStep.Binding binding, final Map<String, String> reached) {
        java.util.Optional<String> held =
                NextStep.heldStory(board, binding.story(), binding.issues());
        for (final String id : binding.issues()) {
            held = held.or(() -> board.holdsEdit(id));
        }
        if (held.isPresent()) {
            return held.get();
        }
        if (!NextStep.keeps(board, binding)) {
            return "The issues are no longer in repository "
                    + binding.repository()
                    + ", or story "
                    + binding.story()
                    + " of their run is gone.";
        }
        for (final String id : binding.issues()) {
            final Issue issue = board.issue(id).orElseThrow();
            if (!issue.state().equals(binding.state()) && !issue.state().equals(reached.get(id))) {
                return id + " no longer stands in " + binding.state() + ".";
            }
            if (issue.worker() == Worker.MANUAL) {
                return id + " is now worked by a person.";
            }
        }
        return null;
    }
}
