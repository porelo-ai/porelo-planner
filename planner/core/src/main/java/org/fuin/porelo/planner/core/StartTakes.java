package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.WorkRun.Mark;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.plan.PlanMark;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes.Take;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The take of an offer's issues right before its Start: those standing in a state its rule takes
 * from move to its working state by one write checked against the versions read just before, marked
 * on the record as a run's save is and written holding no lock, and the take is kept on the offer.
 * An issue already in the working state that no take of the run holds is another planner's, so the
 * offer is voided quietly and never started. A plan's offer starts only issues whose field {@code
 * Plan} names this planner's host and the plan, whatever state they stand in.
 */
final class StartTakes {

    /** How often a take refused for a change is judged again on the items read anew. */
    private static final int RETRIES = 1;

    private final PlanningStore store;
    private final ProjectRules rules;
    private final Record record;
    private final CommandQueue queue;
    private final @Nullable Supplier<String> host;
    private final Consumer<Draft> told;

    /**
     * The takes of one planner.
     *
     * @param store the planning store
     * @param rules the project's work rules
     * @param record the work record
     * @param queue the project's command queue
     * @param host gives this planner's host id, which fails when the id cannot be read; null for a
     *     planner that keeps no plans, whose plan's offers then start nothing
     * @param told takes a saved run whose issues ask the person, to say why
     */
    StartTakes(
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final CommandQueue queue,
            final @Nullable Supplier<String> host,
            final Consumer<Draft> told) {
        this.told = told;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.queue = queue;
        this.host = host;
    }

    /** The judgment of a take on the board as read. */
    private sealed interface Judged {
        /** Nothing is the take's: the offer starts as it waits. */
        record Free() implements Judged {}

        /** The board was read with faults and lacks an issue: the take waits for a whole read. */
        record Unread(String issue) implements Judged {}

        /** A take of the run owed back still holds an issue: the offer waits for the give-back. */
        record Owed(String issue) implements Judged {}

        /** Another planner holds the issues named. */
        record Anothers(List<String> issues) implements Judged {}

        /** The issues to move, each with the state it stands in, and the writes that move them. */
        record Move(Map<String, String> from, Writes writes) implements Judged {}

        /**
         * An issue of a plan's offer stands in a state its rule neither takes from nor works in,
         * moved there by hand: the plan never starts it.
         */
        record Moved(String issue, String state) implements Judged {}

        /**
         * An issue of a plan's offer whose field {@code Plan} does not name this host and the plan:
         * cleared or written over by hand, or another planner's plan holds it. The plan never
         * starts it.
         *
         * @param issue the issue
         * @param field the field's text, null when it is empty
         */
        record Unmarked(String issue, @Nullable String field) implements Judged {}

        /**
         * An item the offer's Start was judged on changed since, and the offer does not stand on
         * the board any more.
         *
         * @param why one line why
         * @param again the offer's issues the run offers again by itself once each is free
         * @param asks the offer's issues nothing offers again, which ask the person
         */
        record Stale(String why, List<String> again, List<String> asks) implements Judged {}
    }

    /** An offer as the record holds it, with its run. */
    private record Found(Run run, Offer offer) {}

