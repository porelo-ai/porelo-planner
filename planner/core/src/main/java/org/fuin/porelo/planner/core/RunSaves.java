package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun.Mark;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.MoveSaved;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StoppedRun;
import org.fuin.porelo.planner.core.work.StoppedTask;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The saves of the run and the flows that write them: the record read for a writer, the run's
 * settling, and the choices, results, moves and corrections that save through it.
 */
final class RunSaves {

    private final PlanningStore store;
    private final Record record;
    private final Clock clock;
    private final java.util.function.Consumer<String> told;
    private final CommandQueue queue;
    private final RunParts parts;

    RunSaves(
            final RunParts parts,
            final PlanningStore store,
            final Record record,
            final Clock clock,
            final java.util.function.Consumer<String> told,
            final CommandQueue queue) {
        this.parts = parts;
        this.store = store;
        this.record = record;
        this.clock = clock;
        this.told = told;
        this.queue = queue;
    }

    /** The queue the run's commands are written through. */
    CommandQueue queue() {
        return queue;
    }

    /**
     * Saves a task's start or end against the versions of the items its judgment read on the board,
     * so only a change of one of them refuses it; a refusal before writing keeps the event with the
     * refusal under Needs you.
     */
    Planned saved(
            final Session session,
            final Snapshot before,
            final ReportIntake.Judged judged,
            final Board board) {
        return save(
                session,
                false,
                before,
                judged.recorded(),
                judged.draft(),
                judged.writes(),
                judged.offer(),
                board,
                null,
                Basis.of(board),
                RunReads.recheck(board, judged.draft().story));
    }

    /** The binding without the issues given, which its end leaves where they stand. */
    static NextStep.Binding without(final NextStep.Binding binding, final Set<String> left) {
        if (left.isEmpty()) {
            return binding;
        }
        return new NextStep.Binding(
                binding.story(),
                binding.repository(),
                binding.issues().stream().filter(id -> !left.contains(id)).toList(),
                binding.lead(),
                binding.state(),
                binding.mode(),
                binding.rule());
    }

    /** Whether any run offers or works the issue. */
    static boolean offered(final Snapshot snapshot, final String id) {
        return snapshot.runs().values().stream()
                .flatMap(r -> r.offers().stream())
                .anyMatch(
                        o ->
                                (o.status().equals("OFFERED") || o.status().equals("STARTED"))
                                        && o.binding().issues().contains(id));
    }

    /** Writes the run as the draft holds it, under the lock, with no store write. */
    static @Nullable Flight written(
            final Session session, final Snapshot snapshot, final Draft draft) {
        final Snapshot next = replace(snapshot, draft.freeze());
        session.preflight(next);
        session.write(next);
        return null;
    }

    /** Whether an offer's task hands back its result instead of pushing its work. */
    static boolean staged(final NextStep.Binding binding) {
        return binding.role().handsBackResult();
    }

    /**
     * Records where a build's work landed and offers its readers exactly then; refused as a
     * conflict for an unknown offer, one that did not end done, or one that already landed, so a
     * resend offers no second reader.
     */
    Answer landed(final String task, final Report report) {
        @Nullable String waited = null;
        while (true) {
            final ReportIntake.Step step =
                    record.locked(session -> parts.places.landedStep(session, task, report));
            if (step instanceof ReportIntake.Answered answered) {
                return answered.answer();
            }
            final ReportIntake.Waiting wait = (ReportIntake.Waiting) step;
            parts.intake.waitFor(wait.story(), wait.id(), waited);
            waited = wait.id();
        }
    }

    /**
     * Reads the run as last written, without waiting for a save in flight and without inferring
     * anything from a working state when its record was lost.
     */
    @Nullable Run work(final String story) {
        Ids.story(story);
        return record.latest().runs().get(story);
    }

    /**
     * Repairs the record once, as a project opens: a run a save left pending, which only a save
     * that died midway leaves, is halted, and readers of an older record are named their builds. A
     * result left pending is refused as not ended. Neither readers nor writers repair, since a run
     * pending while they read is a save's own in flight.
     */
    void repair() {
        record.locked(
                session -> {
                    repaired(session);
                    return read(session);
                });
    }

    /**
     * Halts each run a save left pending and refuses each result whose save did not end: at open no
     * save of this planner is in flight, so every mark is one a stopped planner left.
     */
    private static void repaired(final Session session) {
        final Snapshot read = session.read();
        final Map<String, Run> runs = new LinkedHashMap<>(read.runs());
        for (final Run run : read.runs().values()) {
            if (run.pending() != null) {
                final Draft draft = new Draft(run);
                draft.pending = null;
                draft.halted = true;
                draft.voidOffers();
                draft.progress.replaceAll((id, p) -> p.attention("SAVE_REFUSED"));
                runs.put(run.story(), draft.freeze());
            }
        }
        Snapshot snapshot = read.withRuns(read.generation(), runs);
        for (final Map.Entry<String, HandedResults.Handed> result : read.results().entrySet()) {
            final HandedResults.Handed known = result.getValue();
            if (HandedResults.PENDING.equals(known.status())) {
                snapshot =
                        HandedResults.with(
                                snapshot,
                                result.getKey(),
                                HandedResults.REFUSED,
                                known.task(),
                                known.issues(),
                                List.of(HandedResults.NOT_ENDED),
                                "");
            }
        }
        if (!snapshot.equals(read)) {
            session.write(
                    snapshot.withGeneration(
                            Math.max(snapshot.generation(), read.generation() + 1)));
        }
    }

    /**
     * Reads the board and the last written work generation without waiting for an ongoing save; the
     * two may come from either side of a save, so nothing written may be decided on them.
     */
    <T> T view(final java.util.function.BiFunction<Board, Snapshot, T> answer) {
        final Snapshot snapshot = record.latest();
        return answer.apply(store.board(), snapshot);
    }

    /** Reads the last complete written generation for board decoration, without waiting. */
    Snapshot snapshot() {
        return record.latest();
    }

    /** Returns recorded active task names, never names inferred from board states. */
    List<String> active(final String story) {
        return running(record.latest(), Set.of()).tasks(story);
    }

    /** Records cancellation without clearing activity until the window reports a terminal event. */
    @Nullable Run stop(final String story) {
        return stop(story, null);
    }

