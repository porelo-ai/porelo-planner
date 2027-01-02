package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun.Mark;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The saves of the run: the record read for a writer, a save planned under the record's lock and
 * landed through the queue, the run's settling, and the record's own accessors. The flows that save
 * through it - a reading's choice, a stage's result, the moves - each lie in a class of their own.
 */
final class RunSaves {

    private final PlanningStore store;
    private final ProjectRules rules;
    private final Record record;
    private final java.util.function.Consumer<String> told;
    private final CommandQueue queue;
    private final RunParts parts;
    private final java.util.function.Function<String, @Nullable Plan> plans;
    private final java.util.function.BiFunction<Snapshot, Draft, Snapshot> merges;

    RunSaves(
            final RunParts parts,
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final java.util.function.Consumer<String> told,
            final CommandQueue queue,
            final java.util.function.Function<String, @Nullable Plan> plans,
            final java.util.function.BiFunction<Snapshot, Draft, Snapshot> merges) {
        this.parts = parts;
        this.plans = plans;
        this.merges = merges;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.told = told;
        this.queue = queue;
    }

    /**
     * The places taken by the saves this thread marks in a step of the record; none outside one.
     */
    private final ThreadLocal<java.util.@Nullable List<CommandQueue.Placed>> places =
            new ThreadLocal<>();