    Take take(final String offer) {
        for (int round = 0; ; round++) {
            final Found found = find(record.latest(), offer);
            if (found == null) {
                return new Take.Lost("its offer is no longer in the record");
            }
            if (!found.offer().status().equals("OFFERED")) {
                return new Take.Lost("its offer is " + found.offer().status());
            }
            final Run run = found.run();
            if (run.stopped() || run.halted()) {
                return new Take.Lost("its run is " + (run.stopped() ? "stopped" : "halted"));
            }
            final Claim claim = found.offer().claim();
            if (claim != null) {
                // A take owed back waits until it is given back, and is then taken anew.
                if (claim.owedBack()) {
                    return new Take.Later("its take is owed back");
                }
                if (!claim.startSent()) {
                    final Board now = store.board();
                    // An issue held by a take carried from an earlier run is not in this claim.
                    final List<String> moved =
                            Stream.concat(
                                            claim.from().keySet().stream()
                                                    .filter(id -> !Takes.stands(claim, now, id)),
                                            Takes.anothers(now, run.offers(), found.offer())
                                                    .keySet()
                                                    .stream())
                                    .distinct()
                                    .toList();
                    if (!moved.isEmpty()) {
                        // Moved again since the take, by a person or another planner: what is
                        // left of the take is owed back, and the offer never starts.
                        voidOwing(offer, claim);
                        return new Take.Lost(
                                String.join(", ", moved) + " was moved since the take");
                    }
                }
                return new Take.Taken(claim.startSent(), false);
            }
            if (run.pending() != null) {
                return new Take.Later("a save of its run is in flight");
            }
            final @Nullable String own;
            try {
                own = run.plan() == null || host == null ? null : host.get();
            } catch (final RuntimeException unread) {
                return new Take.Later("this planner's host id is not read: " + unread.getMessage());
            }
            final Board board = store.board();
            final Judged judged = judge(board, rules.current(), run, found.offer(), own);
            switch (judged) {
                case Judged.Free free -> {
                    return new Take.Free();
                }
                case Judged.Unread unread -> {
                    return new Take.Later(
                            unread.issue() + " is missing from a board read with faults");
                }
                case Judged.Owed owed -> {
                    return new Take.Later(owed.issue() + " waits to be given back");
                }
                case Judged.Anothers anothers -> {
                    lose(offer, null, left(board, run, found.offer(), own));
                    return new Take.Lost(lost(anothers.issues()));
                }
                case Judged.Moved moved -> {
                    lose(offer, null, left(board, run, found.offer(), own));
                    return new Take.Lost(
                            moved.issue() + " was moved to " + moved.state() + " outside the plan");
                }
                case Judged.Unmarked unmarked -> {
                    lose(offer, null, left(board, run, found.offer(), own));
                    final @Nullable String field = unmarked.field();
                    return new Take.Lost(
                            unmarked.issue()
                                    + "'s Plan field "
                                    + (field == null ? "is empty" : "names " + field)
                                    + ", not this plan");
                }
                case Judged.Stale stale -> {
                    lose(offer, stale, stale.again());
                    return new Take.Lost(stale.why());
                }
                case Judged.Move move -> {
                    final Take take = write(RunKeys.of(run), offer, board, move);
                    if (take != null) {
                        return take;
                    }
                    if (round >= RETRIES) {
                        return new Take.Later("its issues changed under each take");
                    }
                }
            }
        }
    }