    /**
     * Records cancellation of the run named without clearing activity until the window reports a
     * terminal event.
     *
     * @param story the story
     * @param named the run the person saw, or null to stop whichever stands
     * @return the run, or null when none is recorded
     * @throws WorkRefusal {@code RunChanged} when the run named is not the one standing
     */
    @Nullable Run stop(final String story, final @Nullable String named) {
        Ids.story(story);
        return record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            final Run run = snapshot.runs().get(story);
                            if (named != null && (run == null || !run.id().equals(named))) {
                                throw WorkRefusal.runChanged(
                                        story, "The run named is not the one standing.");
                            }
                            // A running story left off the board must still be stoppable.
                            if (run == null) {
                                WorkProposal.story(store.board(), story);
                            }
                            if (run == null || run.stopped()) {
                                return java.util.Optional.ofNullable(run);
                            }
                            final Draft draft = new Draft(run);
                            draft.stopped = true;
                            draft.voidOffers();
                            draft.progress.replaceAll((id, p) -> p.attention("STOPPED"));
                            final Run stopped = draft.freeze();
                            session.write(replace(snapshot, stopped));
                            return java.util.Optional.of(stopped);
                        })
                .orElse(null);
    }

    /**
     * Records one reading choice before its offers can leave the record lock.
     *
     * @param story the story
     * @param issueId the issue whose reading stopped
     * @param round the round the person saw
     * @param choice the choice
     * @param comment the person's words
     * @param seen the versions the person saw: of the issue, and of every item the choice saves
     * @param rework the settings a rework runs with, null for the Reworking rule's first mode and
     *     model; only a rework takes them
     * @return the run and the offers that follow
     */
    Answer choose(
            final String story,
            final String issueId,
            final int round,
            final ReadingCycle.Choice choice,
            final String comment,
            final Basis seen,
            final NextStep.@Nullable Settings rework) {
        Ids.story(story);
        Ids.issue(issueId);
        WorkInputs.checkedWords(comment);
        if (rework != null && choice != ReadingCycle.Choice.REWORK) {
            throw WorkRefusal.invalidSettings();
        }
        final Chosen chosen =
                record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            RunGuards.refuseInFlight(
                                    snapshot, Set.of(issueId), Set.of(story), null);
                            final Board board = store.board();
                            final Story found = WorkProposal.story(board, story);
                            WorkRefusal.unlessFree(board, story, found.state(), "");
                            WorkRefusal.unlessFree(board, issueId, "", "");
                            final Issue issue =
                                    board.issue(issueId)
                                            .orElseThrow(
                                                    () -> new StoreException.NoSuchIssue(issueId));
                            if (issue.worker() == Worker.MANUAL) {
                                throw WorkRefusal.notAllowed(
                                        issue.state(),
                                        issue.state(),
                                        "A person works "
                                                + issueId
                                                + ", so no agent's reading or rework starts on"
                                                + " it.");
                            }
                            final Run run = snapshot.runs().get(story);
                            final NextStep.Progress previous =
                                    run == null ? null : run.issues().get(issueId);
                            if (run == null
                                    || run.stopped()
                                    || run.halted()
                                    || previous == null
                                    || !previous.rounds().stopped()
                                    || !(found.issues().contains(issueId)
                                            || issue.parent() != null
                                                    && found.issues().contains(issue.parent()))) {
                                throw WorkRefusal.readingNotStopped(issueId);
                            }
                            Edits.unchanged(board, seen, Set.of(issueId));
                            final ReadingCycle.Counted counted;
                            try {
                                counted =
                                        ReadingCycle.choose(
                                                previous.rounds(),
                                                round,
                                                choice,
                                                comment,
                                                previous.findings(),
                                                previous.unreadable());
                            } catch (final ReadingCycle.Refused refused) {
                                if ("ReadingRoundChanged".equals(refused.getMessage())) {
                                    throw WorkRefusal.readingRoundChanged(
                                            issueId, previous.rounds().rounds());
                                }
                                if ("ReadingNotStopped".equals(refused.getMessage())) {
                                    throw WorkRefusal.readingNotStopped(issueId);
                                }
                                if ("ReworkNeedsFindings".equals(refused.getMessage())) {
                                    throw WorkRefusal.reworkNeedsFindings(issueId);
                                }
                                throw WorkRefusal.invalidSettings();
                            }
                            final Offer reading =
                                    run.offers().stream()
                                            .filter(
                                                    o ->
                                                            ReportIntake.landedReader(o)
                                                                    && o.binding()
                                                                            .issues()
                                                                            .equals(
                                                                                    List.of(
                                                                                            issueId)))
                                            .reduce((left, right) -> right)
                                            .orElseThrow(
                                                    () -> WorkRefusal.readingNotStopped(issueId));
                            if (!NextStep.owns(board, reading.binding())
                                    || !issue.state().equals(reading.binding().state())) {
                                throw WorkRefusal.readingNotStopped(issueId);
                            }
                            final NextStep.Settings settings =
                                    counted.next() == ReadingCycle.Next.REWORK
                                            ? reworkSettings(
                                                    board, reading.binding().rule(), issue, rework)
                                            : null;
                            final Draft draft = new Draft(run);
                            draft.progress.put(
                                    issueId,
                                    new NextStep.Progress(
                                            counted.rounds(),
                                            previous.findings(),
                                            false,
                                            "NONE",
                                            previous.answer()));
                            final List<String> following = new ArrayList<>();
                            Writes writes = RunGuards.NOTHING;
                            final String target =
                                    switch (counted.next()) {
                                        case REVIEW -> reading.binding().rule().done();
                                        case READ -> reading.binding().state();
                                        case REWORK -> reading.binding().rule().blocked();
                                        default -> null;
                                    };
                            if (target == null) {
                                draft.unavailable(
                                        issueId,
                                        draft.progress(issueId),
                                        "the rule "
                                                + reading.binding().state()
                                                + " names no state for the choice "
                                                + choice);
                            } else {
                                try {
                                    if (counted.next() == ReadingCycle.Next.REVIEW) {
                                        if (NextStep.waitsForChildren(board, issue, target)) {
                                            draft.set(
                                                    new Offer(
                                                            reading.id(),
                                                            reading.arguments(),
                                                            reading.binding(),
                                                            reading.status(),
                                                            reading.task(),
                                                            reading.containerId(),
                                                            reading.machine(),
                                                            reading.since(),
                                                            reading.ended(),
                                                            reading.fingerprint(),
                                                            reading.following(),
                                                            List.of(issueId),
                                                            reading.refusal(),
                                                            true,
                                                            comment,
                                                            null));
                                        } else {
                                            writes =
                                                    NextStep.writes(
                                                            board, story, Map.of(issueId, target));
                                        }
                                    } else if (counted.next() == ReadingCycle.Next.REWORK
                                            && NextStep.waitsForChildren(board, issue, target)) {
                                        draft.set(
                                                new Offer(
                                                        reading.id(),
                                                        reading.arguments(),
                                                        reading.binding(),
                                                        reading.status(),
                                                        reading.task(),
                                                        reading.containerId(),
                                                        reading.machine(),
                                                        reading.since(),
                                                        reading.ended(),
                                                        reading.fingerprint(),
                                                        reading.following(),
                                                        List.of(issueId),
                                                        reading.refusal(),
                                                        false,
                                                        comment,
                                                        settings));
                                    } else {
                                        final WorkRule rule =
                                                WorkRules.check(board.workflow(), board.work())
                                                        .rules()
                                                        .get(target);
                                        if (rule == null
                                                || counted.next() != ReadingCycle.Next.READ
                                                        && !rule.from().contains(issue.state())) {
                                            throw WorkRefusal.invalidSettings();
                                        }
                                        final Offer next =
                                                offer(
                                                        NextStep.task(
                                                                board,
                                                                story,
                                                                issue,
                                                                target,
                                                                rule,
                                                                settings,
                                                                run.comment(),
                                                                NextStep.findingText(
                                                                                previous.findings())
                                                                        + (comment.isEmpty()
                                                                                ? ""
                                                                                : "\n" + comment),
                                                                lastBuild(run, issueId)),
                                                        story);
                                        draft.offers.add(next);
                                        following.add(next.id());
                                    }
                                } catch (final WorkRefusal | IllegalArgumentException cannotBuild) {
                                    // Nothing was offered, so the reading still waits for a choice.
                                    draft.unavailable(
                                            issueId,
                                            previous,
                                            "the choice "
                                                    + choice
                                                    + " toward "
                                                    + target
                                                    + " cannot be offered: "
                                                    + NextStep.said(cannotBuild));
                                }
                            }
                            writes = reconcile(board, draft, writes, following);
                            final Set<String> targets = new java.util.TreeSet<>(writes.targets());
                            targets.add(issueId);
                            Edits.unchanged(board, seen, targets);
                            return new Chosen(
                                    save(
                                            session,
                                            snapshot,
                                            draft,
                                            writes,
                                            reading.id(),
                                            board,
                                            issueId,
                                            seen),
                                    following);
                        });
        return answer(landed(chosen.planned()), chosen.following());
    }

    /**
     * A reading choice planned under the record's lock, its save written outside it.
     *
     * @param planned the save
     * @param following the offers that follow
     */
    private record Chosen(Planned planned, List<String> following) {}

    /**
     * Follows a discussion's offer, so the reports of the task started with it are read and its
     * idea saved once Porelo records that task.
     *
     * @param offer the discussion's offer, a canonical lowercase UUID
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the record cannot be written
     */
    void discussed(final String offer) {
        record.locked(
                session -> {
                    ReportTaking.follow(session, offer, clock.instant());
                    return Boolean.TRUE;
                });
    }

    /**
     * Reads and takes the reports of every task the planner started that it still follows: a report
     * of kind {@value TaskReport#IDEA} becomes a story with its issues once per task name and
     * number, an idea its check refuses is taken and said, any other report is left to the window.
     *
     * @param project the project's name
     * @param records Porelo's task records
     * @param reports Porelo's reports
     * @param ideas reads an idea from a report's text
     * @return what was taken, in fixed words
     * @throws TaskRecords.Unanswered when Porelo cannot answer its task records
     */
    ReportTaking.Outcome takeReports(
            final String project,
            final TaskRecords records,
            final TaskReports reports,
            final ReportTaking.IdeaText ideas) {
        return new ReportTaking(store, queue, record, clock).take(project, records, reports, ideas);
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
                            final Snapshot snapshot = read(session);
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
                            final Board board = store.board();
                            judge.accept(board);
                            final List<String> faults =
                                    HandedResults.check(kind, binding.issues(), handIn);
                            if (!faults.isEmpty()) {
                                write(
                                        session,
                                        HandedResults.with(
                                                snapshot,
                                                offer,
                                                HandedResults.REFUSED,
                                                task,
                                                binding.issues(),
                                                faults,
                                                ""));
                                throw HandedResults.refused(faults);
                            }
                            final String missing = handIn.missing();
                            if (missing != null) {
                                write(
                                        session,
                                        HandedResults.with(
                                                snapshot,
                                                offer,
                                                HandedResults.MISSING,
                                                task,
                                                binding.issues(),
                                                List.of(),
                                                missing));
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
                                written(
                                        save(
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
            // A store that saves no result saved nothing, so the window may hand it in again.
            throw settledAfter(
                    notOffered,
                    () ->
                            settleResult(
                                    flight,
                                    now -> HandedResults.kept(now, offer, flight.before())));
        } catch (final StoreException.NoForgeAccess noAccess) {
            // Nothing was written; kept as waiting, so the task's end loses no result handed in
            // again once the owner account handed a token on.
            throw settledAfter(
                    noAccess,
                    () ->
                            settleResult(
                                    flight,
                                    now ->
                                            HandedResults.with(
                                                    now,
                                                    offer,
                                                    HandedResults.WAITING,
                                                    task,
                                                    issues,
                                                    List.of(),
                                                    "")));
        } catch (final StoreException.Busy | StoreException.StaleRevision notStarted) {
            // The store refuses these before it writes anything, so the window tries again later.
            throw settledAfter(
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
            throw settledAfter(
                    failed instanceof Error ? failed : HandedResults.refused(said),
                    () ->
                            settleResult(
                                    flight,
                                    now ->
                                            HandedResults.with(
                                                    now,
                                                    offer,
                                                    HandedResults.REFUSED,
                                                    task,
                                                    issues,
                                                    said,
                                                    "")));
        }
        settleResult(
                flight,
                now ->
                        HandedResults.with(
                                now, offer, HandedResults.SAVED, task, issues, List.of(), ""));
        return new HandedResults.Answer(HandedResults.SAVED, saved, issues);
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
            abandon(flight.mark(), unsettled);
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

    /**
     * Answers what a batch of moves would do, read with the work last written and without waiting
     * for a save in flight, writing nothing; the confirmed save judges it again under the lock.
     *
     * @param moves the moves, in the order sent
     * @return the preview, its targets with the versions the board holds
     * @throws Moves.Refused when the save would refuse the batch itself
     */
    MovePreview preview(final List<Moves.Move> moves) {
        final MovePreview quick = unchanging(moves);
        if (quick != null) {
            return quick;
        }
        final Snapshot snapshot = record.latest();
        return Moves.preview(
                store.board(), moves, RunGuards.owners(snapshot), RunGuards.held(snapshot));
    }

    /** The preview of moves that change nothing, read without the lock, or null for any other. */
    private @Nullable MovePreview unchanging(final List<Moves.Move> moves) {
        return unchanging(store.board(), moves, record.latest());
    }

    /**
     * The preview of a batch whose every item stands in its target already, with no reason to write
     * and no run at work over it, judged on the board held and the last generation written; any
     * other batch, or one these refuse, is answered null and judged under the lock as before.
     */
    private @Nullable MovePreview unchanging(
            final Board board, final List<Moves.Move> moves, final Snapshot snapshot) {
        try {
            final Moves.Runs runs = RunGuards.held(snapshot);
            final MovePreview preview =
                    Moves.preview(board, moves, RunGuards.owners(snapshot), runs);
            return preview.warnings().isEmpty() && Moves.check(board, moves, runs).none()
                    ? preview
                    : null;
        } catch (final RuntimeException e) {
            return null;
        }
    }

    /**
     * Serializes a window move with report ownership checks and the store save itself, and saves
     * only the batch whose preview the person confirmed: computed again under the writer lock,
     * before anything is stopped or written, its digest must be the one sent. A confirmed save
     * stops each run with tasks at work over what moves, which the preview named and the digest
     * covers, and records the stop with the save; an unconfirmed one is refused while such a run
     * stands. Before the digest, the targets the preview finds now are checked against the versions
     * the person saw.
     *
     * @param moves the moves, in the order sent
     * @param basis the versions the person saw, the preview's targets among them
     * @param digest the preview's digest the window sends back
     * @param confirm whether the person confirmed the preview's warnings
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @param unchanged the answer to a batch that changes nothing, given the board it was judged on
     *     and the runs last written; it never reaches the store, since it runs outside the lock
     * @param save the save, given the runs the record holds under the lock
     * @param <T> what the save answers
     * @return what the save answered and the runs it stopped
     * @throws StoreException.BasisIncomplete for a target the basis names no version for
     * @throws StoreException.Changed for a target changed since the person saw it
     * @throws WorkRefusal {@code PreviewChanged} when the preview answers another digest now, or
     *     {@code WorkRunning} while a running work owns what moves and the save is not confirmed
     */
    <T> MoveSaved<T> moves(
            final List<Moves.Move> moves,
            final Basis basis,
            final String digest,
            final boolean confirm,
            final String repository,
            final @Nullable String branch,
            final BiFunction<Board, Moves.Runs, T> unchanged,
            final Function<Moves.Runs, T> save) {
        final Snapshot latest = record.latest();
        final Board kept = store.board();
        final MovePreview quick = unchanging(kept, moves, latest);
        if (quick != null) {
            // Nothing is written, so no other save is waited for; what the person saw still holds.
            Edits.unchanged(kept, basis, quick.targets().keySet());
            if (!MessageDigest.isEqual(
                    quick.digest(repository, branch).getBytes(StandardCharsets.UTF_8),
                    digest.getBytes(StandardCharsets.UTF_8))) {
                throw WorkRefusal.previewChanged();
            }
            return new MoveSaved<>(unchanged.apply(kept, RunGuards.held(latest)), List.of());
        }
        return record.locked(
                session -> {
                    final Snapshot snapshot = read(session);
                    final Board board = store.board();
                    final MovePreview again =
                            Moves.preview(
                                    board,
                                    moves,
                                    RunGuards.owners(snapshot),
                                    RunGuards.held(snapshot));
                    Edits.unchanged(board, basis, again.targets().keySet());
                    final String now = again.digest(repository, branch);
                    if (!MessageDigest.isEqual(
                            now.getBytes(StandardCharsets.UTF_8),
                            digest.getBytes(StandardCharsets.UTF_8))) {
                        throw WorkRefusal.previewChanged();
                    }
                    final Set<String> affected = new HashSet<>(Moves.touched(board, moves));
                    final Set<String> stories = Moves.stories(board, moves);
                    if (!confirm) {
                        RunGuards.refuseOwned(snapshot, affected, stories);
                    }
                    final List<StoppedRun> stopped = new ArrayList<>();
                    final Snapshot stopping = stopOwners(snapshot, affected, stories, stopped);
                    // Judged on the record before this save stops a run, as its preview was.
                    final T saved = save.apply(RunGuards.held(snapshot));
                    final Board after = store.board();
                    affected.removeIf(
                            id ->
                                    RunGuards.manual(board, id)
                                            || !RunGuards.stateChanged(board, after, id));
                    if (stopping != snapshot) {
                        session.write(stopping);
                    }
                    settled(session, stopping, affected);
                    return new MoveSaved<>(saved, stopped);
                });
    }

    /**
     * Runs a batch of issue moves under the record's lock and clears the attention of each issue
     * whose state it changed.
     */
    <T> T moved(final Session session, final BiFunction<MovePreview.Running, Moves.Runs, T> save) {
        final Snapshot snapshot = read(session);
        final Board board = store.board();
        final T saved = save.apply(RunGuards.owners(snapshot), RunGuards.held(snapshot));
        final Board after = store.board();
        final Set<String> moved = new HashSet<>();
        for (final Issue issue : board.issues()) {
            if (!RunGuards.manual(board, issue.id())
                    && RunGuards.stateChanged(board, after, issue.id())) {
                moved.add(issue.id());
            }
        }
        settled(session, snapshot, moved);
        return saved;
    }

    /**
     * Writes an owner account's group through the queue, under the record's lock, and answers the
     * board after it; a refused command's refusal reaches the caller as the store gave it.
     */
    Board written(final CommandGroup group) {
        final @Nullable Board board = writtenBoard(group);
        return board == null ? store.board() : board;
    }

    /** A completed write whose failed read-back stays unknown to callers that publish versions. */
    @Nullable Board writtenBoard(final CommandGroup group) {
        return switch (queue.submit(group)) {
            case CommandOutcome.Done done -> done.board();
            case CommandOutcome.Refused refused -> throw passedOn(refused.cause());
            // Held with a part written, the group stands in part for the owner account; held with
            // nothing written, it is refused before writing.
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten() ? heldInPart(held) : new StoreException.Busy("");
        };
    }

    /**
     * Stops, as the story's Stop does, each run with tasks at work over what a confirmed batch
     * touches, collecting its tasks at work; nothing is written here.
     */
    private static Snapshot stopOwners(
            final Snapshot snapshot,
            final Set<String> issues,
            final Set<String> stories,
            final List<StoppedRun> stopped) {
        // A run is stopped on the record its save settles, never beside that save.
        RunGuards.refuseInFlight(snapshot, issues, stories, null);
        Snapshot next = snapshot;
        for (final Run run : snapshot.runs().values()) {
            final List<StoppedTask> tasks =
                    run.offers().stream()
                            .filter(o -> o.status().equals("STARTED"))
                            .map(
                                    o ->
                                            new StoppedTask(
                                                    String.valueOf(o.task()),
                                                    String.valueOf(o.containerId())))
                            .toList();
            if (tasks.isEmpty() || !RunGuards.owns(run, issues, stories)) {
                continue;
            }
            stopped.add(new StoppedRun(run.story(), run.id(), tasks));
            if (run.stopped()) {
                continue;
            }
            final Draft draft = new Draft(run);
            draft.stopped = true;
            draft.voidOffers();
            draft.progress.replaceAll((id, p) -> p.attention("STOPPED"));
            next = replace(next, draft.freeze());
        }
        return next;
    }

    /**
     * Clears the attention of issues a person moved by hand, since the move is their answer to it
     * and nothing else would ever clear it; a halted run whose issue a person moved is no longer
     * halted, since the refused save it held is moot once the person's own save stands.
     */
    private static void settled(
            final Session session, final Snapshot snapshot, final Set<String> moved) {
        Snapshot next = snapshot;
        for (final Run run : snapshot.runs().values()) {
            if (run.pending() != null) {
                continue;
            }
            final Draft draft = new Draft(run);
            boolean changed = false;
            if (run.halted() && moved.stream().anyMatch(run.issues()::containsKey)) {
                draft.halted = false;
                changed = true;
            }
            for (final String id : moved) {
                final NextStep.Progress p = draft.progress.get(id);
                if (p != null && (p.needsYou() || p.rounds().stopped())) {
                    draft.progress.put(
                            id,
                            new NextStep.Progress(
                                    new ReadingCycle.Rounds(
                                            p.rounds().rounds(), p.rounds().roundsMost(), false),
                                    p.findings(),
                                    false,
                                    "NONE",
                                    p.answer()));
                    changed = true;
                }
            }
            for (final Offer offer : List.copyOf(draft.offers)) {
                if (offer.status().equals("OFFERED")
                        && offer.startRefusal() != null
                        && offer.binding().issues().stream().anyMatch(moved::contains)
                        && offer.binding().issues().stream()
                                .noneMatch(id -> refusalAsks(draft.progress.get(id)))) {
                    // The refusal goes with the ask it raised, so a later refusal of the same
                    // offer is judged afresh and asks the person again.
                    draft.set(withoutStartRefusal(offer));
                    changed = true;
                }
            }
            if (changed) {
                next = replace(next, draft.freeze());
            }
        }
        if (next != snapshot) {
            session.write(next);
        }
    }

    /** Whether an issue asks the person because a Start of its work was refused. */
    private static boolean refusalAsks(final NextStep.@Nullable Progress progress) {
        return progress != null
                && progress.needsYou()
                && (progress.reason().equals(WorkRun.START_REFUSED)
                        || progress.reason().equals(WorkRun.PLACE_CHANGED));
    }

    /** The same offer with no refusal of its Start standing on it. */
    private static Offer withoutStartRefusal(final Offer offer) {
        return new Offer(
                offer.id(),
                offer.arguments(),
                offer.binding(),
                offer.status(),
                offer.task(),
                offer.containerId(),
                offer.machine(),
                offer.since(),
                offer.ended(),
                offer.fingerprint(),
                offer.following(),
                offer.deferred(),
                offer.refusal(),
                offer.reviewAnyway(),
                offer.reworkComment(),
                offer.rework(),
                null);
    }

    /**
     * A save's plan, made under the record's lock: either the run already written, since the save
     * writes nothing to the store, or the run marked pending and its commands still to be written.
     */
    sealed interface Planned permits Written, Flight {}

    /**
     * A run written with nothing for the store.
     *
     * @param run the run as written
     */
    record Written(Run run) implements Planned {}

    /**
     * A run marked pending under its group's id, its commands to be written outside the record's
     * lock and its outcome settled in a step of its own.
     *
     * @param mark the record's mark
     * @param pending the run's pending mark, naming the group
     * @param group the commands
     * @param owner whether the owner account asked for the save, else a task's event did
     * @param before the record before the judgment
     * @param snapshot the record as judged
     * @param draft the run as the save leaves it once written
     * @param eventOffer the offer whose event or choice the save writes, or null for a save no
     *     offer's event or choice asked for, which a refusal changes no offer of
     */
    record Flight(
            Mark mark,
            PendingSave pending,
            CommandGroup group,
            boolean owner,
            Snapshot before,
            Snapshot snapshot,
            Draft draft,
            @Nullable String eventOffer)
            implements Planned {}

    /** The run a plan answers once its writing ended, landing a flight first. */
    Run landed(final Planned planned) {
        return switch (planned) {
            case Written written -> written.run();
            case Flight flight -> land(flight);
        };
    }

    /** The run a plan for no store write answers, which never flies. */
    static Run written(final Planned planned) {
        if (planned instanceof Written written) {
            return written.run();
        }
        throw new IllegalStateException("A save that writes nothing is in flight");
    }

    /**
     * Saves the owner account's writes, or a run's that write nothing, as {@link #save} does,
     * checked by the versions the owner account saw, with no rule read again by the store.
     */
    Planned save(
            final Session session,
            final Snapshot snapshot,
            final Draft draft,
            final Writes writes,
            final String eventOffer,
            final Board base,
            final @Nullable String issue,
            final Basis seen) {
        return save(
                session,
                true,
                snapshot,
                snapshot,
                draft,
                writes,
                eventOffer,
                base,
                issue,
                seen,
                Recheck.none());
    }

    /**
     * Plans a run's save under the record's lock: a save that writes nothing is written at once;
     * any other is marked pending under its command group's id in one short step of the record, and
     * {@link #land} writes its commands outside the lock and settles it. Writes are checked by the
     * versions of their targets, the owner account's as it saw them and a task's as its judgment
     * read them, and by the recheck's rule.
     */
    Planned save(
            final Session session,
            final boolean owner,
            final Snapshot before,
            final Snapshot snapshot,
            final Draft draft,
            final Writes writes,
            final @Nullable String eventOffer,
            final Board base,
            final @Nullable String issue,
            final Basis seen,
            final Recheck recheck) {
        final Run finalRun = draft.freeze();
        final Board planned = issue == null ? base : staged(base, writes.issues());
        try {
            preflight(session, replace(snapshot, finalRun), planned, issue);
        } catch (final WorkRefusal full) {
            if (!full(full)) {
                throw full;
            }
            keepNoNextStep(draft, eventOffer);
            preflight(session, replace(snapshot, draft.freeze()), planned, issue);
        }
        if (writes.none()) {
            final Run saved = draft.freeze();
            session.write(replace(snapshot, saved));
            tell(draft);
            return new Written(saved);
        }
        final CommandGroup group =
                RunCommands.group(
                        UUID.randomUUID().toString(),
                        draft.story,
                        writes.landed(base),
                        seen,
                        recheck,
                        base);
        final PendingSave pending = PendingSave.of(group.id(), writes);
        draft.pending = pending;
        final Run marked = draft.freeze();
        preflight(session, replace(snapshot, marked), planned, issue);
        final Mark mark = record.mark(group.id(), now -> replace(now, marked));
        draft.pending = null;
        return new Flight(mark, pending, group, owner, before, snapshot, draft, eventOffer);
    }

    /** Whether a refusal is the record's being full. */
    private static boolean full(final WorkRefusal refusal) {
        return refusal.name().equals("WorkRecordUnavailable")
                && "The work record is full.".equals(refusal.parameters().get("reason"));
    }

    /** Keeps no next step of the run, so it fits a full record. */
    private static void keepNoNextStep(final Draft draft, final @Nullable String eventOffer) {
        draft.voidOffers();
        draft.compact(eventOffer);
        for (final String id : List.copyOf(draft.progress.keySet())) {
            draft.unavailable(
                    id, draft.progress(id), "the work record is full, so no next step is kept");
        }
    }

    /**
     * Writes a flight's commands, holding no lock of the record, and settles its outcome in a short
     * step: every command written saves the run. A refusal the store gives before writing anything
     * leaves an owner account's run as it stood before the judgment, and keeps a task's event with
     * the refusal under Needs you, for its next identical report to save again, with the offer's
     * result as the record before the judgment holds it. A group the stand-in queue holds unsent is
     * taken as refused before writing; any other failure halts the run, an {@code Error} too. Only
     * this save's mark is settled, on the record as it is then; a failure to settle it is added to
     * the store's refusal, which is thrown on as it is.
     *
     * <p>Three owner account writes still submit under the record's lock, each for a hold it needs
     * there: an idea, since its offer's record and its save stand as one against a resent hand-in,
     * which outside the lock would meet a save not yet ended; a correction, since its check that no
     * save in flight holds its targets stands only while no run save can mark one of them; and a
     * labels correction, since its confirm checked against the labels read anew stands only until a
     * second confirm of it reads them.
     */
    Run land(final Flight flight) {
        final CommandOutcome outcome;
        try {
            outcome = queue.submit(flight.group());
        } catch (final RuntimeException | Error thrown) {
            throw settledAfter(thrown, () -> settle(flight, haltedBy(flight, thrown)));
        }
        switch (outcome) {
            case CommandOutcome.Done done -> {
                final Run saved = flight.draft().freeze();
                settle(flight, saved);
                tell(flight.draft());
                return saved;
            }
            case CommandOutcome.Refused refused -> {
                final Throwable cause = refused.cause();
                // A folded save refused part way, such as with a PartlySaved, names no command
                // written but may have written: it halts.
                if (refused.done().isEmpty()
                        && !refused.mayHaveWritten()
                        && cause instanceof StoreException unwritten) {
                    throw settledAfter(unwritten, () -> settleUnwritten(flight, unwritten));
                }
                throw settledAfter(cause, () -> settle(flight, haltedBy(flight, cause)));
            }
            case CommandOutcome.Held held -> {
                if (held.mayHaveWritten()) {
                    // Written in part, or perhaps, and held for the owner account: the run halts,
                    // as after a save that pushed only part.
                    final StoreException partly = heldInPart(held);
                    throw settledAfter(partly, () -> settle(flight, haltedBy(flight, partly)));
                }
                // Held with nothing written: refused before writing.
                final StoreException unsent = new StoreException.Busy("");
                throw settledAfter(unsent, () -> settleUnwritten(flight, unsent));
            }
        }
    }

    /**
     * A group the queue held after part of it was written, or may have been, as the save that
     * pushed only part.
     *
     * @param held what the queue answered
     * @return the failure, naming why the rest is held
     */
    static StoreException.PartlySaved heldInPart(final CommandOutcome.Held held) {
        return new StoreException.PartlySaved(
                "",
                List.of(),
                held.done().size()
                        + " of the save's commands were written, and the rest may stand or is held"
                        + " for the owner account: "
                        + held.why());
    }

    /**
     * Settles a save after its failure and answers the failure to throw on, as {@link #passedOn}
     * does: a failure to settle is added to it as suppressed, so the log and the caller have both;
     * an {@code Error} in settling is thrown instead, the failure added to it.
     *
     * @param failure what the store's save failed with
     * @param settling the settling of the save's mark
     * @return the failure to throw
     */
    static RuntimeException settledAfter(final Throwable failure, final Runnable settling) {
        try {
            settling.run();
        } catch (final Error broken) {
            if (broken != failure) {
                broken.addSuppressed(failure);
            }
            throw broken;
        } catch (final RuntimeException unsettled) {
            if (unsettled != failure) {
                failure.addSuppressed(unsettled);
            }
        }
        return passedOn(failure);
    }

    /**
     * A queue's refusal as it is thrown on: a runtime exception as it is and an {@code Error}
     * thrown as it is, anything else wrapped, so no cause is lost.
     *
     * @param cause what the store's call threw
     * @return the exception to throw
     */
    static RuntimeException passedOn(final Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause.getMessage(), cause);
    }

    /** Settles a flight nothing of which was written, as decision (b) says. */
    private void settleUnwritten(final Flight flight, final StoreException unwritten) {
        final String story = flight.draft().story;
        if (flight.owner()) {
            // Nothing was written: the owner account looks again, and the run stands as it was
            // before the judgment.
            settle(flight, flight.snapshot().runs().get(story), results -> results);
            return;
        }
        // Nothing was written: the task's event stands with the refusal, under Needs you, and the
        // task's next identical report saves it once more; the offer's result stands as before
        // the judgment, so a result handed in later is taken.
        final String offer =
                Objects.requireNonNull(flight.eventOffer(), "a task's event names its offer");
        final HandedResults.@Nullable Handed result = flight.before().results().get(offer);
        settle(
                flight,
                refusedEvent(
                        flight.snapshot(), flight.draft(), offer, unwritten, flight.group().id()),
                results -> {
                    if (result == null) {
                        results.remove(offer);
                    } else {
                        results.put(offer, result);
                    }
                    return results;
                });
    }

    /** The run halted by a failed save, its issues under Needs you and the refusal on its offer. */
    private static Run haltedBy(final Flight flight, final Throwable refused) {
        final Draft draft = flight.draft();
        draft.pending = null;
        draft.halted = true;
        draft.voidOffers();
        draft.progress.replaceAll((id, p) -> p.attention("SAVE_REFUSED"));
        draft.offers.replaceAll(
                o ->
                        !o.id().equals(flight.eventOffer())
                                ? o
                                : new Offer(
                                        o.id(),
                                        o.arguments(),
                                        o.binding(),
                                        o.status(),
                                        o.task(),
                                        o.containerId(),
                                        o.machine(),
                                        o.since(),
                                        o.ended(),
                                        o.fingerprint(),
                                        List.of(),
                                        List.of(),
                                        refused instanceof StoreException
                                                        || refused
                                                                instanceof
                                                                UnsupportedOperationException
                                                ? SaveFailure.of((RuntimeException) refused)
                                                : null,
                                        o.reviewAnyway(),
                                        o.reworkComment(),
                                        o.rework(),
                                        o.startRefusal()));
        return draft.freeze();
    }

    private void settle(final Flight flight, final @Nullable Run run) {
        settle(flight, run, results -> results);
    }

    /** Ends a mark whose outcome was not recorded; a failure to end it is added to that one. */
    private void abandon(final Mark mark, final Throwable unsettled) {
        try {
            record.abandon(mark);
        } catch (final RuntimeException | Error unended) {
            unsettled.addSuppressed(unended);
        }
    }

    /**
     * Records a flight's outcome for its own run alone, on the record as it stands now, so another
     * save's mark or run is never written back over. A run that no longer fits the record keeps no
     * next step, as a save does on a full record. An outcome that cannot be recorded at all ends
     * the mark with the run left pending, so the repair at the next open halts it as a crash would,
     * and is told in one line.
     */
    private void settle(
            final Flight flight,
            final @Nullable Run run,
            final java.util.function.UnaryOperator<Map<String, HandedResults.Handed>> results) {
        try {
            try {
                record.outcome(flight.mark(), now -> settled(now, flight, run, results));
            } catch (final WorkRefusal refusal) {
                if (run == null || !full(refusal)) {
                    throw refusal;
                }
                final Draft smaller = new Draft(run);
                keepNoNextStep(smaller, flight.eventOffer());
                final Run fits = smaller.freeze();
                record.outcome(flight.mark(), now -> settled(now, flight, fits, results));
            }
        } catch (final RuntimeException | Error unsettled) {
            abandon(flight.mark(), unsettled);
            try {
                told.accept(
                        "The outcome of save "
                                + flight.pending().id()
                                + " of story "
                                + flight.draft().story
                                + " was not recorded, so the next open halts its run: "
                                + unsettled.getMessage());
            } catch (final RuntimeException untold) {
                // The run stays pending for the repair; only the line is lost.
            }
            throw unsettled;
        }
    }

    /**
     * The record as it stands now with the flight's run settled; refused when the run's mark is not
     * this save's.
     */
    private static Snapshot settled(
            final Snapshot now,
            final Flight flight,
            final @Nullable Run run,
            final java.util.function.UnaryOperator<Map<String, HandedResults.Handed>> results) {
        final String story = flight.draft().story;
        final Run standing = now.runs().get(story);
        if (standing == null || !flight.pending().equals(standing.pending())) {
            throw new IllegalStateException("The run's mark is not this save's");
        }
        final Map<String, Run> runs = new LinkedHashMap<>(now.runs());
        if (run == null) {
            runs.remove(story);
        } else {
            runs.put(story, run);
        }
        return now.withRuns(now.generation() + 1, runs)
                .withResults(
                        now.generation() + 1, results.apply(new LinkedHashMap<>(now.results())));
    }

    /**
     * The run as it stood before a task's event, with the event recorded on its offer and the
     * store's refusal kept there, its issues under Needs you; nothing else the event's judgment
     * planned, such as a following task, is kept, since the store wrote nothing.
     */
    private static Run refusedEvent(
            final Snapshot snapshot,
            final Draft draft,
            final String eventOffer,
            final StoreException refused,
            final String group) {
        final Run before = Objects.requireNonNull(snapshot.runs().get(draft.story));
        final Offer accepted =
                draft.offers.stream()
                        .filter(o -> o.id().equals(eventOffer))
                        .findFirst()
                        .orElseThrow();
        final Draft kept = new Draft(before);
        kept.pending = null;
        kept.set(
                new Offer(
                        accepted.id(),
                        accepted.arguments(),
                        accepted.binding(),
                        accepted.status(),
                        accepted.task(),
                        accepted.containerId(),
                        accepted.machine(),
                        accepted.since(),
                        accepted.ended(),
                        accepted.fingerprint(),
                        List.of(),
                        List.of(),
                        SaveFailure.of(refused).naming(group),
                        accepted.reviewAnyway(),
                        accepted.reworkComment(),
                        accepted.rework(),
                        accepted.startRefusal()));
        accepted.binding()
                .issues()
                .forEach(
                        id ->
                                kept.progress.computeIfPresent(
                                        id, (key, p) -> p.attention("SAVE_REFUSED")));
        return kept.freeze();
    }

    /**
     * Says why each issue of a saved run could not take its next step, one line each; a line that
     * cannot be told is dropped, since the run it speaks of is already saved.
     */
    private void tell(final Draft draft) {
        draft.unavailable.forEach(
                (issue, why) -> {
                    try {
                        told.accept("Issue " + issue + " of story " + draft.story + ": " + why);
                    } catch (final RuntimeException untold) {
                        // The saved run stands; only its line is lost.
                    }
                });
    }

    private static void preflight(
            final Session session,
            final Snapshot snapshot,
            final Board board,
            final @Nullable String issue) {
        if (issue == null) {
            session.preflight(snapshot);
        } else {
            session.preflightIssue(snapshot, board, issue);
        }
    }

    /** The build that last built the issue, whose landed work a new reading reads. */
    static NextStep.Build lastBuild(final Run run, final String issueId) {
        return run.offers().stream()
                .filter(
                        o ->
                                !o.binding().reading()
                                        && o.binding().issues().contains(issueId)
                                        && o.task() != null)
                .reduce((left, right) -> right)
                .map(RunSaves::build)
                .orElse(new NextStep.Build("", List.of()));
    }

    /** An offer's task with where its work landed, if it has. */
    private static NextStep.Build build(final Offer offer) {
        final Ended ended = offer.ended();
        return new NextStep.Build(
                Objects.requireNonNullElse(offer.task(), ""),
                ended == null ? List.of() : ended.landed());
    }

    Writes reconcile(
            final Board board,
            final Draft draft,
            final Writes first,
            final List<String> following) {
        if (draft.stopped || draft.halted) {
            return first;
        }
        final Map<String, String> targets = new LinkedHashMap<>(first.issues());
        for (final Offer old : List.copyOf(draft.offers)) {
            // An issue stopped for its changed place stays where it stands, still following.
            final List<String> resumed =
                    old.deferred().stream()
                            .filter(id -> !ReportIntake.placeChanged(draft.progress.get(id)))
                            .toList();
            if (resumed.isEmpty()) {
                continue;
            }
            final Board staged = staged(board, targets);
            final NextStep.Binding binding =
                    new NextStep.Binding(
                            draft.story,
                            old.binding().repository(),
                            resumed,
                            old.binding().lead(),
                            old.binding().state(),
                            old.binding().mode(),
                            old.binding().rule());
            final NextStep.Result next =
                    NextStep.resume(
                            staged,
                            binding,
                            draft.progress,
                            draft.comment,
                            old.reviewAnyway(),
                            old.reworkComment(),
                            old.rework(),
                            build(old));
            draft.progress.putAll(next.progress());
            draft.unavailable.putAll(next.unavailable());
            targets.putAll(next.writes().issues());
            final List<String> ids = new ArrayList<>(old.following());
            for (final NextStep.Planned planned : next.tasks()) {
                final Offer offer = offer(planned, draft.story);
                draft.offers.add(offer);
                following.add(offer.id());
            }
            draft.set(
                    new Offer(
                            old.id(),
                            old.arguments(),
                            old.binding(),
                            old.status(),
                            old.task(),
                            old.containerId(),
                            old.machine(),
                            old.since(),
                            old.ended(),
                            old.fingerprint(),
                            ids,
                            old.deferred().stream()
                                    .filter(
                                            id ->
                                                    !resumed.contains(id)
                                                            || next.deferred().contains(id))
                                    .toList(),
                            old.refusal(),
                            old.reviewAnyway(),
                            old.reworkComment(),
                            old.rework(),
                            old.startRefusal()));
        }
        if (targets.equals(first.issues())) {
            return first;
        }
        return NextStep.writes(board, draft.story, targets);
    }

    /**
     * Checks a rework's settings against the Reworking rule for the issue's risk before anything is
     * saved; without that rule the rework cannot be built, so only no choice passes on to say so as
     * attention. No choice stays none, so the rework takes what the rule names for the risk.
     */
    private static NextStep.@Nullable Settings reworkSettings(
            final Board board,
            final WorkRule reading,
            final Issue issue,
            final NextStep.@Nullable Settings chosen) {
        final String blocked = reading.blocked();
        final WorkRule rule =
                blocked == null
                        ? null
                        : WorkRules.check(board.workflow(), board.work()).rules().get(blocked);
        if (blocked == null || rule == null) {
            if (chosen != null) {
                throw WorkRefusal.invalidSettings();
            }
            return null;
        }
        if (chosen == null) {
            return null;
        }
        return NextStep.Settings.of(rule, Choice.of(blocked, rule, board, List.of(issue)), chosen);
    }

    NextStep.Result next(
            final Board board,
            final NextStep.Binding binding,
            final WorkEnds.Judgment judgment,
            final Map<String, NextStep.Progress> progress,
            final String comment,
            final NextStep.Build ended) {
        try {
            return NextStep.after(board, binding, judgment, progress, comment, ended);
        } catch (final WorkRefusal
                | IllegalArgumentException
                | UnsupportedOperationException cannotBuild) {
            return unavailable(binding, progress, cannotBuild);
        }
    }

    /** Every issue of the binding asks the person, saying the refusal that stopped its step. */
    static NextStep.Result unavailable(
            final NextStep.Binding binding,
            final Map<String, NextStep.Progress> progress,
            final RuntimeException refused) {
        final Map<String, NextStep.Progress> attention = new LinkedHashMap<>(progress);
        final Map<String, String> unavailable = new LinkedHashMap<>();
        for (final String id : binding.issues()) {
            final NextStep.Progress p = attention.get(id);
            if (p != null) {
                attention.put(id, p.attention("NEXT_STEP_UNAVAILABLE"));
                unavailable.put(id, "its next step cannot be planned: " + NextStep.said(refused));
            }
        }
        return new NextStep.Result(RunGuards.NOTHING, List.of(), attention, List.of(), unavailable);
    }

    /**
     * Reads the record for a writer, naming readers of an older record their builds; a run pending
     * here is another save's in flight, which only that save settles, so nothing is halted.
     */
    Snapshot read(final Session session) {
        Snapshot snapshot = session.read();
        for (final Run run : List.copyOf(snapshot.runs().values())) {
            if (run.pending() != null) {
                continue;
            }
            final Draft draft = new Draft(run);
            final Run named = readersNamingTheirBuilds(run, draft);
            if (named != run) {
                snapshot = replace(snapshot, named);
                session.write(snapshot);
                tell(draft);
            }
        }
        return snapshot;
    }

    /**
     * Names the build each unstarted reader of an older record reads, which that record did not
     * keep; a reader whose build is unknown is voided and its issue asks the person, since it would
     * read nothing.
     */
    private static Run readersNamingTheirBuilds(final Run run, final Draft draft) {
        boolean changed = false;
        for (int index = 0; index < run.offers().size(); index++) {
            final Offer reader = run.offers().get(index);
            final WorkOrder.Task arguments = reader.arguments();
            if (!reader.binding().role().readLanded()
                    || !reader.status().equals("OFFERED")
                    || !arguments.readLanded().isEmpty()) {
                continue;
            }
            final String issue = reader.binding().issues().getFirst();
            final String built =
                    run.offers().subList(0, index).stream()
                            .filter(
                                    o ->
                                            !o.binding().reading()
                                                    && o.binding().issues().contains(issue)
                                                    && o.task() != null)
                            .reduce((left, right) -> right)
                            .map(Offer::task)
                            .orElse(null);
            changed = true;
            if (built == null) {
                draft.set(withStatus(reader, "VOID"));
                final NextStep.Progress p = draft.progress.get(issue);
                if (p != null) {
                    draft.unavailable(
                            issue, p, "its reader was offered without the build it reads");
                }
                continue;
            }
            draft.set(
                    withArguments(
                            reader,
                            new WorkOrder.Task(
                                    arguments.repository(),
                                    arguments.issues(),
                                    arguments.role(),
                                    arguments.agent(),
                                    arguments.model(),
                                    arguments.effort(),
                                    arguments.mode(),
                                    arguments.prompt(),
                                    List.of(built),
                                    arguments.basis(),
                                    arguments.used(),
                                    arguments.result(),
                                    arguments.given(),
                                    arguments.work(),
                                    arguments.lead(),
                                    arguments.again(),
                                    arguments.place())));
        }
        return changed ? draft.freeze() : run;
    }

    static Offer withStatus(final Offer o, final String status) {
        return new Offer(
                o.id(),
                o.arguments(),
                o.binding(),
                status,
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                List.of(),
                List.of(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal());
    }

    private static Offer withArguments(final Offer o, final WorkOrder.Task arguments) {
        return new Offer(
                o.id(),
                arguments,
                o.binding(),
                o.status(),
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal());
    }

    /**
     * Drops every run whose story is no longer on the board and that has no task at work, so a
     * story saved later under that ID starts without it; a run with a task still at work is refused
     * instead, since dropping it would leave the task unstoppable.
     *
     * @param snapshot the record
     * @param board the board as read now
     * @return the record without those runs
     * @throws WorkRefusal WorkRunning, naming the story and its tasks, while such a task works
     */
    static Snapshot withoutGoneRuns(final Snapshot snapshot, final Board board) {
        final java.util.Set<String> shown =
                board.stories().stream()
                        .map(org.fuin.porelo.planner.store.Story::id)
                        .collect(java.util.stream.Collectors.toSet());
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        for (final Run run : snapshot.runs().values()) {
            // A run whose save is in flight is settled by that save alone.
            if (shown.contains(run.story()) || run.pending() != null) {
                continue;
            }
            final List<String> working =
                    run.offers().stream()
                            .filter(o -> o.status().equals("STARTED"))
                            .map(o -> String.valueOf(o.task()))
                            .toList();
            if (!working.isEmpty()) {
                throw WorkRefusal.workRunning(run.story(), working);
            }
            runs.remove(run.story());
        }
        return runs.size() == snapshot.runs().size()
                ? snapshot
                : snapshot.withRuns(snapshot.generation(), runs);
    }

    /**
     * The record with one run replaced; a run whose save is in flight is refused as changed, so a
     * writer that would change it neither halts it nor passes its save.
     */
    static Snapshot replace(final Snapshot snapshot, final Run run) {
        final Run standing = snapshot.runs().get(run.story());
        if (standing != null && standing.pending() != null) {
            throw WorkRefusal.runChanged(run.story(), "The run's save is still in flight.");
        }
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        runs.put(run.story(), run);
        if (snapshot.generation() == Long.MAX_VALUE) {
            throw WorkRefusal.invalidSettings();
        }
        return snapshot.withRuns(snapshot.generation() + 1, runs);
    }

    /**
     * The issues the story's run raised with the reason a row's Start passes over: {@code
     * passOver}'s reason, or for a proposal, which writes nothing, any reason a Start may pass
     * over.
     */
    static Set<String> raised(
            final Snapshot snapshot, final String story, final @Nullable PassOver passOver) {
        final Run run = snapshot.runs().get(story);
        if (run == null) {
            return Set.of();
        }
        final Set<String> raised = new HashSet<>();
        run.issues()
                .forEach(
                        (id, progress) -> {
                            if (progress.needsYou()
                                    && !progress.rounds().stopped()
                                    && (passOver == null
                                            ? WorkRun.PASSABLE.contains(progress.reason())
                                            : progress.reason().equals(passOver.reason()))) {
                                raised.add(id);
                            }
                        });
        return Set.copyOf(raised);
    }

    static WorkProposal.RunningWork running(final Snapshot snapshot, final Set<String> again) {
        return new WorkProposal.RunningWork() {
            /** Supplies the issues a raised row's Start works again where they stand. */
            @Override
            public Set<String> again(final String story) {
                return again;
            }

            /** Supplies actual task activity rather than workflow-state guesses. */
            @Override
            public List<String> tasks(final String story) {
                final Run run = snapshot.runs().get(story);
                return run == null
                        ? List.of()
                        : run.offers().stream()
                                .filter(o -> o.status().equals("STARTED"))
                                .map(o -> String.valueOf(o.task()))
                                .toList();
            }

            /** Reuses a live main as the project's coordinator. */
            @Override
            public boolean coordinatorActive() {
                return snapshot.runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .anyMatch(
                                offer ->
                                        offer.status().equals("STARTED") && offer.binding().lead());
            }
        };
    }

    /**
     * Refuses a Start naming a run that is not the one standing, before anything else about the run
     * is judged, so another run's id always reads as a changed run.
     */
    static void standing(final String story, final @Nullable Run run, final Start start) {
        final String replaces = start.replaces();
        if (replaces != null && (run == null || !run.id().equals(replaces))) {
            throw WorkRefusal.runChanged(
                    story, "The run a Start replaces is not the one standing.");
        }
        final PassOver passOver = start.passOver();
        if (passOver != null && (run == null || !run.id().equals(passOver.run()))) {
            throw WorkRefusal.runChanged(story, "The run passed over is not the one standing.");
        }
    }

    /**
     * What a Start accepts: its order and proposal, the issues the run holds back, and what each
     * issue held back by a wait waits on.
     */
    record Accepted(
            WorkOrder order,
            WorkProposal proposal,
            List<String> heldBack,
            @Nullable String waiting) {}

    /**
     * Accepts a Start and proposes its work, judging a Start into the building rule by its offered
     * issues' waits as the tracker answers them now: a wait the board holds as done may have opened
     * again since it was read. A Start of the story's own issues leaves behind each issue whose
     * wait holds, holds it back with the issues a blocker holds back, and starts the others; it is
     * refused, naming what they wait on, when every offered issue waits, when the person named the
     * issues, when the work left is not the offered work without them, or when the person's choices
     * do not fit the work left, never changed unasked. Other work takes a waiting issue like any
     * other, so it asks the tracker nothing.
     */
    Accepted accepted(
            final Board board,
            final String story,
            final String to,
            final WorkOrder.Decision decision,
            final WorkProposal.RunningWork again) {
        final WorkOrder order = WorkOrder.accept(board, story, to, decision, again);
        final WorkProposal proposal =
                WorkProposal.propose(board, story, to, again, decision.issues());
        final List<String> offered = proposed(proposal);
        final List<Issue> waiting =
                WorkProposal.blockersHold(board, to) ? waitsNow(board, offered) : List.of();
        if (waiting.isEmpty()) {
            return new Accepted(order, proposal, heldBack(board, to, proposal), null);
        }
        final String words = WorkProposal.waiting(board, waiting);
        final WorkRefusal refused =
                WorkRefusal.notAllowed(WorkProposal.story(board, story).state(), to, words);
        final Set<String> held = new HashSet<>();
        waiting.forEach(issue -> held.add(issue.id()));
        final List<String> left = offered.stream().filter(id -> !held.contains(id)).toList();
        if (decision.issues() != null || left.isEmpty()) {
            throw refused;
        }
        final Board now = withWaits(board, waiting);
        final WorkProposal rest = WorkProposal.propose(now, story, to, again, null);
        final List<String> heldBack = heldBack(now, to, rest);
        // The person saw the offered work; work that stood behind the waiting issues is not it.
        if (!new HashSet<>(proposed(rest)).equals(new HashSet<>(left))
                || !heldBack.containsAll(held)) {
            throw refused;
        }
        final WorkOrder narrowed;
        try {
            narrowed = WorkOrder.accept(now, story, to, without(decision, held), again);
        } catch (final WorkRefusal unfit) {
            // What the person chose for the offered work, such as an agent offered only for the
            // risk a waiting issue raised, may not fit the work left; it is refused for the wait.
            throw refused;
        }
        return new Accepted(narrowed, rest, heldBack, words);
    }

    /** The issues a proposal offers, in its repositories' order. */
    private static List<String> proposed(final WorkProposal proposal) {
        final List<String> offered = new ArrayList<>();
        proposal.repositories().forEach(repository -> offered.addAll(repository.issues()));
        return offered;
    }

    /**
     * The issues named whose waits hold as the tracker answers now, each with those waits; an issue
     * the tracker names no waits for is judged by what the board holds.
     */
    private List<Issue> waitsNow(final Board board, final List<String> issues) {
        return judged(board, issues, store.waitsNow(issues));
    }

    /**
     * The issues named whose waits hold as the tracker answered, each with those waits; an issue
     * the answer names no waits for is judged by what the board holds.
     */
    static List<Issue> judged(
            final Board board, final List<String> issues, final Map<String, List<Wait>> now) {
        final List<Issue> waiting = new ArrayList<>();
        for (final String id : issues) {
            final Issue issue = board.issue(id).orElseThrow();
            final List<Wait> named = now.get(id);
            final List<Wait> waits = named == null ? issue.waitsOn() : named;
            if (waits.stream().anyMatch(Wait::holds)) {
                waiting.add(issue.withWaits(waits));
            }
        }
        return waiting;
    }

    /** The board with the issues given in place of its own, each carrying its waits. */
    private static Board withWaits(final Board board, final List<Issue> waiting) {
        final Map<String, Issue> byId = new LinkedHashMap<>();
        waiting.forEach(issue -> byId.put(issue.id(), issue));
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().map(i -> byId.getOrDefault(i.id(), i)).toList(),
                board.work(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
    }

    /**
     * The person's choices without the issues held back: each repository's issues and helpers
     * without them, a repository left with none dropped, no reading limit for them, and the issues
     * named without them.
     */
    static WorkOrder.Decision without(final WorkOrder.Decision decision, final Set<String> held) {
        final List<WorkProposal.Repository> chosen = decision.repositories();
        final List<WorkOrder.Limit> limits = decision.issueReadingRounds();
        final List<String> named = decision.issues();
        return new WorkOrder.Decision(
                decision.mode(),
                decision.seen(),
                chosen == null
                        ? null
                        : chosen.stream()
                                .map(
                                        r ->
                                                new WorkProposal.Repository(
                                                        r.repository(),
                                                        r.issues().stream()
                                                                .filter(id -> !held.contains(id))
                                                                .toList(),
                                                        r.main(),
                                                        r.subAgents().stream()
                                                                .filter(
                                                                        a ->
                                                                                !held.contains(
                                                                                        a.issue()))
                                                                .toList()))
                                .filter(r -> !r.issues().isEmpty())
                                .toList(),
                decision.comment(),
                decision.readingRounds(),
                limits == null
                        ? null
                        : limits.stream().filter(l -> !held.contains(l.issue())).toList(),
                named == null ? null : named.stream().filter(id -> !held.contains(id)).toList());
    }

    /**
     * The issues a Start of the story's own issues into the building rule holds back by a blocker
     * or a wait not done, among those standing where the rule takes from that an agent works: never
     * one a warning holds, which the person clears, and none under any other rule, which takes a
     * blocked issue like any other.
     */
    static List<String> heldBack(final Board board, final String to, final WorkProposal proposal) {
        final WorkRule rule = building(board, to);
        if (rule == null) {
            return List.of();
        }
        return proposal.held().stream()
                .map(WorkProposal.Held::issue)
                .filter(id -> board.twice(id).isEmpty() && board.holdsWork(id).isEmpty())
                .flatMap(id -> board.issue(id).stream())
                .filter(
                        issue ->
                                rule.from().contains(issue.state())
                                        && issue.worker() != Worker.MANUAL
                                        && !WorkProposal.openBlockers(board, issue).isEmpty())
                .map(Issue::id)
                .distinct()
                .toList();
    }

    /**
     * The rule of the working state {@code to} when it is the building rule, the one blockers hold
     * work back from, which hands back no result and is no reading's rework; null for any other.
     */
    static @Nullable WorkRule building(final Board board, final String to) {
        final WorkRule rule = WorkRules.check(board.workflow(), board.work()).rules().get(to);
        return rule != null
                        && rule.result() == null
                        && rule.blocked() == null
                        && WorkProposal.blockersHold(board, to)
                ? rule
                : null;
    }

    static Offer offer(final NextStep.Planned planned, final String story) {
        final WorkOrder.Task task = planned.task();
        if (task.agent().length() > 128
                || task.model().length() > 128
                || task.mode().length() > 128) {
            throw WorkRefusal.invalidSettings();
        }
        return new Offer(
                UUID.randomUUID().toString(),
                task,
                new NextStep.Binding(
                        story,
                        task.repository(),
                        task.issues(),
                        task.lead(),
                        planned.state(),
                        task.mode(),
                        planned.rule()),
                "OFFERED",
                null,
                null,
                null,
                null,
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    Answer answer(final Run run, final List<String> identities) {
        final Board board = store.board();
        return new Answer(board.revision().value(), run, offered(run, identities), board);
    }

    static List<Offered> offered(final Run run, final List<String> identities) {
        if (run.stopped() || run.halted()) {
            return List.of();
        }
        return run.offers().stream()
                .filter(o -> identities.contains(o.id()) && o.status().equals("OFFERED"))
                .map(o -> new Offered(o.id(), o.arguments()))
                .toList();
    }

    static Board staged(final Board board, final Map<String, String> targets) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        new Issue(
                                                i.id(),
                                                i.repository(),
                                                i.title(),
                                                targets.getOrDefault(i.id(), i.state()),
                                                i.size(),
                                                i.blockedBy(),
                                                i.parent(),
                                                i.link(),
                                                i.text(),
                                                i.worker(),
                                                i.risk(),
                                                i.estimate(),
                                                i.minutes(),
                                                i.priority(),
                                                i.warnings(),
                                                i.waitsOn()))
                        .toList(),
                board.work(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted());
    }

    static WorkRefusal conflict(final String task, final Event event, final String reason) {
        return WorkRefusal.eventConflict(task, event.name(), reason);
    }

    static String fingerprint(final Report report) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final Ended end = report.ended();
            final List<String> fields =
                    end == null
                            ? List.of(report.event().name(), report.container(), report.machine())
                            : new ArrayList<>(
                                    List.of(
                                            report.event().name(),
                                            report.container(),
                                            report.machine(),
                                            end.at(),
                                            Boolean.toString(end.finished()),
                                            end.why(),
                                            end.answer(),
                                            Integer.toString(end.unpushed())));
            if (end != null) {
                // Only an end with a landing adds it, so an end recorded before keeps its print.
                for (final NextStep.Landing landing : end.landed()) {
                    fields.addAll(
                            List.of(
                                    landing.branch(),
                                    landing.ref(),
                                    landing.remote(),
                                    landing.commit()));
                }
                // Only a declared outcome adds it, so an end recorded before keeps its print.
                final WorkEnds.Declared declared = end.outcome();
                if (declared != null) {
                    fields.addAll(List.of("outcome", declared.name()));
                }
            }
            for (final String field : fields) {
                final byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                digest.update(
                        java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }
}