    /**
     * Runs a step of the record that may mark a save, to be landed once the lock is let go. A step
     * that fails after the mark lands nothing, so its saves give up their places, which would else
     * hold every later save of their items. A store that holds no board yet reads it first, so that
     * nobody waits for the tracker with the record locked.
     *
     * @param action the step
     * @param <T> what it answers
     * @return what it answered
     */
    <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
        if (places.get() != null) {
            return record.locked(action);
        }
        boardBefore();
        final List<CommandQueue.Placed> taken = new ArrayList<>();
        places.set(taken);
        boolean ended = false;
        try {
            final T answered = record.locked(action);
            ended = true;
            return answered;
        } finally {
            places.remove();
            if (!ended) {
                taken.forEach(CommandQueue.Placed::close);
            }
        }
    }

    /** Has a store that holds no board read it. */
    private void boardBefore() {
        if (!store.reloadsAlone() || store.held().isPresent()) {
            return;
        }
        try {
            store.board();
        } catch (final RuntimeException unread) {
            // A step that needs the board refuses with this itself; one that does not, such as a
            // resent report's, is answered without it.
        }
    }

    /** Takes a save's place among the saves, given up when the step that marks it fails. */
    CommandQueue.Placed place(final CommandGroup group) {
        final CommandQueue.Placed place = queue.place(group);
        final List<CommandQueue.Placed> taken = places.get();
        if (taken != null) {
            taken.add(place);
        }
        return place;
    }

    /** The runs with tasks at work over what a batch of moves touches. */
    List<RunOverMoves> over(final List<Moves.Move> moves, final LaidBoard laid) {
        return RunGuards.over(snapshot(), laid.apply(store.board()), moves);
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
                RunReads.recheck(board, judged.draft().story, about(judged)),
                movedOn(judged));
    }

    /** The issues a judged event is about: those its offer works and those it writes. */
    private static Set<String> about(final ReportIntake.Judged judged) {
        final Set<String> ids = new java.util.TreeSet<>(judged.writes().targets());
        judged.draft().offers.stream()
                .filter(offer -> offer.id().equals(judged.offer()))
                .forEach(offer -> ids.addAll(offer.binding().issues()));
        return ids;
    }

    /**
     * The working state whose rule each issue an event moves on follows, by the issue's id: that of
     * the event's offer. An issue moved into that state is taken into work, which is no move on.
     */
    private static Map<String, String> movedOn(final ReportIntake.Judged judged) {
        final Map<String, String> rules = new LinkedHashMap<>();
        judged.draft().offers.stream()
                .filter(offer -> offer.id().equals(judged.offer()))
                .map(offer -> offer.binding().state())
                .findFirst()
                .ifPresent(
                        state ->
                                judged.writes()
                                        .issues()
                                        .forEach(
                                                (issue, to) -> {
                                                    if (!to.equals(state)) {
                                                        rules.put(issue, state);
                                                    }
                                                }));
        return rules;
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
                    locked(session -> parts.places.landedStep(session, task, report));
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
        RunKeys.checked(story);
        final Snapshot latest = record.latest();
        return latest.runs().get(RunKeys.shown(latest, story, null));
    }

    /**
     * Repairs the record once, as a project opens: each save a stopped planner left marked is
     * settled by what the queue knows of it, so every run and result holds what stands at the
     * tracker. Neither readers nor writers repair, since a run pending while they read is a save's
     * own in flight.
     *
     * <p>One the queue still sends stays marked and is settled by {@link #settleLeft} once it
     * ended.
     */
    void repair() {
        final List<String> unsettled = new ArrayList<>();
        // A run's save found written is told apart from a repair, as the plan keeps its events.
        final List<String> written = new ArrayList<>();
        final Set<String> waiting = new java.util.HashSet<>();
        record.locked(
                session -> {
                    final Snapshot read = session.read();
                    marked(read).filter(this::waits).forEach(waiting::add);
                    for (final Run run : read.runs().values()) {
                        final PendingSave pending = run.pending();
                        if (pending != null
                                && !waiting.contains(pending.id())
                                && StageResults.wrote(queue, pending.id())) {
                            written.add(pending.id());
                        }
                    }
                    final Snapshot repaired =
                            settled(
                                    read,
                                    (id, take) ->
                                            waiting.contains(id) || written.contains(id)
                                                    ? null
                                                    // Never one written, so no board is read
                                                    // in the record's step.
                                                    : new Found(known(id, take), null),
                                    unsettled);
                    if (!repaired.equals(read)) {
                        session.write(
                                repaired.withGeneration(
                                        Math.max(repaired.generation(), read.generation() + 1)));
                    }
                    return read(session);
                });
        left.addAll(waiting);
        written.forEach(this::ended);
        forget(unsettled);
    }

    /**
     * The saves a stop left marked that the queue still sent when the project opened; never a save
     * of this start, whose own caller settles it.
     */
    private final Set<String> left = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The ids of the saves the record marks, of runs and of results. */
    static java.util.stream.Stream<String> marked(final Snapshot read) {
        return java.util.stream.Stream.concat(
                        read.runs().values().stream()
                                .map(Run::pending)
                                .filter(Objects::nonNull)
                                .map(PendingSave::id),
                        read.results().values().stream().map(HandedResults.Handed::save))
                .filter(id -> !id.isEmpty());
    }

    private boolean waits(final String save) {
        return queue.known(save) instanceof CommandQueue.Known.Waiting;
    }

    /**
     * Settles each save a stop left marked that ended since, written or not; one that cannot be
     * settled stays to be settled at the next call.
     *
     * @throws RuntimeException the first failure, once every other save was looked at
     */
    synchronized void settleLeft() {
        @Nullable RuntimeException failed = null;
        for (final String save : List.copyOf(left)) {
            try {
                if (!waits(save)) {
                    ended(save);
                    left.remove(save);
                }
            } catch (final RuntimeException unsettled) {
                if (failed == null) {
                    failed = unsettled;
                } else {
                    failed.addSuppressed(unsettled);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    /**
     * Settles the run or the result whose save a stopped planner left marked, now that the queue
     * ended it.
     *
     * @param save the save's id
     */
    void ended(final String save) {
        final List<String> unsettled = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicBoolean take =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Mark mark =
                record.mark(
                        save,
                        now -> {
                            take.set(
                                    now.runs().values().stream()
                                            .map(Run::pending)
                                            .anyMatch(
                                                    pending ->
                                                            pending != null
                                                                    && pending.id().equals(save)
                                                                    && pending.take() != null));
                            return now;
                        });
        try {
            // Asked outside the record's step, as the queue and the store have locks of their own.
            final Found found = found(save, take.get());
            final java.util.function.UnaryOperator<Snapshot> outcome =
                    now -> settled(now, (id, any) -> id.equals(save) ? found : null, unsettled);
            if (found.known() instanceof CommandQueue.Known.Written) {
                record.saved(mark, outcome);
            } else {
                record.outcome(mark, outcome);
            }
        } catch (final RuntimeException | Error unrecorded) {
            abandon(mark, unrecorded);
            throw unrecorded;
        }
        forget(unsettled);
    }

    /**
     * What became of a save a stopped planner left marked.
     *
     * @param known what the queue knows of it
     * @param board the board a take found written is read from, or null for any other save
     */
    private record Found(CommandQueue.Known known, @Nullable Board board) {}

    /** Asks the queue by its id what became of a save; a take it refused unwritten is let go. */
    private CommandQueue.Known known(final String save, final boolean take) {
        if (save.isEmpty()) {
            // Marked before saves were named: nobody can tell.
            return new CommandQueue.Known.Untold();
        }
        final CommandQueue.Known known = queue.known(save);
        return take && known instanceof CommandQueue.Known.Untold && queue.letGo(save)
                ? new CommandQueue.Known.NeverTaken()
                : known;
    }

    /** What became of a save, with the board a take found written is read from. */
    private Found found(final String save, final boolean take) {
        final CommandQueue.Known known = known(save, take);
        return new Found(
                known, take && known instanceof CommandQueue.Known.Written ? store.board() : null);
    }

    /** Has the queue keep nothing of the saves the record tells, to be sent beside a new try. */
    void forget(final List<String> saves) {
        for (final String save : saves) {
            try {
                queue.forget(save);
            } catch (final RuntimeException kept) {
                told.accept("The save " + save + " stays held: " + kept.getMessage());
            }
        }
    }

    /**
     * The record with each run and result settled whose save ended. A run whose save stands is as
     * that save leaves it; one whose save may stand in part, or was never sent, is halted for a new
     * Start, but a take never sent is simply made later. A result is saved, or handed in again for
     * the issues that do not surely stand; once its task ended those ask the person.
     *
     * @param ended tells what became of a save by its id and whether it is a take; null for one to
     *     be left as it is
     * @param unsettled takes the saves of the results to be handed in again
     */
    private Snapshot settled(
            final Snapshot read,
            final java.util.function.BiFunction<String, Boolean, @Nullable Found> ended,
            final List<String> unsettled) {
        final Map<String, Run> runs = new LinkedHashMap<>(read.runs());
        for (final Run run : read.runs().values()) {
            final PendingSave pending = run.pending();
            final Found found =
                    pending == null ? null : ended.apply(pending.id(), pending.take() != null);
            if (found != null) {
                runs.put(RunKeys.of(run), settled(run, found));
            }
        }
        Snapshot snapshot = read.withRuns(read.generation(), runs);
        for (final Map.Entry<String, HandedResults.Handed> result : read.results().entrySet()) {
            final HandedResults.Handed known = result.getValue();
            final Found found =
                    HandedResults.PENDING.equals(known.status())
                            ? ended.apply(known.save(), false)
                            : null;
            if (found != null) {
                snapshot = settled(snapshot, result.getKey(), known, found.known(), unsettled);
            }
        }
        return snapshot;
    }

    /** The run as what the queue knows of its save leaves it. */
    private static Run settled(final Run run, final Found found) {
        final Draft draft = new Draft(run);
        final PendingSave.Taking take = Objects.requireNonNull(run.pending()).take();
        draft.pending = null;
        if (found.known() instanceof CommandQueue.Known.Written) {
            if (take != null) {
                StartTakes.found(draft, take, Objects.requireNonNull(found.board()));
            }
        } else if (take == null || !(found.known() instanceof CommandQueue.Known.NeverTaken)) {
            draft.halted = true;
            draft.voidOffers();
            draft.progress.replaceAll((id, p) -> p.attention("SAVE_REFUSED"));
        }
        return draft.freeze();
    }

    /** The record with a pending result settled by what the queue knows of its save. */
    private Snapshot settled(
            final Snapshot snapshot,
            final String offer,
            final HandedResults.Handed known,
            final CommandQueue.Known save,
            final List<String> unsettled) {
        final Run run = StageResults.run(snapshot, offer);
        final List<String> bound = run == null ? known.issues() : StageResults.bound(run, offer);
        if (save instanceof CommandQueue.Known.Written) {
            return StageResults.savedNow(this, snapshot, offer, known.task(), bound);
        }
        final List<String> left = new ArrayList<>(known.issues());
        if (!known.save().isEmpty()) {
            unsettled.add(known.save());
            if (save instanceof CommandQueue.Known.Untold untold) {
                left.removeAll(untold.standing());
            }
        }
        if (left.isEmpty()) {
            return StageResults.savedNow(this, snapshot, offer, known.task(), bound);
        }
        if (save instanceof CommandQueue.Known.Untold untold) {
            final Map<String, List<String>> changed = new LinkedHashMap<>();
            for (final String id : left) {
                final List<String> places = untold.changed().get(id);
                if (places != null) {
                    final List<String> theirs = CommandQueue.Known.Untold.theirs(places);
                    // One changed elsewhere is judged by how its parts stood once it is handed in
                    // again, where the record keeps that.
                    if (!theirs.isEmpty() || !known.stood().containsKey(id)) {
                        changed.put(id, theirs);
                    }
                }
            }
            if (!changed.isEmpty()) {
                // Handed in again unasked it would be judged on a person's words and written over
                // them.
                return StageResults.changedSince(
                        this, snapshot, offer, known.task(), bound, left, changed);
            }
        }
        final Snapshot unsure =
                HandedResults.waits(
                        snapshot, offer, HandedResults.UNSURE, known.task(), left, known.stood());
        if (StageResults.atWork(unsure, offer)) {
            return unsure;
        }
        return StageResults.progressed(
                this,
                unsure,
                offer,
                draft ->
                        StageResults.unavailable(
                                draft, left, HandedResults.why(unsure.results().get(offer))));
    }

    /**
     * Reads the board and the last written work generation without waiting for an ongoing save; the
     * two may come from either side of a save, so nothing written may be decided on them.
     */
    <T> T view(final java.util.function.BiFunction<Board, Snapshot, T> answer) {
        final Snapshot snapshot = record.latest();
        return answer.apply(store.board(), snapshot);
    }

    /**
     * Reads as {@link #view} does, the board carrying the story a run of an issue of no story is
     * worked under when the key names such a run; every other board stays the store's own, so the
     * lists the window shows hold the issue as one of no story.
     */
    <T> T view(final String key, final java.util.function.BiFunction<Board, Snapshot, T> answer) {
        final Snapshot snapshot = record.latest();
        final @Nullable Run run = snapshot.runs().get(RunKeys.shown(snapshot, key, null));
        final Board board = store.board();
        return answer.apply(run == null ? board : NoStoryRuns.with(board, run), snapshot);
    }

    /** Reads the last complete written generation for board decoration, without waiting. */
    Snapshot snapshot() {
        return record.latest();
    }

    /** Reads the record as it stands, with the marks of the saves in flight, without waiting. */
    Snapshot standing() {
        return record.standing();
    }

    /** Returns recorded active task names, never names inferred from board states. */
    List<String> active(final String story) {
        final Snapshot latest = record.latest();
        return StartAcceptance.running(latest, RunKeys.shown(latest, story, null), Set.of())
                .tasks(story);
    }

    /** Records cancellation without clearing activity until the follow reports a terminal event. */
    @Nullable Run stop(final String story) {
        return stop(story, null);
    }

    /**
     * Records cancellation of the run named without clearing activity until the window reports a
     * terminal event.
     *
     * @param story the story, or the issue of no story
     * @param named the run the person saw, or null to stop the one the story shows
     * @return the run, or null when none is recorded
     * @throws WorkRefusal {@code RunChanged} when the run named is not the one standing
     */
    @Nullable Run stop(final String story, final @Nullable String named) {
        return stop(story, new ShownRun(named, null, null), Set::of);
    }

    /**
     * As {@link #stop(String, String)}, only while the run has nothing at work beside what the
     * person was shown, and only once {@code judged} passes the moves it is stopped for, asked
     * right before the stop. An owed take lets go of the issues they move, so no give-back stands
     * between the stop and the moves.
     */
    @Nullable Run stop(
            final String story, final ShownRun shown, final Supplier<Set<String>> judged) {
        RunKeys.checked(story);
        return record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            // The run is chosen on the record the stop writes on.
                            final String key = RunKeys.shown(snapshot, story, shown.run());
                            final Run run = snapshot.runs().get(key);
                            shown.check(RunKeys.story(key), run);
                            final Set<String> moved = judged.get();
                            // A running story left off the board must still be stoppable.
                            if (run == null) {
                                WorkProposal.story(store.board(), RunKeys.story(key));
                                return java.util.Optional.<Run>empty();
                            }
                            final Draft draft = new Draft(run);
                            if (!run.stopped()) {
                                draft.stopped = true;
                                draft.voidOffers();
                                if (run.analysis() == null) {
                                    // An analysis's end moves its issues back by itself.
                                    draft.progress.replaceAll((id, p) -> p.attention("STOPPED"));
                                }
                            }
                            if (!MoveReactions.letGo(draft, moved) && run.stopped()) {
                                return java.util.Optional.of(run);
                            }
                            final Run stopped = draft.freeze();
                            session.write(replace(snapshot, stopped));
                            return java.util.Optional.of(stopped);
                        })
                .orElse(null);
    }

    /**
     * Records that Porelo would not stop a started offer's task because it holds work: the task and
     * its offer stay, and each issue of the offer asks the person under {@link WorkRun#STOP_HELD},
     * the offer carrying Porelo's words.
     *
     * @param key the run's key
     * @param offer the id of the offer whose task holds work
     * @param name the refusal's name
     * @param detail Porelo's words, cleaned of what no text may carry and cut to what fits
     * @return the run, or null when none is recorded
     */
    @Nullable Run stopHeld(
            final String key, final String offer, final String name, final String detail) {
        RunKeys.checked(key);
        final StartRefusal held = new StartRefusal(name, Map.of(), words(detail));
        return record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            final Run run = snapshot.runs().get(key);
                            final Offer known =
                                    run == null
                                            ? null
                                            : run.offers().stream()
                                                    .filter(o -> o.id().equals(offer))
                                                    .findFirst()
                                                    .orElse(null);
                            if (run == null || known == null || !known.status().equals("STARTED")) {
                                return java.util.Optional.ofNullable(run);
                            }
                            final Draft draft = new Draft(run);
                            draft.set(
                                    new Offer(
                                            known.id(),
                                            known.arguments(),
                                            known.binding(),
                                            known.status(),
                                            known.task(),
                                            known.containerId(),
                                            known.machine(),
                                            known.since(),
                                            known.ended(),
                                            known.fingerprint(),
                                            known.following(),
                                            known.deferred(),
                                            known.refusal(),
                                            known.reviewAnyway(),
                                            known.reworkComment(),
                                            known.rework(),
                                            held,
                                            known.claim(),
                                            known.judged()));
                            known.binding()
                                    .issues()
                                    .forEach(
                                            id ->
                                                    draft.progress.computeIfPresent(
                                                            id,
                                                            (issue, p) ->
                                                                    p.attention(
                                                                            WorkRun.STOP_HELD)));
                            final Run frozen = draft.freeze();
                            if (frozen.equals(run)) {
                                return java.util.Optional.of(run);
                            }
                            session.write(replace(snapshot, frozen));
                            return java.util.Optional.of(frozen);
                        })
                .orElse(null);
    }

    /**
     * Records that an offer found no certified key for one polling period, or none released for it:
     * each issue of the offer that asks nobody yet, or asks for a key for the other cause, asks the
     * person under the reason given, and the offer stays offered with no refusal, so it is started
     * once a start draws a key. What the offer took on the board is owed back in the same write.
     *
     * @param key the run's key
     * @param offer the id of the offer without a key
     * @param reason {@link WorkRun#NO_CERTIFIED_KEY} or {@link WorkRun#NOT_RELEASED}
     * @return the run as written, or null when nothing was written: no run, an offer no longer
     *     offered, a run stopped, halted or with a save in flight, or every issue asking so already
     */
    @Nullable Run keyMissing(final String key, final String offer, final String reason) {
        RunKeys.checked(key);
        if (!WorkRun.forKey(reason)) {
            throw new IllegalArgumentException("An offer asks for a key by a key's reason alone");
        }
        return record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            final Run run = snapshot.runs().get(key);
                            final Offer known =
                                    run == null
                                            ? null
                                            : run.offers().stream()
                                                    .filter(o -> o.id().equals(offer))
                                                    .findFirst()
                                                    .orElse(null);
                            if (run == null
                                    || known == null
                                    || run.stopped()
                                    || run.halted()
                                    || run.pending() != null
                                    || !known.status().equals("OFFERED")) {
                                // A run whose save is in flight is settled by that save alone,
                                // so the ask waits for the next pass.
                                return java.util.Optional.<Run>empty();
                            }
                            final Draft draft = new Draft(run);
                            known.binding()
                                    .issues()
                                    .forEach(
                                            id ->
                                                    draft.progress.computeIfPresent(
                                                            id,
                                                            (issue, p) ->
                                                                    p.needsYou()
                                                                                    && !WorkRun
                                                                                            .forKey(
                                                                                                    p
                                                                                                            .reason())
                                                                            ? p
                                                                            : p.attention(reason)));
                            // The wait for a key ran out: what the offer took goes back meanwhile.
                            final Claim taken = known.claim();
                            if (taken != null && !taken.owedBack()) {
                                draft.set(known.withClaim(taken.owed()));
                            }
                            final Run frozen = draft.freeze();
                            if (frozen.equals(run)) {
                                return java.util.Optional.<Run>empty();
                            }
                            session.write(replace(snapshot, frozen));
                            return java.util.Optional.of(frozen);
                        })
                .orElse(null);
    }

    /**
     * Keeps on an ended offer that its work never lands: the reason joins its end in the record, so
     * the planner settles it once and reads for it no more, a restart included. Nothing is written
     * for an offer that is not ended and waiting to land, that landed or is settled, nor while its
     * run's save is in flight.
     */
    @Nullable Run neverLands(final String key, final String offer, final String why) {
        RunKeys.checked(key);
        final String one = oneLine(why, Ended.MOST_REASON);
        return record.locked(
                        session -> {
                            final Snapshot snapshot = read(session);
                            final Run run = snapshot.runs().get(key);
                            final Offer known =
                                    run == null
                                            ? null
                                            : run.offers().stream()
                                                    .filter(o -> o.id().equals(offer))
                                                    .findFirst()
                                                    .orElse(null);
                            final Ended end = known == null ? null : known.ended();
                            if (run == null
                                    || known == null
                                    || run.pending() != null
                                    || end == null
                                    || !known.status().equals("ENDED")
                                    || !end.landed().isEmpty()
                                    || end.neverLands() != null) {
                                return java.util.Optional.<Run>empty();
                            }
                            final Draft draft = new Draft(run);
                            draft.set(
                                    new Offer(
                                            known.id(),
                                            known.arguments(),
                                            known.binding(),
                                            known.status(),
                                            known.task(),
                                            known.containerId(),
                                            known.machine(),
                                            known.since(),
                                            end.neverLanding(one),
                                            known.fingerprint(),
                                            known.following(),
                                            known.deferred(),
                                            known.refusal(),
                                            known.reviewAnyway(),
                                            known.reworkComment(),
                                            known.rework(),
                                            known.startRefusal(),
                                            known.claim(),
                                            known.judged()));
                            final Run frozen = draft.freeze();
                            session.write(replace(snapshot, frozen));
                            return java.util.Optional.of(frozen);
                        })
                .orElse(null);
    }

    /**
     * Words as one line of at most {@code most} points: a control or line break becomes a space.
     */
    private static String oneLine(final String words, final int most) {
        final StringBuilder line = new StringBuilder();
        words.codePoints()
                .map(
                        point ->
                                Character.isISOControl(point)
                                                || Character.getType(point) == Character.FORMAT
                                                || point == 0x2028
                                                || point == 0x2029
                                        ? ' '
                                        : point)
                .limit(most)
                .forEach(line::appendCodePoint);
        return line.toString();
    }

    /** Porelo's words as a refusal keeps them: no control but a line break, at most 1000 points. */
    private static String words(final String detail) {
        final StringBuilder clean = new StringBuilder();
        detail.codePoints()
                .map(
                        point ->
                                Character.isISOControl(point) && point != '\n' && point != '\r'
                                                || point == 0x2028
                                                || point == 0x2029
                                        ? ' '
                                        : point)
                .limit(1000)
                .forEach(clean::appendCodePoint);
        return clean.toString();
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
     * @param marked the run as the record holds it while the save is in flight
     */
    record Flight(
            Mark mark,
            PendingSave pending,
            CommandGroup group,
            boolean owner,
            Snapshot before,
            Snapshot snapshot,
            Draft draft,
            @Nullable String eventOffer,
            Run marked)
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
     * {@link #land} writes its commands outside the lock and settles it. The save has its place
     * among the saves before its mark can be seen, so a person's save that comes between the two
     * waits for it instead of being written under it. Writes are checked by the versions of their
     * targets, the owner account's as it saw them and a task's as its judgment read them, and by
     * the recheck's rule.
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
        return save(
                session,
                owner,
                before,
                snapshot,
                draft,
                writes,
                eventOffer,
                base,
                issue,
                seen,
                recheck,
                Map.of());
    }

    /**
     * As the other, for a save whose issues the planner moves on by its work rules.
     *
     * @param rules by the id of each issue moved on the working state whose rule moves it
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
            final Recheck recheck,
            final Map<String, String> rules) {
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
            session.write(merges.apply(replace(snapshot, saved), draft));
            tell(draft);
            return new Written(saved);
        }
        final CommandGroup group =
                RunCommands.group(
                        UUID.randomUUID().toString(),
                        true,
                        writes.landed(base),
                        seen,
                        recheck,
                        base,
                        rules);
        final PendingSave pending = PendingSave.of(group.id(), writes);
        draft.pending = pending;
        final Run marked = draft.freeze();
        preflight(session, merges.apply(replace(snapshot, marked), draft), planned, issue);
        final CommandQueue.Placed place = place(group);
        final Mark mark =
                markedIn(
                        place,
                        () ->
                                record.mark(
                                        group.id(),
                                        now -> merges.apply(replace(now, marked), draft)));
        draft.pending = null;
        return new Flight(mark, pending, group, owner, before, snapshot, draft, eventOffer, marked);
    }

    /**
     * Marks a save that has its place among the saves already, so none of what it touches is
     * written between its mark and its own write; a mark refused gives the place up.
     */
    static Mark markedIn(
            final CommandQueue.Placed place, final java.util.function.Supplier<Mark> mark) {
        boolean marked = false;
        try {
            final Mark made = mark.get();
            marked = true;
            return made;
        } finally {
            if (!marked) {
                place.close();
            }
        }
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
     */
    Run land(final Flight flight) {
        return land(flight, group -> {});
    }

    /**
     * As the other.
     *
     * @param unwritten told the save's group once the run keeps its event under it, refused before
     *     anything was written; never one written in part or whose end is unknown
     */
    Run land(final Flight flight, final java.util.function.Consumer<String> unwritten) {
        final CommandOutcome outcome;
        try {
            outcome = queue.submit(flight.group());
        } catch (final RuntimeException | Error thrown) {
            throw settledAfter(thrown, () -> settle(flight, haltedBy(flight, thrown)));
        }
        switch (outcome) {
            case CommandOutcome.Done done -> {
                final Run saved = flight.draft().freeze();
                settle(flight, saved, results -> results, true);
                tell(flight.draft());
                return saved;
            }
            case CommandOutcome.Refused refused -> {
                final Throwable cause = refused.cause();
                // A folded save refused part way, such as with a PartlySaved, names no command
                // written but may have written: it halts.
                if (refused.done().isEmpty()
                        && !refused.mayHaveWritten()
                        && cause instanceof StoreException refusal) {
                    throw settledAfter(
                            refusal,
                            () -> {
                                settleUnwritten(flight, refusal);
                                unwritten.accept(flight.group().id());
                            });
                }
                throw settledAfter(cause, () -> settle(flight, haltedBy(flight, cause)));
            }
            case CommandOutcome.Held held -> {
                if (held.mayHaveWritten()) {
                    // Written in part, or perhaps, and held for the owner account: the run halts,
                    // as after a save that pushed only part.
                    final StoreException partly = SaveOutcomes.heldInPart(held);
                    throw settledAfter(partly, () -> settle(flight, haltedBy(flight, partly)));
                }
                // Held with nothing written: refused before writing.
                final StoreException unsent = new StoreException.Busy("");
                throw settledAfter(unsent, () -> settleUnwritten(flight, unsent));
            }
        }
    }

    /**
     * Settles a save after its failure and answers the failure to throw on, as {@link
     * SaveOutcomes#passedOn} does: a failure to settle is added to it as suppressed, so the log and
     * the caller have both; an {@code Error} in settling is thrown instead, the failure added to
     * it.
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
        return SaveOutcomes.passedOn(failure);
    }

    /** Settles a flight nothing of which was written, as decision (b) says. */
    private void settleUnwritten(final Flight flight, final StoreException unwritten) {
        final String key = RunKeys.of(flight.draft().original);
        if (flight.owner()) {
            // Nothing was written: the owner account looks again, and the run stands as it was
            // before the judgment.
            settle(flight, flight.snapshot().runs().get(key), results -> results);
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
                                        o.startRefusal(),
                                        o.claim(),
                                        o.judged()));
        return draft.freeze();
    }

    private void settle(final Flight flight, final @Nullable Run run) {
        settle(flight, run, results -> results);
    }

    /** Ends a mark whose outcome was not recorded; a failure to end it is added to that one. */
    void abandon(final Mark mark, final Throwable unsettled) {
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
     * the mark with the run left pending, so the repair at the next open settles it as after a
     * crash, and is told in one line.
     */
    private void settle(
            final Flight flight,
            final @Nullable Run run,
            final java.util.function.UnaryOperator<Map<String, HandedResults.Handed>> results) {
        settle(flight, run, results, false);
    }

    /** As the other settle, where {@code written} tells that the store wrote the save. */
    private void settle(
            final Flight flight,
            final @Nullable Run run,
            final java.util.function.UnaryOperator<Map<String, HandedResults.Handed>> results,
            final boolean written) {
        try {
            try {
                if (written) {
                    record.saved(flight.mark(), now -> settled(now, flight, run, results));
                } else {
                    record.outcome(flight.mark(), now -> settled(now, flight, run, results));
                }
            } catch (final WorkRefusal refusal) {
                if (run == null || !full(refusal)) {
                    throw refusal;
                }
                final Draft smaller = new Draft(run);
                keepNoNextStep(smaller, flight.eventOffer());
                final Run fits = smaller.freeze();
                if (written) {
                    record.saved(flight.mark(), now -> settled(now, flight, fits, results));
                } else {
                    record.outcome(flight.mark(), now -> settled(now, flight, fits, results));
                }
            }
        } catch (final RuntimeException | Error unsettled) {
            abandon(flight.mark(), unsettled);
            try {
                told.accept(
                        "The outcome of save "
                                + flight.pending().id()
                                + " of story "
                                + flight.draft().story
                                + " was not recorded, so the next open settles its run: "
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
        final String key = RunKeys.of(flight.draft().original);
        final Run standing = now.runs().get(key);
        if (standing == null || !flight.pending().equals(standing.pending())) {
            throw new IllegalStateException("The run's mark is not this save's");
        }
        final Map<String, Run> runs = new LinkedHashMap<>(now.runs());
        if (run == null) {
            runs.remove(key);
        } else {
            runs.put(key, keepingAsks(run, standing, flight.marked()));
        }
        return now.withRuns(now.generation() + 1, runs)
                .withResults(
                        now.generation() + 1, results.apply(new LinkedHashMap<>(now.results())));
    }

    /**
     * The run a flight settles, with the change of reason a result's save made to an issue while
     * the flight was at the store put on it: an ask for the result is made only where the settled
     * issue asks nobody, and ended only where it still asks for the result, so a halt, a stop or a
     * refused event of the flight always wins over it.
     */
    private static Run keepingAsks(final Run settling, final Run standing, final Run marked) {
        final Draft draft = new Draft(settling);
        boolean kept = false;
        for (final Map.Entry<String, NextStep.Progress> each : settling.issues().entrySet()) {
            final NextStep.Progress then = marked.issues().get(each.getKey());
            final NextStep.Progress now = standing.issues().get(each.getKey());
            if (now == null || then == null || now.equals(then)) {
                continue;
            }
            final NextStep.Progress p = each.getValue();
            final boolean asked =
                    now.reason().equals(WorkRun.RESULT_WAITS)
                                    && !then.reason().equals(WorkRun.RESULT_WAITS)
                            || now.reason().equals("NEXT_STEP_UNAVAILABLE") && !then.needsYou();
            if (asked) {
                if (!p.needsYou()) {
                    draft.progress.put(each.getKey(), p.attention(now.reason()));
                    kept = true;
                }
            } else if (then.reason().equals(WorkRun.RESULT_WAITS)
                    && !now.reason().equals(WorkRun.RESULT_WAITS)
                    && p.reason().equals(WorkRun.RESULT_WAITS)) {
                draft.progress.put(
                        each.getKey(),
                        now.needsYou()
                                ? p.attention(now.reason())
                                : new NextStep.Progress(
                                        p.rounds(), p.findings(), false, "NONE", p.answer()));
                kept = true;
            }
        }
        return kept ? draft.freeze() : settling;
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
        final Run before = Objects.requireNonNull(snapshot.runs().get(RunKeys.of(draft.original)));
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
                        accepted.startRefusal(),
                        accepted.claim(),
                        accepted.judged()));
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
    void tell(final Draft draft) {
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
                            rules.current(),
                            binding,
                            draft.progress,
                            draft.comment,
                            old.reviewAnyway(),
                            old.reworkComment(),
                            old.rework(),
                            build(old),
                            PlanChat.of(draft.original.plan(), null),
                            draft.original.plan() != null);
            draft.progress.putAll(next.progress());
            draft.unavailable.putAll(next.unavailable());
            targets.putAll(next.writes().issues());
            final List<String> ids = new ArrayList<>(old.following());
            for (final NextStep.Planned planned : next.tasks()) {
                final Offer offer = offer(planned, draft.story, draft.original.plan());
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
                            old.startRefusal(),
                            old.claim(),
                            old.judged()));
        }
        if (targets.equals(first.issues())) {
            return first;
        }
        return NextStep.writes(board, draft.story, targets);
    }

    NextStep.Result next(
            final Board board,
            final NextStep.Binding binding,
            final WorkEnds.Judgment judgment,
            final Map<String, NextStep.Progress> progress,
            final String comment,
            final NextStep.Build ended,
            final @Nullable String conversation,
            final boolean plan) {
        try {
            return NextStep.after(
                    board,
                    rules.current(),
                    binding,
                    judgment,
                    progress,
                    comment,
                    ended,
                    conversation,
                    plan);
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
                                    arguments.parameters(),
                                    arguments.lead(),
                                    arguments.again(),
                                    arguments.place(),
                                    arguments.subAgents())));
        }
        return changed ? draft.freeze() : run;
    }

    /**
     * The offer in another status; an offer not started that goes void owes back the issues it
     * took, as {@link Draft#unstartedEnd} says.
     */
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
                o.startRefusal(),
                status.equals("VOID") && o.status().equals("OFFERED")
                        ? Draft.unstartedEnd(o)
                        : o.claim(),
                o.judged());
    }

    static Offer withArguments(final Offer o, final WorkOrder.Task arguments) {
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
                o.startRefusal(),
                o.claim(),
                o.judged());
    }

    /**
     * The runs whose story the board lacks.
     *
     * @param snapshot the record
     * @param board the board
     * @return each run's id by its key
     */
    static Map<String, String> goneRuns(final Snapshot snapshot, final Board board) {
        final Map<String, String> gone = new LinkedHashMap<>();
        gone(snapshot, board).forEach(run -> gone.put(RunKeys.of(run), run.id()));
        return gone;
    }

    /**
     * The record without the runs told gone, each judged for itself, so a story saved later under
     * that id starts without one: a run whose save is in flight is settled by that save alone and
     * stays; one with a task at work stays and asks the person, since dropping it would leave the
     * task unstoppable; one whose offers not started took issues on the board stays, stopped, until
     * they are given back.
     *
     * @param snapshot the record
     * @param gone each gone run's id by its key
     * @return the record without those runs, the one given when none is dropped or changed
     */
    static Snapshot without(final Snapshot snapshot, final Map<String, String> gone) {
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        for (final Run run : snapshot.runs().values()) {
            if (!run.id().equals(gone.get(RunKeys.of(run))) || run.pending() != null) {
                continue;
            }
            if (!atWork(run).isEmpty()) {
                runs.put(RunKeys.of(run), MoveReactions.asking(run, issue -> true));
                continue;
            }
            final Run owing = owingBack(run);
            if (owing == null) {
                runs.remove(RunKeys.of(run));
            } else if (!owing.equals(run)) {
                runs.put(RunKeys.of(run), owing);
            }
        }
        return runs.equals(snapshot.runs())
                ? snapshot
                : snapshot.withRuns(snapshot.generation(), runs);
    }

    /** The tasks at work in a run. */
    static List<String> atWork(final Run run) {
        return run.offers().stream()
                .filter(o -> o.status().equals("STARTED"))
                .map(o -> String.valueOf(o.task()))
                .toList();
    }

    /**
     * The runs whose story is no longer on the board. A run of an issue of no story is keyed by its
     * issue, which no story holds: it is gone once the issue is.
     */
    private static List<Run> gone(final Snapshot snapshot, final Board board) {
        final java.util.Set<String> shown =
                board.stories().stream()
                        .map(org.fuin.porelo.planner.store.Story::id)
                        .collect(java.util.stream.Collectors.toSet());
        return snapshot.runs().values().stream()
                .filter(run -> !shown.contains(run.story()))
                .filter(run -> !run.ofNoStory() || board.issue(run.story()).isEmpty())
                .toList();
    }

    /**
     * A gone story's run as it stays while it owes back what its offers took: stopped, its offers
     * not started void and owing; null for a run that owes nothing, which goes. Only the give-back
     * moves those issues, so the run stays until it is written.
     */
    private static @Nullable Run owingBack(final Run run) {
        final Draft draft = new Draft(run);
        draft.stopped = true;
        draft.voidOffers();
        final boolean owes =
                draft.taken != null
                        || draft.offers.stream()
                                .map(Offer::claim)
                                .anyMatch(claim -> claim != null && claim.owedBack());
        return owes ? draft.freeze() : null;
    }

    /**
     * The record with one run replaced; a run whose save is in flight is refused as changed, so a
     * writer that would change it neither halts it nor passes its save.
     */
    static Snapshot replace(final Snapshot snapshot, final Run run) {
        final Run standing = snapshot.runs().get(RunKeys.of(run));
        if (standing != null && standing.pending() != null) {
            throw WorkRefusal.runChanged(run.story(), "The run's save is still in flight.");
        }
        return put(snapshot, run);
    }

    /**
     * The record with an order's new run in place of the run it replaces, which may stand under
     * another key: a run of no plan replaces one of an ended plan.
     *
     * @param snapshot the record
     * @param old the run replaced, or null for none
     * @param run the new run
     * @return the record
     */
    static Snapshot replace(final Snapshot snapshot, final @Nullable Run old, final Run run) {
        if (old == null || RunKeys.of(old).equals(RunKeys.of(run))) {
            return replace(snapshot, run);
        }
        if (old.pending() != null) {
            throw WorkRefusal.runChanged(run.story(), "The run's save is still in flight.");
        }
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        runs.remove(RunKeys.of(old));
        return replace(snapshot.withRuns(snapshot.generation(), runs), run)
                .withBuilds(IssueBuilds.after(snapshot.builds(), old, run));
    }

    /**
     * The record with one run put, a run whose save is in flight too: only a result's outcome asks
     * so, to end or make an ask of an issue, which the flight's settling keeps.
     */
    static Snapshot restated(final Snapshot snapshot, final Run run) {
        final Run standing = snapshot.runs().get(RunKeys.of(run));
        if (standing == null || standing.pending() == null) {
            throw new IllegalStateException(
                    "A run is put over its flight only where its save is in flight");
        }
        return put(snapshot, run);
    }

    /** Puts a run and keeps what its authors built as the last build of their issues. */
    private static Snapshot put(final Snapshot snapshot, final Run run) {
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        runs.put(RunKeys.of(run), run);
        if (snapshot.generation() == Long.MAX_VALUE) {
            throw WorkRefusal.invalidSettings();
        }
        return snapshot.withRuns(snapshot.generation() + 1, runs)
                .withBuilds(
                        IssueBuilds.after(
                                snapshot.builds(), snapshot.runs().get(RunKeys.of(run)), run))
                .withRefusedStarts(
                        RefusalCounts.after(
                                snapshot.refusedStarts(),
                                snapshot.runs().get(RunKeys.of(run)),
                                run));
    }

    /**
     * A new offer of a task of a run. Every new offer is made here, so each task of a plan's run is
     * given the sub-agents its lane has now, and each building one is told of its blockers.
     *
     * @param planned the task
     * @param story the run's story
     * @param plan the id of the run's plan, or null for a run in no plan
     * @return the offer
     */
    Offer offer(final NextStep.Planned planned, final String story, final @Nullable String plan) {
        final WorkOrder.Task task =
                withBlockers(
                        planned.task().withSubAgents(subAgents(planned.task(), plan)),
                        planned.rule().role(),
                        plan);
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

    /**
     * A building task told of its issues' blockers, whose links are gone once they are done while
     * an issue's own text may still say to wait for them.
     */
    private WorkOrder.Task withBlockers(
            final WorkOrder.Task task, final Role role, final @Nullable String plan) {
        if (!role.pushesWork()) {
            return task;
        }
        final @Nullable String words =
                BlockerWords.of(task.prompt(), task.issues(), store.board(), record.latest(), plan);
        if (words == null) {
            told.accept(
                    "The order of "
                            + String.join(", ", task.issues())
                            + " has no room left to name their blockers.");
            return task;
        }
        return words.isEmpty() ? task : task.closing(words);
    }

    /**
     * The sub-agents a task's lane has in its plan, 0 where none are set, or null for a task of no
     * lane: one of no plan, one over every repository, and one in the project's own repository
     * beside others where no agent is named for it.
     */
    private @Nullable Integer subAgents(final WorkOrder.Task task, final @Nullable String plan) {
        final String repository = task.repository();
        final Role role = task.role();
        if (plan == null
                || repository.isBlank()
                || role != null && role.workspace() == Role.Workspace.ALL_REPOSITORIES) {
            return null;
        }
        // A plan this very write begins is not kept yet, and has no sub-agents set.
        final @Nullable Plan now = plans.apply(plan);
        final boolean owned = now != null && now.bounds().owners().containsKey(repository);
        final List<org.fuin.porelo.planner.store.ProjectRepository> all =
                store.board().repositories();
        if (!owned && all.size() > 1 && all.getFirst().name().equals(repository)) {
            return null;
        }
        return now == null
                ? 0
                : now.inputs().subAgents().getOrDefault(now.bounds().laneOf(repository), 0);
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
                                                        i.waitsOn())
                                                .withTokens(i.tokens())
                                                .withPlan(i.plan())
                                                .withNames(i.names()))
                        .toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                List.of(),
                board.takes());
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