    /**
     * Judges which of the offer's issues the take moves: each in a state its rule takes from; one
     * in its working state that a take of the run holds stays as it is, one a take owed back holds
     * waits for its give-back, one no take holds is another planner's. An issue in any other state
     * is lost to a plan's offer, as moved by hand out of the plan's reach; outside a plan it is
     * left, with a binding of no issue, to the judgment of the start's report, as before any take.
     * A plan's offer is lost first for any issue whose field {@code Plan} does not name this host
     * and the plan, whatever its state. An offer of a Start whose story, issues or blockers changed
     * since it was judged is first judged anew.
     *
     * @param host this planner's host id; null outside a plan, or for a planner that keeps no plans
     */
    private static Judged judge(
            final Board board,
            final Work work,
            final Run run,
            final Offer offer,
            final @Nullable String host) {
        final NextStep.Binding binding = offer.binding();
        if (binding.issues().isEmpty()) {
            return new Judged.Free();
        }
        final Judged anew = anew(NoStoryRuns.with(board, run), work, run, offer);
        if (anew != null) {
            return anew;
        }
        final Map<String, String> from = new LinkedHashMap<>();
        final List<String> anothers = new ArrayList<>();
        for (final String id : binding.issues()) {
            final Issue issue = board.issue(id).orElse(null);
            if (issue == null) {
                return board.faults().isEmpty() ? new Judged.Free() : new Judged.Unread(id);
            }
            final @Nullable String plan = run.plan();
            if (plan != null && (host == null || !marked(board, issue, host, plan))) {
                return new Judged.Unmarked(id, issue.plan());
            }
            if (binding.rule().from().contains(issue.state())) {
                from.put(id, issue.state());
            } else if (issue.state().equals(binding.state())) {
                if (Takes.owed(board, run.offers(), id)) {
                    return new Judged.Owed(id);
                }
                if (!Takes.held(board, run.offers(), id)) {
                    anothers.add(id);
                }
            } else if (run.plan() != null) {
                // A plan starts only what its rule takes from; an issue moved by hand elsewhere
                // is someone else's now.
                return new Judged.Moved(id, issue.state());
            } else {
                return new Judged.Free();
            }
        }
        if (!anothers.isEmpty()) {
            return new Judged.Anothers(anothers);
        }
        if (from.isEmpty()) {
            return new Judged.Free();
        }
        try {
            return new Judged.Move(from, NextStep.started(board, run.offers(), binding));
        } catch (final WorkRefusal refused) {
            // The start's report judges such an offer as it did before any take.
            return new Judged.Free();
        }
    }

    /**
     * Judges an offer of a Start anew where an item it was judged on changed: each issue must still
     * be the story's, an agent's, in a state its rule takes from or works in, and held back by
     * nothing but an issue before it in the same task.
     *
     * @return why the offer does not stand, or null where it does or nothing changed
     */
    private static @Nullable Judged anew(
            final Board board, final Work work, final Run run, final Offer offer) {
        if (offer.judged().entrySet().stream()
                .allMatch(each -> stands(board, run.story(), each.getKey(), each.getValue()))) {
            return null;
        }
        final NextStep.Binding binding = offer.binding();
        final boolean warned = NextStep.heldStory(board, run.story(), binding.issues()).isPresent();
        final List<String> left = new ArrayList<>();
        final List<String> gone = new ArrayList<>();
        final List<String> why = new ArrayList<>();
        for (final String id : binding.issues()) {
            final Issue issue = board.issue(id).orElse(null);
            if (issue == null && !board.faults().isEmpty()) {
                return new Judged.Unread(id);
            }
            final boolean ready = issue != null && binding.rule().from().contains(issue.state());
            if (issue == null || !NextStep.owns(board, run.offers(), binding, id)) {
                why.add(id + " left the story");
            } else if (issue.worker() == Worker.MANUAL) {
                why.add(id + " is worked by a person");
                gone.add(id);
            } else if (ready) {
                left.add(id);
                if (warned
                        || WorkProposal.free(
                                        board,
                                        work,
                                        binding.state(),
                                        List.of(SharedTask.within(run, binding.issues(), issue)),
                                        null)
                                .isEmpty()) {
                    why.add(id + " is held back");
                }
            } else if (!issue.state().equals(binding.state())) {
                why.add(id + " was moved to " + issue.state());
                gone.add(id);
            }
        }
        if (why.isEmpty()) {
            return null;
        }
        final String said = String.join(", ", why) + " since the start was judged";
        if (left.isEmpty()) {
            // A plan shows such an issue as worked elsewhere; a person's own start would vanish.
            return new Judged.Stale(said, List.of(), run.plan() == null ? gone : List.of());
        }
        return StartAcceptance.building(board, work, run.to()) == null
                ? new Judged.Stale(said, List.of(), left)
                : new Judged.Stale(said, left, List.of());
    }

    /** Whether an item stands at the version a Start was judged on. */
    private static boolean stands(
            final Board board, final String story, final String id, final String version) {
        return (id.equals(story)
                        ? board.story(id).map(Story::version)
                        : board.issue(id).map(Issue::version))
                .filter(now -> now.value().equals(version))
                .isPresent();
    }

    /**
     * Whether an issue's field {@code Plan} names this host and the plan; a step's empty field
     * counts as its parent's, as the step is a part of that issue.
     */
    private static boolean marked(
            final Board board, final Issue issue, final String host, final String plan) {
        final @Nullable PlanMark own = PlanMark.of(issue.plan());
        if (own != null || issue.plan() != null) {
            return own != null && own.names(host, plan);
        }
        final @Nullable String parent = issue.parent();
        final @Nullable Issue of = parent == null ? null : board.issue(parent).orElse(null);
        final @Nullable PlanMark its = of == null ? null : PlanMark.of(of.plan());
        return its != null && its.names(host, plan);
    }

    /**
     * Writes a take: marked on the record, written holding no lock, settled in a short step.
     * Answers null where a change refused it before writing, to be judged again on a fresh read.
     */
    private @Nullable Take write(
            final String story, final String offer, final Board board, final Judged.Move move) {
        final String id = UUID.randomUUID().toString();
        final CommandGroup group =
                RunCommands.group(
                        id,
                        true,
                        move.writes().landed(board),
                        Basis.of(board),
                        Recheck.none(),
                        board);
        final PendingSave pending = PendingSave.of(id, move.writes()).taking(offer, move.from());
        final Mark mark;
        try {
            mark =
                    RunSaves.markedIn(
                            queue.place(group),
                            () -> record.mark(id, now -> marked(now, story, offer, pending)));
        } catch (final WorkRefusal changed) {
            return new Take.Later(String.valueOf(changed.getMessage()));
        }
        final CommandOutcome outcome;
        try {
            outcome = queue.submit(group);
        } catch (final RuntimeException | Error thrown) {
            throw RunSaves.settledAfter(thrown, () -> halt(mark, story, offer, thrown));
        }
        switch (outcome) {
            case CommandOutcome.Done done -> {
                final Board after = done.board() != null ? done.board() : store.board();
                final Map<String, String> marks = new LinkedHashMap<>();
                for (final String moved : move.from().keySet()) {
                    after.issue(moved).map(Takes::mark).ifPresent(taken -> marks.put(moved, taken));
                }
                final Claim claim = Claim.taken(move.from()).marked(marks);
                record.saved(mark, now -> settled(now, story, pending, offer, claim, null));
                return new Take.Taken(false, true);
            }
            case CommandOutcome.Refused refused -> {
                final Throwable cause = refused.cause();
                if (refused.mayHaveWritten() || !(cause instanceof StoreException unwritten)) {
                    throw RunSaves.settledAfter(cause, () -> halt(mark, story, offer, cause));
                }
                final boolean changed =
                        unwritten instanceof StoreException.Changed
                                || unwritten instanceof StoreException.StaleRevision;
                if (!refused.done().isEmpty()) {
                    // Taken in part: the items written are this take's, owed back at once, and
                    // the offer is never started; an item refused for another's change is lost.
                    final Map<String, String> part = new LinkedHashMap<>();
                    for (final Command command : refused.done()) {
                        final String target = target(command);
                        final String came = move.from().get(target);
                        if (came != null) {
                            part.put(target, came);
                        }
                    }
                    final Board after = store.board();
                    final Map<String, String> marks = new LinkedHashMap<>();
                    part.keySet()
                            .forEach(
                                    moved ->
                                            after.issue(moved)
                                                    .map(Takes::mark)
                                                    .ifPresent(taken -> marks.put(moved, taken)));
                    record.saved(
                            mark,
                            now ->
                                    settled(
                                            now,
                                            story,
                                            pending,
                                            offer,
                                            part.isEmpty()
                                                    ? null
                                                    : Claim.taken(part).marked(marks).owed(),
                                            "VOID"));
                    return new Take.Lost(
                            changed
                                    ? lost(List.of(target(refused.refused())))
                                    : "its take was written in part: " + unwritten.getMessage());
                }
                record.outcome(mark, now -> settled(now, story, pending, offer, null, null));
                return changed ? null : new Take.Later(String.valueOf(unwritten.getMessage()));
            }
            case CommandOutcome.Held held -> {
                if (held.mayHaveWritten()) {
                    final StoreException partly = SaveOutcomes.heldInPart(held);
                    throw RunSaves.settledAfter(partly, () -> halt(mark, story, offer, partly));
                }
                record.outcome(mark, now -> settled(now, story, pending, offer, null, null));
                return new Take.Later(held.why());
            }
        }
    }

    private static String target(final Command command) {
        return command instanceof Command.Write write ? write.target() : "";
    }

    /**
     * Keeps on its offer a take whose save a stop cut off and that is found written. An issue that
     * left the working state since is marked as moved, so the take is given up before any start.
     */
    static void found(final Draft draft, final PendingSave.Taking take, final Board board) {
        for (final Offer each : List.copyOf(draft.offers)) {
            if (!each.id().equals(take.offer())) {
                continue;
            }
            final Map<String, String> marks = new LinkedHashMap<>();
            for (final String id : take.from().keySet()) {
                final @Nullable Issue now = board.issue(id).orElse(null);
                final @Nullable String mark =
                        now == null
                                ? null
                                : now.state().equals(each.binding().state())
                                        ? Takes.mark(now)
                                        : "moved before the planner read it";
                if (mark != null) {
                    marks.put(id, mark);
                }
            }
            draft.set(each.withClaim(Claim.taken(take.from()).marked(marks)));
        }
    }

    /** The record with the take marked on its run; refused where the offer no longer waits. */
    private static Snapshot marked(
            final Snapshot now, final String story, final String offer, final PendingSave pending) {
        final Found found = find(now, offer);
        if (found == null
                || !RunKeys.of(found.run()).equals(story)
                || found.run().pending() != null
                || found.run().stopped()
                || found.run().halted()
                || !found.offer().status().equals("OFFERED")
                || found.offer().claim() != null) {
            throw WorkRefusal.runChanged(
                    RunKeys.story(story), "The offer no longer waits for its take.");
        }
        final Draft draft = new Draft(found.run());
        draft.pending = pending;
        return RunSaves.replace(now, draft.freeze());
    }

    /**
     * The record with the take's mark settled: the offer keeps the claim given and, where a status
     * is given, takes it.
     */
    private static Snapshot settled(
            final Snapshot now,
            final String story,
            final PendingSave pending,
            final String offer,
            final @Nullable Claim claim,
            final @Nullable String status) {
        final Run standing = now.runs().get(story);
        if (standing == null || !pending.equals(standing.pending())) {
            throw new IllegalStateException("The run's mark is not this take's");
        }
        final Draft draft = new Draft(standing);
        draft.pending = null;
        for (final Offer each : List.copyOf(draft.offers)) {
            if (each.id().equals(offer)) {
                final Offer kept = status == null ? each : RunSaves.withStatus(each, status);
                draft.set(claim == null ? kept : kept.withClaim(claim));
            }
        }
        return RunSaves.restated(now, draft.freeze());
    }

    /**
     * Halts the run after a take that may have written: its issues ask the person, as after a save
     * that may have written, and the store's refusal stands on the offer.
     */
    private void halt(
            final Mark mark, final String story, final String offer, final Throwable why) {
        record.outcome(
                mark,
                now -> {
                    final Run standing = now.runs().get(story);
                    if (standing == null) {
                        throw new IllegalStateException("The run's mark is not this take's");
                    }
                    final Draft draft = new Draft(standing);
                    draft.pending = null;
                    draft.halted = true;
                    draft.voidOffers();
                    draft.progress.replaceAll((id, p) -> p.attention("SAVE_REFUSED"));
                    for (final Offer each : List.copyOf(draft.offers)) {
                        if (each.id().equals(offer) && why instanceof RuntimeException refused) {
                            draft.set(failed(each, SaveFailure.of(refused)));
                        }
                    }
                    return RunSaves.restated(now, draft.freeze());
                });
    }

    private static Offer failed(final Offer o, final SaveFailure failure) {
        return new Offer(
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
                failure,
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal(),
                o.claim(),
                o.judged());
    }

    /**
     * The issues of a plan's building offer that are still the plan's to start, where another of
     * its issues is not: each stands where the rule takes from and its mark names the plan. They
     * wait in the run from then on, each for a task of its own.
     */
    private List<String> left(
            final Board board, final Run run, final Offer offer, final @Nullable String host) {
        final @Nullable String plan = run.plan();
        if (plan == null
                || host == null
                || !offer.binding().state().equals(run.to())
                || StartAcceptance.building(board, rules.current(), run.to()) == null) {
            return List.of();
        }
        return offer.binding().issues().stream()
                .filter(
                        id ->
                                board.issue(id)
                                        .filter(
                                                issue ->
                                                        offer.binding()
                                                                        .rule()
                                                                        .from()
                                                                        .contains(issue.state())
                                                                && marked(board, issue, host, plan))
                                        .isPresent())
                .toList();
    }

    /**
     * Voids an offer that never starts. One lost to another's work asks nobody. One whose Start no
     * longer fits keeps why as the planner's own refusal, and its issues are offered again by the
     * run once free, or ask the person, who can then start them again.
     *
     * @param stale why the Start no longer fits, or null for an offer lost to another's work
     * @param again the offer's issues the run holds back, to offer each again once it is free
     */
    private void lose(
            final String offer, final Judged.@Nullable Stale stale, final List<String> again) {
        final List<Draft> lost = new ArrayList<>();
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Found found = find(snapshot, offer);
                    if (found == null
                            || found.run().pending() != null
                            || !found.offer().status().equals("OFFERED")
                            || found.offer().claim() != null) {
                        return false;
                    }
                    final Draft draft = new Draft(found.run());
                    final Offer voided = RunSaves.withStatus(found.offer(), "VOID");
                    if (stale == null) {
                        draft.set(voided);
                    } else {
                        draft.set(
                                notStarted(
                                        voided,
                                        StartRefusal.clipped(
                                                OfferStarts.NOT_STARTED, Map.of(), stale.why())));
                        StageResults.unavailable(
                                draft, stale.asks(), "its start was not made: " + stale.why());
                    }
                    again.stream()
                            .filter(id -> !draft.heldBack.contains(id))
                            .forEach(draft.heldBack::add);
                    session.write(RunSaves.replace(snapshot, draft.freeze()));
                    lost.add(draft);
                    return true;
                });
        lost.forEach(told);
    }

    /** The offer with the planner's own words why it was not started. */
    static Offer notStarted(final Offer o, final StartRefusal why) {
        return new Offer(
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
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                why,
                o.claim(),
                o.judged());
    }

    /**
     * Keeps that the offer's Start is sent now; false where its take is not standing or its run's
     * save is in flight, so the Start waits.
     */
    boolean sent(final String offer, final @Nullable Instant releaseEnd) {
        return Boolean.TRUE.equals(
                record.locked(
                        session -> {
                            final Snapshot snapshot = session.read();
                            final Found found = find(snapshot, offer);
                            if (found == null) {
                                // An offer no run holds took nothing; its Start goes on.
                                return true;
                            }
                            final Claim claim = found.offer().claim();
                            if (claim == null || claim.startSent()) {
                                return true;
                            }
                            if (claim.owedBack()
                                    || found.run().pending() != null
                                    || !found.offer().status().equals("OFFERED")) {
                                return false;
                            }
                            final Draft draft = new Draft(found.run());
                            draft.set(found.offer().withClaim(claim.sent()));
                            session.write(
                                    RunSaves.replace(
                                            snapshot, released(draft.freeze(), releaseEnd)));
                            return true;
                        }));
    }

    /**
     * Keeps on the offer's run the end of a release a pass read; false while its save is in flight.
     */
    boolean releaseSeen(final String offer, final Instant end) {
        return Boolean.TRUE.equals(
                record.locked(
                        session -> {
                            final Snapshot snapshot = session.read();
                            final Found found = find(snapshot, offer);
                            if (found == null) {
                                return true;
                            }
                            final Run kept = released(found.run(), end);
                            if (kept.equals(found.run())) {
                                return true;
                            }
                            if (found.run().pending() != null) {
                                return false;
                            }
                            session.write(RunSaves.replace(snapshot, kept));
                            return true;
                        }));
    }

    /** The release end the offer's run keeps, or null for none. */
    @Nullable Instant releaseEnd(final String offer) {
        final Found found = find(record.latest(), offer);
        final @Nullable String kept = found == null ? null : found.run().lastReleaseEnd();
        return kept == null ? null : Instant.parse(kept);
    }

    /** The run with the later of the release end it keeps and [seen]. */
    private static Run released(final Run run, final @Nullable Instant seen) {
        final @Nullable String kept = run.lastReleaseEnd();
        if (seen == null || kept != null && !Instant.parse(kept).isBefore(seen)) {
            return run;
        }
        return run.withLastReleaseEnd(seen.toString());
    }

    /**
     * Keeps that the offer's Start made no task, so a restart starts it again instead of asking;
     * nothing where its take is not sent. Whether the record says so, false while its run's save is
     * in flight.
     */
    boolean unsent(final String offer) {
        return Boolean.TRUE.equals(
                record.locked(
                        session -> {
                            final Snapshot snapshot = session.read();
                            final Found found = find(snapshot, offer);
                            final Claim claim = found == null ? null : found.offer().claim();
                            if (found == null || claim == null || !claim.startSent()) {
                                return true;
                            }
                            if (found.run().pending() != null) {
                                return false;
                            }
                            final Draft draft = new Draft(found.run());
                            draft.set(found.offer().withClaim(claim.unsent()));
                            session.write(RunSaves.replace(snapshot, draft.freeze()));
                            return true;
                        }));
    }

    /**
     * Voids an offer whose take was moved again since, quietly, and owes back what is left of it;
     * nothing where the offer or its take changed meanwhile.
     */
    private void voidOwing(final String offer, final Claim claim) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Found found = find(snapshot, offer);
                    if (found == null
                            || found.run().pending() != null
                            || !found.offer().status().equals("OFFERED")
                            || !claim.equals(found.offer().claim())) {
                        return false;
                    }
                    final Draft draft = new Draft(found.run());
                    draft.set(RunSaves.withStatus(found.offer(), "VOID").withClaim(claim.owed()));
                    session.write(RunSaves.replace(snapshot, draft.freeze()));
                    return true;
                });
    }

    /** Keeps that the offer's take is owed back; nothing where it took nothing or owes already. */
    void owe(final String offer) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Found found = find(snapshot, offer);
                    final Claim claim = found == null ? null : found.offer().claim();
                    if (found == null
                            || claim == null
                            || claim.owedBack()
                            || found.run().pending() != null) {
                        return false;
                    }
                    final Draft draft = new Draft(found.run());
                    draft.set(found.offer().withClaim(claim.owed()));
                    session.write(RunSaves.replace(snapshot, draft.freeze()));
                    return true;
                });
    }

    private static @Nullable Found find(final Snapshot snapshot, final String offer) {
        for (final Run run : snapshot.runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    return new Found(run, each);
                }
            }
        }
        return null;
    }

    /** Why an offer lost its issues to another planner. */
    private static String lost(final List<String> issues) {
        return "another planner took " + String.join(", ", issues) + " first";
    }
}
