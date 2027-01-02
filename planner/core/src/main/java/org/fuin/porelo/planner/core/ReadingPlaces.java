package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.WorkRun.PlaceOutcome;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.plan.PlanMark;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Started;
import org.fuin.porelo.planner.core.work.Waits;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/** Reads the places an issue's work is kept at, and offers the step each read asks for. */
final class ReadingPlaces {

    /** A name as Porelo's contract gives one, such as a reason an answer is incomplete. */
    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("[A-Z][A-Za-z]{0,63}");

    private final PlanningStore store;
    private final ProjectRules rules;
    private final Record record;
    private final java.util.function.Consumer<String> told;
    private final RunParts parts;
    private final UnaryOperator<Set<String>> ended;

    ReadingPlaces(
            final RunParts parts,
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final java.util.function.Consumer<String> told,
            final UnaryOperator<Set<String>> ended) {
        this.parts = parts;
        this.ended = ended;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.told = told;
    }

    /**
     * The tasks started for the offers of every run, read without waiting for a save in flight.
     *
     * @return each task, in its run's order
     */
    List<Started> started() {
        final List<Started> started = new ArrayList<>();
        final Map<String, Run> runs = record.latest().runs();
        // Only a place a run started by hand works at is judged on the board.
        final Board board =
                runs.values().stream()
                                .anyMatch(
                                        r ->
                                                r.places().values().stream()
                                                        .anyMatch(p -> p.again() != null))
                        ? NoStoryRuns.with(store.board(), runs.values())
                        : null;
        for (final Run run : runs.values()) {
            for (final Offer offer : run.offers()) {
                final String task = offer.task();
                if (task != null) {
                    started.add(
                            new Started(
                                    task,
                                    offer.since() == null ? run.since() : offer.since(),
                                    atWork(run, offer, board),
                                    offer.containerId(),
                                    offer.id()));
                }
            }
        }
        return started;
    }

    /**
     * Whether an offer of a run is at work: started, or the ended author's offer whose task the
     * person started again by hand at the place its work still waits at, until that run ends.
     *
     * @param run the run
     * @param offer an offer of the run
     * @param board the board the issue's place is judged on, or null for a bound unchecked against
     *     it
     * @return true while it works
     */
    static boolean atWork(final Run run, final Offer offer, final @Nullable Board board) {
        if (offer.status().equals("STARTED")) {
            return true;
        }
        final String task = offer.task();
        return task != null
                && run.places().entrySet().stream()
                        .anyMatch(
                                e ->
                                        ReportIntake.kept(e.getValue(), offer, task)
                                                && againAt(run, e.getKey(), board));
    }

    /**
     * Whether the person's run started by hand in the task of an issue's kept place works there:
     * the run is neither stopped nor halted, and the issue's work still waits where its author's
     * end left it.
     *
     * @param run the run
     * @param issue the issue
     * @param board the board the issue's place is judged on, or null for a bound unchecked against
     *     it
     * @return true while that run works
     */
    static boolean againAt(final Run run, final String issue, final @Nullable Board board) {
        final IssuePlace kept = run.places().get(issue);
        return kept != null
                && kept.again() != null
                && !run.stopped()
                && !run.halted()
                && (board == null
                        ? ReportIntake.stillRead(run.offers(), kept)
                        : stillWaits(board, run, issue));
    }

    /**
     * The issues whose work still waits at a kept place, read without waiting for a save in flight:
     * never one moved on from where its author's end left it, nor one an offer of its run binds.
     *
     * @return each such issue with its place
     */
    List<Waits> waiting() {
        final List<Waits> waiting = new ArrayList<>();
        final Map<String, Run> runs = record.latest().runs();
        if (runs.values().stream().allMatch(r -> r.places().isEmpty())) {
            return waiting;
        }
        final Board board = NoStoryRuns.with(store.board(), runs.values());
        for (final Run run : runs.values()) {
            run.places()
                    .forEach(
                            (issue, kept) -> {
                                final Offer bound = ReportIntake.bound(run.offers(), kept);
                                if (placeWaits(board, run, issue)) {
                                    waiting.add(
                                            new Waits(
                                                    RunKeys.of(run),
                                                    issue,
                                                    kept,
                                                    bound == null ? null : bound.containerId(),
                                                    bound == null ? null : bound.since()));
                                }
                            });
        }
        return waiting;
    }

    /**
     * Whether an issue's work waits at the place its run keeps: the run neither stopped nor halted,
     * and the work still waiting there as {@link #waiting()} reads it.
     *
     * @param board the board the issue's place is judged on
     * @param run the run
     * @param issue the issue
     * @return true while the work waits at its kept place
     */
    static boolean placeWaits(final Board board, final Run run, final String issue) {
        return !run.stopped() && !run.halted() && stillWaits(board, run, issue);
    }

    /**
     * Whether an issue's work still waits at the place its run keeps: kept there, not yet past its
     * place, bound by no offer of its run, and standing where its author left it.
     */
    static boolean stillWaits(final Board board, final Run run, final String issue) {
        final IssuePlace kept = run.places().get(issue);
        if (kept == null
                || !ReportIntake.stillRead(run.offers(), kept)
                || bindsIssueAtWork(run, issue)) {
            return false;
        }
        final Offer bound = ReportIntake.bound(run.offers(), kept);
        return bound == null || standsWhereLeft(board, bound, issue);
    }

    /**
     * Ends the stop of each issue that asks the person because what is open at its place could not
     * be read, once its work no longer waits there: moved on by hand, bound by an offer of its run,
     * or its place given up. A stop for any other reason stands; a stopped or halted run and one
     * whose save is in flight are left as they are.
     *
     * @return the stories whose runs changed, none when nothing did
     */
    Set<String> placesLeft() {
        // The first check reads the last settled generation, which waits for no save: with no stop
        // that asks about an unread place the watch has nothing to write and takes no lock.
        if (noUnreadStop(record.latest())) {
            return Set.of();
        }
        final java.util.concurrent.atomic.AtomicReference<Set<String>> ended =
                new java.util.concurrent.atomic.AtomicReference<>(Set.of());
        // Something to write: the lock is tried and never waited for. A held lock leaves the round
        // to the next tick, and a stop that ends one tick later harms nothing.
        record.tryLocked(
                session -> {
                    final Snapshot snapshot = parts.saves.read(session);
                    if (noUnreadStop(snapshot)) {
                        return Boolean.FALSE;
                    }
                    final Board board = NoStoryRuns.with(store.board(), snapshot.runs().values());
                    Snapshot next = snapshot;
                    final Set<String> stories = new LinkedHashSet<>();
                    for (final Run run : snapshot.runs().values()) {
                        if (run.pending() != null || run.stopped() || run.halted()) {
                            continue;
                        }
                        final Draft draft = new Draft(run);
                        for (final Map.Entry<String, NextStep.Progress> entry :
                                run.issues().entrySet()) {
                            final NextStep.Progress p = entry.getValue();
                            if (unreadStop(p)
                                    && !stillWaits(board, run, entry.getKey())
                                    && !BuildStarts.decides(snapshot, run, entry.getKey())) {
                                draft.progress.put(
                                        entry.getKey(),
                                        new NextStep.Progress(
                                                p.rounds(),
                                                p.findings(),
                                                false,
                                                "NONE",
                                                p.answer()));
                            }
                        }
                        if (!draft.progress.equals(run.issues())) {
                            next = RunSaves.replace(next, draft.freeze());
                            stories.add(run.story());
                        }
                    }
                    if (next != snapshot) {
                        session.write(next);
                    }
                    ended.set(Set.copyOf(stories));
                    return Boolean.TRUE;
                });
        return Objects.requireNonNull(ended.get());
    }

    /** Whether no issue of any run asks the person because its place could not be read. */
    static boolean noUnreadStop(final Snapshot snapshot) {
        return snapshot.runs().values().stream()
                .noneMatch(r -> r.issues().values().stream().anyMatch(ReadingPlaces::unreadStop));
    }

    /** Whether an issue asks the person only because its place could not be read. */
    private static boolean unreadStop(final NextStep.Progress progress) {
        return progress.needsYou() && progress.reason().equals(WorkRun.PLACE_UNREADABLE);
    }

    /**
     * The offers of a run made without any request of the window's, which may wait for the planner
     * to start them, unchecked against the board: an author's rework at its kept place or a
     * reviewer there, or the building work of an issue its Start held back, following no end; never
     * an order's own offers, nor an end's. What the window is given is {@link #placeStarts(Run,
     * Board, Work)}; this answers at most as much, for a bound.
     *
     * @param run the run
     * @return those offers, none for a stopped or halted run
     */
    static List<Offered> placeStarts(final Run run) {
        if (run.stopped() || run.halted()) {
            return List.of();
        }
        return run.offers().stream()
                .filter(
                        o ->
                                o.status().equals("OFFERED")
                                        && run.placeOffers().contains(o.id())
                                        && (o.arguments().place() != null
                                                        && (o.arguments().atAnothersWork()
                                                                || o.arguments().again()
                                                                        && (o.arguments()
                                                                                                .place()
                                                                                                .gatePush()
                                                                                        != null
                                                                                || o.arguments()
                                                                                                .place()
                                                                                                .ownPullRequest()
                                                                                        != null))
                                                || freedOffer(run, o)))
                .map(o -> new Offered(o.id(), o.arguments()))
                .toList();
    }

    /**
     * The offers of a run the planner starts without the person, as {@link #placeStarts(Run)}
     * answers them, a freed issue's building work only while its issue is still free to be built on
     * the board as it stands: one whose blocker went back to rework, or that was moved or became a
     * person's since, waits, and is served again once it is free again.
     *
     * @param run the run
     * @param board the board as it stands
     * @param work the project's work rules
     * @return those offers, none for a stopped or halted run
     */
    static List<Offered> placeStarts(final Run run, final Board shown, final Work work) {
        final List<Offered> starts = placeStarts(run);
        if (starts.isEmpty()) {
            return starts;
        }
        // An issue of no story is free as its run's own story is, which the board lacks.
        final Board board = NoStoryRuns.with(shown, run);
        return starts.stream()
                .filter(
                        o ->
                                o.task().place() != null
                                        || freeable(board, work, run, o.task().issues().getFirst()))
                .toList();
    }

    /**
     * Whether an offer of a run has the shape of a freed issue's building work: an author's builder
     * of one issue at no place, into the run's own working state under a rule that hands back no
     * result and reads nothing, and that is given nothing and reads nothing itself.
     *
     * @param run the run
     * @param offer the offer
     * @return true for that shape
     */
    static boolean freedOffer(final Run run, final Offer offer) {
        final WorkOrder.Task task = offer.arguments();
        return task.again()
                && task.place() == null
                && !task.lead()
                && offer.binding().role().pushesWork()
                && offer.binding().state().equals(run.to())
                && task.issues().size() == 1
                && offer.binding().rule().result() == null
                && offer.binding().rule().blocked() == null
                && task.result() == null
                && task.given().isEmpty()
                && task.readLanded().isEmpty();
    }

    /** The run's freed offers not started yet, none whose Start was sent, as its task may stand. */
    private static List<Offer> freedWaiting(final Run run) {
        return run.offers().stream()
                .filter(
                        o ->
                                o.status().equals("OFFERED")
                                        && (o.claim() == null || !o.claim().startSent())
                                        && run.placeOffers().contains(o.id())
                                        && freedOffer(run, o))
                .toList();
    }

    /**
     * Offers the building work of each issue a run's Start held back by a blocker or a wait, once
     * nothing holds it back any more, so it starts without the person: one story's run at a time,
     * each judged on a fresh read of the record and the board. A run that is stopped, halted, has a
     * save in flight or works under any rule but the building one offers nothing; an issue is
     * offered only while it stands where that rule takes from, is an agent's, holds no warning, its
     * story none either, no run offers or works it already, and none of its waits holds as the
     * tracker answers them when it would be offered. It leaves the issues held back once offered,
     * so it is offered once; an offer not started whose issue is no longer free is taken back and
     * its issue held back again, to be offered anew once it is free. An issue whose work cannot be
     * built is told and stays held back; a run that fails is told and left as it stood. The tracker
     * is asked outside the record's lock; a run whose tracker read fails is told, offers nothing
     * new and still takes back what is no longer free. A run of an ended plan offers nothing new,
     * as nothing of such a plan starts.
     *
     * <p>A plan's run keeps the blockers each issue waited for, since a blocker's link goes once it
     * is done: one sent back before the issue's work started holds the issue again.
     *
     * @return the stories whose runs changed, none when nothing was offered or taken back
     */
    Set<String> freed() {
        final Snapshot latest = record.latest();
        final List<String> stories =
                latest.runs().values().stream()
                        .filter(
                                r ->
                                        (!r.heldBack().isEmpty() || !freedWaiting(r).isEmpty())
                                                && !r.stopped()
                                                && !r.halted()
                                                && r.pending() == null)
                        .map(RunKeys::of)
                        .toList();
        final Set<String> offered = new LinkedHashSet<>();
        for (final String story : stories) {
            Asked asked;
            try {
                asked = asked(latest, story);
            } catch (final RuntimeException failed) {
                told.accept(
                        "The issues held back in story "
                                + story
                                + " could not be offered: "
                                + NextStep.said(failed));
                asked = null;
            }
            final Asked answer = asked == null ? Asked.NOTHING : asked;
            try {
                if (record.locked(session -> freed(session, story, answer))) {
                    offered.add(RunKeys.story(story));
                }
            } catch (final RuntimeException failed) {
                if (asked != null) {
                    told.accept(
                            "The issues held back in story "
                                    + story
                                    + " could not be offered: "
                                    + NextStep.said(failed));
                }
            }
        }
        return Set.copyOf(offered);
    }

    /** What the tracker answered of the waits of the issues asked about. */
    record Asked(Set<String> issues, Map<String, List<Wait>> waits) {

        /** Nothing asked, so nothing is offered before the next pass. */
        static final Asked NOTHING = new Asked(Set.of(), Map.of());
    }

    /** Asks the tracker the waits of the issues a story's run would offer on the board now. */
    Asked asked(final Snapshot snapshot, final String story) {
        final Run run = snapshot.runs().get(story);
        if (run == null) {
            return Asked.NOTHING;
        }
        final Board board = NoStoryRuns.with(store.board(), run);
        final Work work = rules.current();
        final List<String> free = free(snapshot, board, work, run);
        return new Asked(Set.copyOf(free), free.isEmpty() ? Map.of() : store.waitsNow(free));
    }

    /** The issues a run holds back that are free to be offered on the board, none offered yet. */
    private List<String> free(
            final Snapshot snapshot, final Board board, final Work work, final Run run) {
        final WorkRule rule = StartAcceptance.building(board, work, run.to());
        if (over(run)) {
            return List.of();
        }
        return run.heldBack().stream()
                .filter(
                        id ->
                                rule != null
                                        && freeable(board, work, run, id)
                                        && !RunSaves.offered(snapshot, id))
                .toList();
    }

    /**
     * Offers the freed issues of one story's run, under the record's lock, judging each by the
     * tracker's answer given; an issue the tracker was not asked about waits for the next round.
     */
    boolean freed(final Session session, final String story, final Asked asked) {
        final @Nullable Snapshot next = freed(parts.saves.read(session), story, asked);
        if (next == null) {
            return false;
        }
        session.preflight(next);
        session.write(next);
        return true;
    }

    /** The record with the freed issues of one story's run offered, or null for no change. */
    @Nullable Snapshot freed(final Snapshot snapshot, final String story, final Asked asked) {
        final Run run = snapshot.runs().get(story);
        if (run == null
                || run.heldBack().isEmpty() && freedWaiting(run).isEmpty()
                || run.stopped()
                || run.halted()
                || run.pending() != null) {
            return null;
        }
        final Board board = NoStoryRuns.with(store.board(), run);
        final Work work = rules.current();
        final Draft draft = new Draft(run);
        boolean changed = draft.looked(board);
        for (final Offer waiting : freedWaiting(run)) {
            final String id = waiting.binding().issues().getFirst();
            // The offer's own take moved its issue out of where the rule takes from; it is judged
            // as it stood before.
            if (!freeable(GiveBacks.beforeTake(board, waiting), work, run, id)) {
                if (waiting.claim() == null) {
                    // Taken back, so no later Start waits on it and its id starts nothing.
                    draft.offers.removeIf(o -> o.id().equals(waiting.id()));
                } else {
                    // Void, so its id starts nothing, and kept while what it took is owed back.
                    draft.set(RunSaves.withStatus(waiting, "VOID"));
                }
                draft.placeOffers.remove(waiting.id());
                if (!draft.heldBack.contains(id)) {
                    draft.heldBack.add(id);
                }
                changed = true;
            }
        }
        final WorkRule rule = StartAcceptance.building(board, work, run.to());
        final List<String> free =
                free(snapshot, board, work, run).stream().filter(asked.issues()::contains).toList();
        // A wait the board holds as done may have opened again; only the tracker tells.
        final Set<String> waiting = new HashSet<>();
        StartAcceptance.judged(board, free, asked.waits())
                .forEach(issue -> waiting.add(issue.id()));
        for (final String id : free) {
            if (rule == null || waiting.contains(id)) {
                continue;
            }
            final Offer next;
            try {
                next = freedTask(board, run, board.issue(id).orElseThrow(), rule);
            } catch (final WorkRefusal | IllegalArgumentException cannotBuild) {
                told.accept(
                        "Issue "
                                + id
                                + " held back in story "
                                + story
                                + " could not be offered: "
                                + NextStep.said(cannotBuild));
                continue;
            }
            listed(draft, next.arguments(), rule);
            draft.progress.putIfAbsent(
                    id,
                    NextStep.Progress.start(
                            run.issueReadingRounds().stream()
                                    .filter(l -> l.issue().equals(id))
                                    .mapToInt(WorkProposal.IssueRounds::rounds)
                                    .findFirst()
                                    .orElse(run.readingRounds())));
            draft.offers.add(next);
            draft.placeOffers.add(next.id());
            draft.heldBack.remove(id);
            changed = true;
        }
        return changed ? RunSaves.replace(snapshot, draft.freeze()) : null;
    }

    /** The building work of a freed issue, in the run's mode where the rule allows it. */
    private Offer freedTask(
            final Board board, final Run run, final Issue issue, final WorkRule rule) {
        final String story = run.story();
        final String id = issue.id();
        NextStep.Planned planned =
                NextStep.task(
                        board,
                        story,
                        issue,
                        run.to(),
                        rule,
                        null,
                        run.comment(),
                        "",
                        RunSaves.lastBuild(run, id),
                        PlanChat.of(run.plan(), null),
                        run.plan() != null);
        if (!planned.task().mode().equals(run.mode()) && rule.modes().contains(run.mode())) {
            // The issue is built in the run's mode where the rule allows it.
            planned =
                    NextStep.task(
                            board,
                            story,
                            issue,
                            run.to(),
                            rule,
                            new NextStep.Settings(
                                    run.mode(), planned.task().agent(), planned.task().model()),
                            run.comment(),
                            "",
                            RunSaves.lastBuild(run, id),
                            PlanChat.of(run.plan(), null),
                            run.plan() != null);
        }
        return parts.saves.offer(
                new NextStep.Planned(
                        planned.task().again(null),
                        planned.state(),
                        planned.rule(),
                        planned.basis()),
                story,
                run.plan());
    }

    /**
     * Whether an issue the run's Start held back is free to be built on the board as it stands:
     * still of the run's story and open, where the run's building rule takes from, an agent's, with
     * no warning on it or its story and no blocker or wait not done, nor a blocker that was done,
     * so its link is gone, and was sent back since.
     */
    private static boolean freeable(
            final Board board, final Work work, final Run run, final String id) {
        final WorkRule rule = StartAcceptance.building(board, work, run.to());
        final Story story = board.story(run.story()).orElse(null);
        final Issue issue = board.issue(id).orElse(null);
        if (rule == null
                || story == null
                || issue == null
                || board.twice(id).isPresent()
                || board.holdsWork(run.story()).isPresent()) {
            return false;
        }
        return StartAcceptance.waitsToBeBuilt(story, rule, issue)
                && !board.workflow().closed().contains(issue.state())
                && !sentBack(board, run, id)
                && !WorkProposal.free(board, work, run.to(), List.of(issue), null).isEmpty();
    }

    /**
     * Whether a blocker an issue of a plan's run waited for was seen done and is not any more. One
     * never seen done that the issue no longer names was taken off it by the person.
     */
    private static boolean sentBack(final Board board, final Run run, final String id) {
        return run.waitedFor().getOrDefault(id, List.of()).stream()
                .anyMatch(blocker -> run.seenDone().contains(blocker) && open(board, blocker));
    }

    /** Whether the board holds an issue that is not done, by {@link Blockers#doneStates}. */
    private static boolean open(final Board board, final String id) {
        return board.issue(id).filter(i -> !WorkProposal.blockerDone(board, i)).isPresent();
    }

    /** Whether a run's plan is known to have ended. */
    private boolean over(final Run run) {
        final @Nullable String plan = run.plan();
        return plan != null && ended.apply(Set.of(plan)).contains(plan);
    }

    /**
     * The issues a run holds back that its building rule would take once nothing blocks them, each
     * of which will want a key: of its story, where the rule takes from and an agent's, with no
     * warning, outside the project's own repository where it has others, and of a plan's run only
     * one its mark names the plan of.
     *
     * @param run the run
     * @param shown the board as it stands
     * @param work the project's work rules
     * @return them, none for a stopped or halted run
     */
    static List<String> waitingToStart(final Run run, final Board shown, final Work work) {
        if (run.heldBack().isEmpty() || run.stopped() || run.halted()) {
            return List.of();
        }
        final Board board = NoStoryRuns.with(shown, run);
        final WorkRule rule = StartAcceptance.building(board, work, run.to());
        final Story story = board.story(run.story()).orElse(null);
        if (rule == null || story == null || board.holdsWork(run.story()).isPresent()) {
            return List.of();
        }
        return run.heldBack().stream()
                .filter(
                        id ->
                                board.issue(id)
                                        .filter(
                                                issue ->
                                                        StartAcceptance.waitsToBeBuilt(
                                                                        story, rule, issue)
                                                                && WorkProposal.heldForItself(
                                                                                board, issue)
                                                                        .isEmpty()
                                                                && named(board, run, issue))
                                        .isPresent())
                .toList();
    }

    /** Whether an issue's mark, or its parent's where it has none, names the run's plan, if any. */
    private static boolean named(final Board board, final Run run, final Issue issue) {
        final @Nullable String parent = issue.parent();
        final @Nullable String field =
                issue.plan() != null || parent == null
                        ? issue.plan()
                        : board.issue(parent).map(Issue::plan).orElse(null);
        final @Nullable PlanMark mark = PlanMark.of(field);
        return run.plan() == null || mark != null && mark.plan().equals(run.plan());
    }

    /**
     * Lists a freed issue in the run's repository it is built in, or in a new entry for that
     * repository with the task's settings, so the window finds it in the run.
     */
    private static void listed(final Draft draft, final WorkOrder.Task task, final WorkRule rule) {
        final String id = task.issues().getFirst();
        for (int at = 0; at < draft.repositories.size(); at++) {
            final WorkProposal.Repository entry = draft.repositories.get(at);
            if (entry.repository().equals(task.repository())) {
                if (!entry.issues().contains(id)) {
                    final List<String> issues = new ArrayList<>(entry.issues());
                    issues.add(id);
                    draft.repositories.set(
                            at,
                            new WorkProposal.Repository(entry.repository(), issues, entry.main()));
                }
                return;
            }
        }
        draft.repositories.add(
                new WorkProposal.Repository(
                        task.repository(),
                        List.of(id),
                        new WorkProposal.Main(
                                "main",
                                rule.role(),
                                task.agent(),
                                task.model(),
                                rule.order(),
                                task.effort(),
                                task.basis())));
    }

    /**
     * Takes what was read of an issue's kept place from Porelo, never waiting for a save in flight.
     * A read naming another task or place than the one kept changes nothing kept and moves nothing:
     * the issue asks the person, under {@link WorkRun#PLACE_CHANGED}, with one line naming both. A
     * complete answer at the kept place is kept once per version and judged on every read: points
     * or findings open there with nothing held and no run of the issue bound send the issue back to
     * rework and offer its author again at the place, under the same task's name, while its author
     * runs there are not used up ({@link WorkRun#REVIEW_ROUNDS_USED}); a rejection with nothing
     * open asks the person ({@link WorkRun#REJECTED_WITHOUT_POINTS}). An incomplete answer, or
     * none, keeps nothing and asks the person ({@link WorkRun#PLACE_UNREADABLE}) until a complete
     * one is read, naming Porelo's reason by its name alone. A reason asked once is neither written
     * nor told again, and no read replaces another reason the issue asks for but an unreadable
     * read's, except that an unreadable read replaces the ask that no rework could be offered for
     * the place's points. An issue moved on from where its author's end left it, bound by an offer
     * of its run, or whose place a run started by hand still works at, takes nothing from a read. A
     * read whose save the store refused before writing, for items changed meanwhile, is judged once
     * more.
     *
     * @param story the story whose run keeps the place
     * @param issue the issue
     * @param found what was read
     * @return what the read did
     * @throws WorkRefusal {@code NoSuchStory} for a story without a run, {@code RunChanged} for an
     *     issue whose run keeps no place
     */
    PlaceOutcome placeRead(final String story, final String issue, final PlaceRead found) {
        Ids.story(story);
        Ids.issue(issue);
        Objects.requireNonNull(found, "found");
        boolean retried = false;
        while (true) {
            final String[] told = new String[1];
            final PlaceStep step =
                    parts.saves.locked(session -> placeStep(session, story, issue, found, told));
            final String why = told[0];
            if (why != null) {
                try {
                    this.told.accept("Issue " + issue + " of story " + story + ": " + why);
                } catch (final RuntimeException untold) {
                    // The written record stands; only its line is lost.
                }
            }
            final RunSaves.Flight flight = step.flight();
            if (flight == null) {
                return step.outcome();
            }
            try {
                parts.saves.land(flight);
                return step.outcome();
            } catch (final StoreException.Changed moved) {
                // Nothing was written and the run stands as it was; the store holds the items
                // named read anew, so the read is judged once more on them. A store that lost
                // its board leaves it to the next read.
                if (retried || store.held().isEmpty()) {
                    throw moved;
                }
                retried = true;
            }
        }
    }

    /**
     * A read's outcome and the save that still flies for it.
     *
     * @param outcome the outcome
     * @param flight the save written outside the record's lock, or null
     */
    private record PlaceStep(PlaceOutcome outcome, RunSaves.@Nullable Flight flight) {}

    /** Judges a read of a kept place under the record's lock. */
    private PlaceStep placeStep(
            final Session session,
            final String story,
            final String issue,
            final PlaceRead given,
            final String[] told) {
        final Snapshot snapshot = parts.saves.read(session);
        // Named by the run's key, or by its story: then the story's run that keeps the place.
        final @Nullable Run keyed = snapshot.runs().get(story);
        final @Nullable Run run =
                keyed != null && keyed.places().containsKey(issue)
                        ? keyed
                        : RunKeys.ofStory(snapshot, RunKeys.story(story)).stream()
                                .filter(r -> r.places().containsKey(issue))
                                .findFirst()
                                .orElse(keyed);
        if (run == null) {
            throw WorkRefusal.noSuchStory(RunKeys.story(story));
        }
        if (run.pending() != null) {
            return new PlaceStep(PlaceOutcome.WAITING, null);
        }
        final IssuePlace left = run.places().get(issue);
        if (run.stopped() || run.halted()) {
            // A stopped or halted run takes no step and asks nothing more.
            return new PlaceStep(PlaceOutcome.UNCHANGED, null);
        }
        final Offer bound = left == null ? null : ReportIntake.bound(run.offers(), left);
        if (left == null || bound == null) {
            throw WorkRefusal.runChanged(
                    RunKeys.story(story), "The issue keeps no place in the run.");
        }
        final Board board = NoStoryRuns.with(store.board(), run);
        final Work work = rules.current();
        if (!standsWhereLeft(board, bound, issue) || bindsIssueAtWork(run, issue)) {
            // Moved on by hand, or bound by a run of its own: its work no longer waits there.
            return new PlaceStep(PlaceOutcome.UNCHANGED, null);
        }
        if (left.again() != null) {
            // A run the person started by hand still works there: nothing is offered, asked or
            // told of work in progress until that run's end is reported.
            return new PlaceStep(PlaceOutcome.UNCHANGED, null);
        }
        final boolean switched =
                given instanceof PlaceRead.Forwarded forwarded
                        && forwardsToOwn(board, work, issue, left, bound, forwarded);
        // The author's work goes on at the pull request its gate's forwarding opened.
        final IssuePlace kept = switched ? left.forwarded() : left;
        final PlaceRead found =
                given instanceof PlaceRead.Forwarded forwarded
                        ? switched
                                ? ownRead(kept, forwarded)
                                : new PlaceRead.Opened(
                                        forwarded.gate(), forwarded.task(), forwarded.atGate())
                        : given;
        // A reviewer offered but not started yet leaves the place read, so its end is taken.
        final Offer waitingReviewer = waitingReviewer(run, issue);
        final Draft draft = new Draft(run);
        if (switched) {
            draft.places.put(issue, kept);
        }
        final NextStep.Progress progress = draft.progress(issue);
        final String differs = differs(kept, bound, found);
        if (differs != null) {
            if (progress.needsYou() && !progress.reason().equals(WorkRun.PLACE_UNREADABLE)) {
                // Asked once, or asked for another reason, which stands.
                return new PlaceStep(PlaceOutcome.UNCHANGED, null);
            }
            draft.progress.put(issue, progress.attention(WorkRun.PLACE_CHANGED));
            told[0] = differs;
            return new PlaceStep(
                    PlaceOutcome.PLACE_CHANGED, RunSaves.written(session, snapshot, draft));
        }
        final String landedBefore = landedBefore(snapshot, board, work, issue, left, bound, given);
        if (landedBefore != null) {
            final List<NextStep.Landing> unread = unread(run, bound, issue, landedBefore);
            if (!unread.isEmpty()
                    && (!progress.needsYou()
                            || progress.reason().equals(WorkRun.PLACE_UNREADABLE))) {
                return readLanded(session, snapshot, run, issue, bound, unread);
            }
            if (progress.needsYou()) {
                return new PlaceStep(PlaceOutcome.UNCHANGED, null);
            }
            final String why = "its last rework ended and handed in no new work to read";
            draft.unavailable(issue, progress, why);
            told[0] = why;
            return new PlaceStep(
                    PlaceOutcome.NEEDS_YOU, RunSaves.written(session, snapshot, draft));
        }
        final ReviewOpen answer = found instanceof PlaceRead.Opened opened ? opened.answer() : null;
        final String unread =
                found instanceof PlaceRead.Unread missing
                        ? plain(missing.reason(), 200)
                        : answer != null && !answer.complete() ? incomplete(answer) : null;
        if (unread != null) {
            if (progress.needsYou()
                    && !(progress.reason().equals("NEXT_STEP_UNAVAILABLE")
                            && reworkAsked(board, work, issue, switched ? left : kept, bound))) {
                // Asked already, for this reason or another, which stands; a switch is kept. The
                // ask that no rework could be offered for the place's points gives way, since
                // the place it was judged at can no longer be read.
                return switched
                        ? new PlaceStep(
                                PlaceOutcome.KEPT, RunSaves.written(session, snapshot, draft))
                        : new PlaceStep(PlaceOutcome.UNCHANGED, null);
            }
            draft.progress.put(issue, progress.attention(WorkRun.PLACE_UNREADABLE));
            told[0] =
                    "what is open at "
                            + ReportIntake.said(kept.place())
                            + " of task "
                            + kept.task()
                            + " cannot be read, so nothing moves: "
                            + unread;
            return new PlaceStep(
                    PlaceOutcome.NEEDS_YOU, RunSaves.written(session, snapshot, draft));
        }
        if (answer == null) {
            return new PlaceStep(PlaceOutcome.UNCHANGED, null);
        }
        boolean changed = switched;
        IssuePlace now = kept;
        if (kept.last() == null || !kept.last().version().equals(answer.version())) {
            now = kept.read(answer);
            draft.places.put(issue, now);
            changed = true;
        }
        NextStep.Progress before = progress;
        if (before.needsYou() && before.reason().equals(WorkRun.PLACE_UNREADABLE)) {
            // A complete answer read again ends the stop its unreadable read made.
            before =
                    new NextStep.Progress(
                            before.rounds(), before.findings(), false, "NONE", before.answer());
            draft.progress.put(issue, before);
            changed = true;
        }
        if (before.needsYou()
                && before.reason().equals("NEXT_STEP_UNAVAILABLE")
                && now != kept
                && reworkAsked(board, work, issue, switched ? left : kept, bound)) {
            // The ask that no rework could be offered for the points at the place stands only
            // while the place's answer still holds them: a new head or an approval there is
            // judged afresh, and asks again when its points still find no rework.
            before =
                    new NextStep.Progress(
                            before.rounds(), before.findings(), false, "NONE", before.answer());
            draft.progress.put(issue, before);
            changed = true;
        }
        final WorkRule reviewing = reviewerRule(board, work, issue);
        final String head = answer.head();
        if (reviewing != null
                && waitingReviewer == null
                && !before.needsYou()
                && answer.held() == 0
                && now.open()
                && (head == null || !head.equals(now.reviewed()))
                && board.issue(issue).map(i -> i.state().equals(goesOn(bound))).orElse(false)) {
            // A new head at the place is reviewed before its open points send it back; an open
            // place without a head names nothing a reviewer could read, so the person is asked.
            return review(
                    session,
                    snapshot,
                    board,
                    run,
                    draft,
                    issue,
                    now,
                    bound,
                    reviewing,
                    head == null
                            ? "Porelo gave no head there, so no reviewer can be offered"
                            : null);
        }
        final boolean stands =
                board.issue(issue).map(i -> i.state().equals(goesOn(bound))).orElse(false);
        // Under a reader's rule its reader reads the landed work first, so only a reviewed place's
        // end moves the issue on or asks how it ended.
        final String closed = reviewing == null ? null : closed(answer, now);
        if (waitingReviewer != null && (closed != null || finished(answer))) {
            // The work there ended, so no reviewer starts on it any more, whatever else the
            // issue asks.
            draft.set(RunSaves.withStatus(waitingReviewer, "VOID"));
            changed = true;
        }
        if (reviewing != null && !before.needsYou() && stands) {
            if (closed != null) {
                draft.progress.put(issue, before.attention(closed));
                told[0] =
                        closed.equals(WorkRun.PLACE_CLOSED)
                                ? ReportIntake.said(now.place()) + " was closed unmerged"
                                : ReportIntake.said(now.place())
                                        + " was "
                                        + answer.decision().name().toLowerCase(Locale.ROOT)
                                        + " at "
                                        + Objects.requireNonNullElse(answer.head(), "no head")
                                        + ", which is not the head reviewed there ("
                                        + Objects.requireNonNullElse(now.reviewed(), "none was")
                                        + ")";
                return new PlaceStep(
                        PlaceOutcome.NEEDS_YOU, RunSaves.written(session, snapshot, draft));
            }
            if (finished(answer)) {
                if (PlanWrites.merged(now) && !PlanWrites.merged(left)) {
                    // The move to Review forgets the place, so its write tells the merge.
                    draft.merged.put(issue, now);
                }
                return toReview(session, snapshot, board, run, draft, issue, bound);
            }
        }
        if (waitingReviewer != null) {
            // Its points wait for the reviewer offered there, which starts or is voided first.
            if (!changed) {
                return new PlaceStep(PlaceOutcome.UNCHANGED, null);
            }
            RunSaves.written(session, snapshot, draft);
            return new PlaceStep(PlaceOutcome.KEPT, null);
        }
        final boolean open = !answer.points().isEmpty() || answer.findings() > 0;
        final String stop;
        if (before.needsYou()
                || answer.held() > 0
                || !now.open()
                || !board.issue(issue).map(i -> i.state().equals(goesOn(bound))).orElse(false)) {
            // Asked already, held, gone from the gate, or still following its children.
            stop = null;
        } else if (!open) {
            stop =
                    answer.decision() == ReviewOpen.Decision.REJECTED
                            ? WorkRun.REJECTED_WITHOUT_POINTS
                            : null;
        } else if (now.authorRuns().size() - 1 >= before.rounds().roundsMost()
                || now.authorRuns().size() >= IssuePlace.MOST_RUNS) {
            stop = WorkRun.REVIEW_ROUNDS_USED;
        } else {
            return rework(session, snapshot, board, run, draft, issue, now, bound, answer);
        }
        if (stop != null) {
            draft.progress.put(issue, before.attention(stop));
            told[0] =
                    stop.equals(WorkRun.REJECTED_WITHOUT_POINTS)
                            ? "the push of task "
                                    + now.task()
                                    + " was rejected with nothing open, so no rework can say what"
                                    + " to change"
                            : "points stand open at "
                                    + ReportIntake.said(now.place())
                                    + ", and its "
                                    + (now.authorRuns().size() - 1)
                                    + " reworks there used the rounds allowed";
            return new PlaceStep(
                    PlaceOutcome.NEEDS_YOU, RunSaves.written(session, snapshot, draft));
        }
        if (!changed) {
            return new PlaceStep(PlaceOutcome.UNCHANGED, null);
        }
        RunSaves.written(session, snapshot, draft);
        return new PlaceStep(PlaceOutcome.KEPT, null);
    }

    /**
     * Whether the work at a place is done there: landed, merged with nothing held, or approved with
     * nothing open and nothing held, so its issue goes on to Review. Merged work with an item held
     * waits, as an approval does, until none is.
     */
    private static boolean finished(final ReviewOpen answer) {
        return switch (answer.decision()) {
            case LANDED -> true;
            case MERGED -> answer.held() == 0;
            case APPROVED ->
                    answer.points().isEmpty() && answer.findings() == 0 && answer.held() == 0;
            default -> false;
        };
    }

    /**
     * Why the work at a place ended other than as reviewed, or null when it did not: closed
     * unmerged, or merged, landed or approved with nothing open at another head than the one its
     * reviewer reviewed there, or with no head reviewed, which the person must judge.
     */
    private static @Nullable String closed(final ReviewOpen answer, final IssuePlace now) {
        if (answer.decision() == ReviewOpen.Decision.CLOSED) {
            return WorkRun.PLACE_CLOSED;
        }
        if (!finished(answer)) {
            return null;
        }
        final String head = answer.head();
        return head != null && head.equals(now.reviewed()) ? null : WorkRun.MERGED_OTHER_HEAD;
    }

    /**
     * Moves the issue on to the done state of the rule it stands in, Review, without offering
     * anything: only the person sets Finished or Rejected. A move that cannot be made asks the
     * person why.
     */
    private PlaceStep toReview(
            final Session session,
            final Snapshot snapshot,
            final Board board,
            final Run run,
            final Draft draft,
            final String issueId,
            final Offer bound) {
        final Work work = rules.current();
        final Issue issue = board.issue(issueId).orElseThrow();
        final WorkRule rule = WorkRules.check(board.workflow(), work).rules().get(issue.state());
        String why = barred(snapshot, board, run, bound, issue);
        if (why == null && rule == null) {
            why = "the state " + issue.state() + " has no sound rule naming where done work goes";
        }
        Writes writes = RunGuards.NOTHING;
        if (why == null && rule != null) {
            try {
                writes = NextStep.writes(board, run.story(), Map.of(issueId, rule.done()));
            } catch (final WorkRefusal | Moves.Refused | IllegalArgumentException cannotMove) {
                why = "it cannot be moved: " + NextStep.said(cannotMove);
            }
        }
        if (why != null) {
            draft.unavailable(
                    issueId, draft.progress(issueId), "its work is done at its place, but " + why);
            // The place stays and tells the merge itself.
            draft.merged.remove(issueId);
        } else {
            // Its work is done there, so a later move back by the person starts afresh.
            draft.places.remove(issueId);
        }
        final RunSaves.Planned planned =
                parts.saves.save(
                        session,
                        true,
                        snapshot,
                        snapshot,
                        draft,
                        writes,
                        null,
                        board,
                        issueId,
                        Basis.of(board),
                        RunReads.recheck(board, run.story(), Set.of(issueId)),
                        Map.of(issueId, issue.state()));
        return new PlaceStep(
                why != null || draft.progress(issueId).needsYou()
                        ? PlaceOutcome.NEEDS_YOU
                        : PlaceOutcome.DONE,
                planned instanceof RunSaves.Flight flight ? flight : null);
    }

    /** Why an answer is incomplete, by Porelo's name for it alone, which a window may show. */
    private static String incomplete(final ReviewOpen answer) {
        final String reason = answer.reason();
        return reason != null && NAME.matcher(reason).matches()
                ? "Porelo's answer is incomplete (" + reason + ")"
                : "Porelo's answer is incomplete";
    }

    /**
     * Whether the issue stands where its author's last end left it: in the state its rule goes on
     * in, or, left to follow its children, in the state it was worked in.
     */
    private static boolean standsWhereLeft(
            final Board board, final Offer bound, final String issue) {
        return board.issue(issue)
                .map(
                        i ->
                                i.state().equals(goesOn(bound))
                                        || bound.deferred().contains(issue)
                                                && i.state().equals(bound.binding().state()))
                .orElse(false);
    }

    /** The state an author's rule goes on in, whose rule names where blocked work goes back to. */
    private static String goesOn(final Offer bound) {
        final WorkRule rule = bound.binding().rule();
        return rule.then() == null ? rule.done() : rule.then();
    }

    /**
     * Whether an offer of the run binds the issue other than a reviewer offered at its place and
     * not started yet, whose place is still read.
     */
    private static boolean bindsIssueAtWork(final Run run, final String issue) {
        final Offer reviewer = waitingReviewer(run, issue);
        return run.offers().stream()
                .anyMatch(
                        o ->
                                o != reviewer
                                        && (o.status().equals("OFFERED")
                                                || o.status().equals("STARTED"))
                                        && o.binding().issues().contains(issue));
    }

    /** The reviewer a read of the issue's place offered that has not started yet, or null. */
    private static @Nullable Offer waitingReviewer(final Run run, final String issue) {
        return run.offers().stream()
                .filter(
                        o ->
                                o.status().equals("OFFERED")
                                        && run.placeOffers().contains(o.id())
                                        && o.arguments().atAnothersWork()
                                        && o.binding().issues().contains(issue))
                .findFirst()
                .orElse(null);
    }

    /**
     * Where an issue's rework goes: the working state and its rule.
     *
     * @param state the working state the issue goes back to
     * @param rule that state's rule
     */
    private record Rework(String state, WorkRule rule) {}

    /**
     * Where the points at an issue's place send its author back to, or null when nowhere: the
     * blocked work its state's rule names, when that rule takes work from the state; or, when the
     * state names no blocked work, the rule that built it, in its own working state, while it is
     * still a rule whose role pushes work. That rule reworks the work it made, so its {@code from}
     * need not name the state the work waits in.
     */
    private static @Nullable Rework reworkOf(
            final Board board, final Work work, final Issue issue, final Offer bound) {
        final Map<String, WorkRule> rules = WorkRules.check(board.workflow(), work).rules();
        final String blocked = blocksTo(board, work, issue);
        if (blocked != null) {
            final WorkRule rule = rules.get(blocked);
            // The rules' check drops a reading whose blocked leads to a role that pushes no work.
            return rule == null || !rule.from().contains(issue.state())
                    ? null
                    : new Rework(blocked, rule);
        }
        final String built = bound.binding().state();
        final WorkRule rule = rules.get(built);
        // Only an author's building rule reworks: one that now reviews or saves a result has no
        // author to send back.
        return rule == null || !rule.role().pushesWork() ? null : new Rework(built, rule);
    }

    /** The blocked work the rule of the state an issue stands in names, or null for none. */
    private static @Nullable String blocksTo(
            final Board board, final Work work, final Issue issue) {
        final WorkRule reading = WorkRules.check(board.workflow(), work).rules().get(issue.state());
        return reading == null ? null : reading.blocked();
    }

    /**
     * Sends the issue back to the rule its state's blocked work goes to, or, when its state names
     * none, to the rule that built it, offering its author again at the kept place under the kept
     * task's name, with each open point named; a step that cannot be built asks the person why. The
     * issue stands where its work waits until the offer starts: its take moves it to that rule's
     * working state, as every other offer's does, so an offer that never starts strands no issue.
     * Saved as the owner account's choices are; the offer follows no end, so no reply to a task's
     * event names it.
     */
    private PlaceStep rework(
            final Session session,
            final Snapshot snapshot,
            final Board board,
            final Run run,
            final Draft draft,
            final String issueId,
            final IssuePlace place,
            final Offer bound,
            final ReviewOpen answer) {
        final Work work = rules.current();
        final Issue issue = board.issue(issueId).orElseThrow();
        final Rework to = reworkOf(board, work, issue, bound);
        final String target = to == null ? null : to.state();
        final WorkRule rule = to == null ? null : to.rule();
        final NextStep.Binding scope =
                new NextStep.Binding(
                        run.story(),
                        bound.binding().repository(),
                        List.of(issueId),
                        bound.binding().lead(),
                        bound.binding().state(),
                        bound.binding().mode(),
                        bound.binding().rule());
        final java.util.Optional<String> held =
                NextStep.heldStory(board, run.story(), List.of(issueId))
                        .or(() -> board.holdsWork(issueId));
        String why = null;
        if (held.isPresent()) {
            why = held.get();
        } else if (!NextStep.keeps(board, scope)) {
            why = NextStep.lost(scope);
        } else if (issue.worker() == Worker.MANUAL) {
            why = "a person works it";
        } else if (elsewhere(snapshot, run, issueId).isPresent()) {
            why = elsewhere(snapshot, run, issueId).get();
        } else if (!Takes.held(board, run.offers(), issueId)) {
            why = Takes.said(issue.state());
        } else if (target == null || rule == null) {
            why =
                    "the rule "
                            + issue.state()
                            + " names no rework that takes work from it"
                            + (blocksTo(board, work, issue) == null
                                    ? ", nor has the rule "
                                            + bound.binding().state()
                                            + " that built it"
                                    : "");
        } else if (NextStep.waitsForChildren(board, work, issue, target)) {
            why = "its sub-issues have not reached " + target;
        }
        if (why == null && target != null && rule != null) {
            try {
                // Judged now, so a move that is not allowed asks the person; the take makes it.
                NextStep.writes(board, run.story(), Map.of(issueId, target));
                final String words = openPoints(place, answer);
                final RunPlace at =
                        place.place().ownPullRequest() != null
                                ? RunPlace.own()
                                : RunPlace.gate(null, place.task());
                final String conversation = PlanChat.of(run.plan(), at);
                NextStep.Planned planned =
                        NextStep.task(
                                board,
                                run.story(),
                                issue,
                                target,
                                rule,
                                null,
                                run.comment(),
                                words,
                                RunSaves.lastBuild(run, issueId),
                                conversation,
                                run.plan() != null);
                final String mode = bound.binding().mode();
                if (!planned.task().mode().equals(mode) && rule.modes().contains(mode)) {
                    // The author goes on in its own mode where the rework allows it.
                    planned =
                            NextStep.task(
                                    board,
                                    run.story(),
                                    issue,
                                    target,
                                    rule,
                                    new NextStep.Settings(
                                            mode, planned.task().agent(), planned.task().model()),
                                    run.comment(),
                                    words,
                                    RunSaves.lastBuild(run, issueId),
                                    conversation,
                                    run.plan() != null);
                }
                final Offer next =
                        parts.saves.offer(
                                new NextStep.Planned(
                                        planned.task().again(at),
                                        planned.state(),
                                        // The rule that built the work reworks it from where it
                                        // waits, though it may take no new work from there.
                                        issue.state().equals(target)
                                                ? planned.rule()
                                                : planned.rule().takingFrom(issue.state()),
                                        planned.basis()),
                                run.story(),
                                run.plan());
                draft.offers.add(next);
                draft.placeOffers.add(next.id());
            } catch (final WorkRefusal | Moves.Refused | IllegalArgumentException cannotBuild) {
                why = "its rework cannot be offered: " + NextStep.said(cannotBuild);
            }
        }
        if (why != null) {
            draft.unavailable(
                    issueId,
                    draft.progress(issueId),
                    "points stand open at " + ReportIntake.said(place.place()) + ", but " + why);
        }
        final RunSaves.Planned planned =
                parts.saves.save(
                        session,
                        true,
                        snapshot,
                        snapshot,
                        draft,
                        RunGuards.NOTHING,
                        null,
                        board,
                        issueId,
                        Basis.of(board),
                        RunReads.recheck(board, run.story(), Set.of(issueId)));
        // A full record keeps no next step, so the offer is gone and the issue asks the person.
        return new PlaceStep(
                why != null || draft.progress(issueId).needsYou()
                        ? PlaceOutcome.NEEDS_YOU
                        : PlaceOutcome.REWORK,
                planned instanceof RunSaves.Flight flight ? flight : null);
    }

    /**
     * Whether an issue's ask is the one a place's points make when no rule reworks the issue: the
     * kept answer held points, and neither its state nor the rule that built it takes its rework.
     */
    private static boolean reworkAsked(
            final Board board,
            final Work work,
            final String issueId,
            final IssuePlace kept,
            final Offer bound) {
        final IssuePlace.Review last = kept.last();
        final Issue issue = board.issue(issueId).orElse(null);
        if (last == null || issue == null || last.points().isEmpty() && last.findings() == 0) {
            return false;
        }
        return reworkOf(board, work, issue, bound) == null;
    }

    /** The reviewer rule of the state an issue stands in, or null when that state has none. */
    private static @Nullable WorkRule reviewerRule(
            final Board board, final Work work, final String issueId) {
        final Issue issue = board.issue(issueId).orElse(null);
        if (issue == null) {
            return null;
        }
        final WorkRule rule = WorkRules.check(board.workflow(), work).rules().get(issue.state());
        return rule == null || !rule.role().readsAnothersWork() ? null : rule;
    }

    /** Why the run leaves the issue to the run of another story, worded within a line. */
    private static java.util.Optional<String> elsewhere(
            final Snapshot snapshot, final Run run, final String issue) {
        return RunGuards.elsewhere(snapshot, RunKeys.of(run), issue)
                .map(why -> "t" + why.substring(1, why.length() - 1));
    }

    /**
     * Why no run of the issue may be offered at its place, or null when one may: work held, the
     * issue no longer there for the run, or a person working it.
     */
    private static @Nullable String barred(
            final Snapshot snapshot,
            final Board board,
            final Run run,
            final Offer bound,
            final Issue issue) {
        final NextStep.Binding scope =
                new NextStep.Binding(
                        run.story(),
                        bound.binding().repository(),
                        List.of(issue.id()),
                        bound.binding().lead(),
                        bound.binding().state(),
                        bound.binding().mode(),
                        bound.binding().rule());
        final java.util.Optional<String> held =
                NextStep.heldStory(board, run.story(), List.of(issue.id()))
                        .or(() -> board.holdsWork(issue.id()));
        if (held.isPresent()) {
            return held.get();
        }
        if (!NextStep.keeps(board, scope)) {
            return NextStep.lost(scope);
        }
        if (issue.worker() == Worker.MANUAL) {
            return "a person works it";
        }
        final java.util.Optional<String> elsewhere = elsewhere(snapshot, run, issue.id());
        if (elsewhere.isPresent()) {
            return elsewhere.get();
        }
        if (!Takes.held(board, run.offers(), issue.id())) {
            return Takes.said(issue.state());
        }
        return null;
    }

    /**
     * Offers a reviewer at the kept place, reading the task bound there, while the issue stands in
     * the reviewer rule's state; a reviewer that cannot be offered asks the person why. The place
     * keeps the head reviewed once the reviewer starts, so one voided before its start leaves the
     * head to be offered again; while it waits, the place is still read, but no read offers a
     * second reviewer or a rework, and an end read there voids it. A reason given asks the person
     * with it and offers no reviewer.
     */
    private PlaceStep review(
            final Session session,
            final Snapshot snapshot,
            final Board board,
            final Run run,
            final Draft draft,
            final String issueId,
            final IssuePlace place,
            final Offer bound,
            final WorkRule rule,
            final @Nullable String unreviewable) {
        final Work work = rules.current();
        final Issue issue = board.issue(issueId).orElseThrow();
        String why =
                unreviewable != null ? unreviewable : barred(snapshot, board, run, bound, issue);
        if (why == null && NextStep.waitsForChildren(board, work, issue, issue.state())) {
            why = "its sub-issues have not reached " + issue.state();
        }
        if (why == null) {
            try {
                final Offer next =
                        parts.saves.offer(
                                NextStep.reviewer(
                                        board,
                                        run.story(),
                                        issue,
                                        issue.state(),
                                        rule,
                                        run.comment(),
                                        place.place(),
                                        place.task(),
                                        ReportIntake.said(place.place()),
                                        run.plan() != null),
                                run.story(),
                                run.plan());
                draft.offers.add(next);
                draft.placeOffers.add(next.id());
            } catch (final WorkRefusal | IllegalArgumentException cannotBuild) {
                why = "its reviewer cannot be offered: " + NextStep.said(cannotBuild);
            }
        }
        if (why != null) {
            draft.unavailable(
                    issueId,
                    draft.progress(issueId),
                    // Without a head no push is known, only that work stands there.
                    (unreviewable != null ? "work stands at " : "a new push stands at ")
                            + ReportIntake.said(place.place())
                            + ", but "
                            + why);
        }
        final RunSaves.Planned planned =
                parts.saves.save(
                        session,
                        true,
                        snapshot,
                        snapshot,
                        draft,
                        RunGuards.NOTHING,
                        null,
                        board,
                        issueId,
                        Basis.of(board),
                        RunReads.recheck(board, run.story(), Set.of(issueId)));
        return new PlaceStep(
                why != null || draft.progress(issueId).needsYou()
                        ? PlaceOutcome.NEEDS_YOU
                        : PlaceOutcome.READING_OFFERED,
                planned instanceof RunSaves.Flight flight ? flight : null);
    }

    /**
     * The words a rework at a place is given: each point kept open there, each part one plain line
     * of bounded length, the count of the points cut, and the findings' count.
     */
    private static String openPoints(final IssuePlace place, final ReviewOpen answer) {
        final IssuePlace.Review kept = Objects.requireNonNull(place.last(), "a kept answer");
        final StringBuilder words =
                new StringBuilder("Answer each point open at ")
                        .append(ReportIntake.said(place.place()))
                        .append(" of task ")
                        .append(place.task())
                        .append(", then push again:");
        for (final ReviewOpen.Point point : kept.points()) {
            final String path = point.path();
            final Integer line = point.line();
            words.append("\n- thread ")
                    .append(plain(point.thread(), 100))
                    .append(path == null ? " on the whole push" : " on " + plain(path, 200))
                    .append(path == null || line == null ? "" : ":" + line)
                    .append(", last by ")
                    .append(plain(point.lastBy(), 100));
        }
        if (kept.pointsTotal() > kept.points().size()) {
            words.append("\n- and ")
                    .append(kept.pointsTotal() - kept.points().size())
                    .append(" more");
        }
        if (answer.findings() > 0) {
            words.append("\n- ").append(answer.findings()).append(" findings no one answered");
        }
        return words.toString();
    }

    /** Text from outside as one plain line: control and format characters dropped, cut. */
    private static String plain(final String text, final int most) {
        final StringBuilder plain = new StringBuilder();
        text.codePoints()
                .filter(
                        c ->
                                !Character.isISOControl(c)
                                        && Character.getType(c) != Character.FORMAT
                                        && Character.getType(c) != Character.LINE_SEPARATOR
                                        && Character.getType(c) != Character.PARAGRAPH_SEPARATOR)
                .limit(most)
                .forEach(plain::appendCodePoint);
        return plain.toString();
    }

    /**
     * Why a read is not of the kept place, or null when it is. A task's record must be of the bound
     * task's container and workspace, at the place, a record naming no place, or a push in its own
     * repository, being at that task's own push; an answer must be asked for the bound task at the
     * place.
     */
    private static @Nullable String differs(
            final IssuePlace kept, final Offer bound, final PlaceRead found) {
        final String repository = bound.binding().repository();
        final String expected = "task " + kept.task() + " at " + ReportIntake.said(kept.place());
        return switch (found) {
            case PlaceRead.Recorded recorded -> {
                final TaskRecord task = recorded.record();
                final RunPlace place = task.place();
                final Role.Workspace kind = task.workspace();
                // A place kept for a task's own work is matched by a run at its own work alone.
                final boolean other =
                        kind != null
                                && kind
                                        != (kept.foreign()
                                                ? Role.Workspace.FOREIGN
                                                : Role.Workspace.OWN);
                final String in = task.repository();
                // Porelo names the repository by its own name for it, which may differ from the
                // board's; the container, started for this very offer, binds the record to it,
                // and a push the record names in its own repository is its own push.
                final RunPlace.GatePush push = place == null ? null : place.gatePush();
                final RunPlace at =
                        place == null
                                ? RunPlace.gate(null, kept.task())
                                : push != null && in != null && in.equals(push.repository())
                                        ? RunPlace.gate(null, push.name())
                                        : place;
                yield task.task().equals(bound.containerId())
                                && !other
                                && (kept.same(at, repository) || kept.forwardedFrom(at, repository))
                        ? null
                        : "Porelo's record of container "
                                + task.task()
                                + (kind == null ? "" : " in the workspace " + kind.word())
                                + (in == null ? "" : " in repository " + in)
                                + " at "
                                + ReportIntake.said(at)
                                + " is not of "
                                + expected
                                + (kept.foreign() ? " at another task's work" : " at its own work")
                                + " in repository "
                                + repository
                                + " in container "
                                + bound.containerId()
                                + ", where its work waits";
            }
            case PlaceRead.Unread unread ->
                    unread.task().equals(kept.task()) && kept.same(unread.place(), repository)
                            ? null
                            : "what is open was asked for task "
                                    + unread.task()
                                    + " at "
                                    + ReportIntake.said(unread.place())
                                    + ", not for "
                                    + expected
                                    + ", where its work waits";
            case PlaceRead.Forwarded forwarded ->
                    differs(
                            kept,
                            bound,
                            new PlaceRead.Opened(
                                    forwarded.gate(), forwarded.task(), forwarded.atGate()));
            case PlaceRead.Opened opened ->
                    opened.task().equals(kept.task()) && kept.same(opened.place(), repository)
                            ? null
                            : "what is open was read for task "
                                    + opened.task()
                                    + " at "
                                    + ReportIntake.said(opened.place())
                                    + ", not for "
                                    + expected
                                    + ", where its work waits";
        };
    }

    /**
     * The commit the gate still answers as approved while an issue waits for a reader of its ended
     * rework, where the task is known to have landed it before that end: no landing of the rework
     * will come. Null for any other read.
     */
    private static @Nullable String landedBefore(
            final Snapshot snapshot,
            final Board board,
            final Work work,
            final String issue,
            final IssuePlace kept,
            final Offer bound,
            final PlaceRead read) {
        final ReviewOpen gate =
                read instanceof PlaceRead.Forwarded forwarded
                        ? forwarded.atGate()
                        : read instanceof PlaceRead.Opened opened ? opened.answer() : null;
        final Ended ended = bound.ended();
        if (gate == null
                || kept.foreign()
                || kept.place().gatePush() == null
                || gate.decision() != ReviewOpen.Decision.APPROVED
                || gate.mergedCommit() == null
                || !gate.complete()
                || ended == null
                || !ended.landed().isEmpty()) {
            return null;
        }
        final WorkRule next =
                board.issue(issue)
                        .map(i -> WorkRules.check(board.workflow(), work).rules().get(i.state()))
                        .orElse(null);
        return next != null
                        && next.role().reads()
                        && !next.role().readsAnothersWork()
                        && IssueBuilds.landed(snapshot, kept.task()).contains(gate.mergedCommit())
                ? gate.mergedCommit()
                : null;
    }

    /**
     * Where a commit landed that no reader of the issue was started for: it was approved while a
     * rework waited or ran, so its landing, kept with an offer before the rework, brought none.
     * Nobody can tell whether that rework or the run before it pushed the commit, and it does not
     * matter, since nobody read it.
     *
     * @return the landings; empty where the rework did not end done, where a reader followed that
     *     landing, or where the run no longer tells, as for a build carried from an earlier run
     */
    private static List<NextStep.Landing> unread(
            final Run run, final Offer bound, final String issue, final String commit) {
        final List<Offer> holders =
                run.offers().stream()
                        .filter(
                                o ->
                                        o.status().equals("ENDED")
                                                && Objects.equals(o.task(), bound.task())
                                                && o.ended() != null
                                                && o.ended().landed().stream()
                                                        .anyMatch(l -> l.commit().equals(commit)))
                        .toList();
        return !IssueBuilds.built(bound)
                        || holders.isEmpty()
                        || holders.stream().anyMatch(holder -> readerFollowed(run, holder, issue))
                ? List.of()
                : Objects.requireNonNull(holders.getLast().ended()).landed();
    }

    /** Whether a reader of the issue that follows an offer started, or is no longer told of. */
    private static boolean readerFollowed(final Run run, final Offer build, final String issue) {
        return build.following().stream()
                .anyMatch(
                        id ->
                                run.offers().stream()
                                        .filter(o -> o.id().equals(id))
                                        .findFirst()
                                        .map(
                                                o ->
                                                        o.binding().reading()
                                                                && o.task() != null
                                                                && o.binding()
                                                                        .issues()
                                                                        .contains(issue))
                                        .orElse(true));
    }

    /**
     * Takes work that landed before the ended rework's end as that rework's landing, which offers
     * its one reader. An ask that the place could not be read ends with this complete read.
     */
    private PlaceStep readLanded(
            final Session session,
            final Snapshot snapshot,
            final Run run,
            final String issue,
            final Offer bound,
            final List<NextStep.Landing> landed) {
        final Draft draft = new Draft(run);
        final NextStep.Progress asked = draft.progress(issue);
        if (asked.needsYou()) {
            draft.progress.put(
                    issue,
                    new NextStep.Progress(
                            asked.rounds(), asked.findings(), false, "NONE", asked.answer()));
            RunSaves.written(session, snapshot, draft);
        }
        final ReportIntake.Step step =
                landedStep(
                        session,
                        Objects.requireNonNull(bound.task(), "a build's task"),
                        new Report(
                                bound.id(),
                                Event.LANDED,
                                Objects.requireNonNull(bound.containerId(), "a build's container"),
                                Objects.requireNonNullElse(bound.machine(), ""),
                                null,
                                landed));
        final boolean offered =
                step instanceof ReportIntake.Answered answered
                        && !answered.answer().tasks().isEmpty();
        return new PlaceStep(offered ? PlaceOutcome.READING_OFFERED : PlaceOutcome.NEEDS_YOU, null);
    }

    /**
     * What is read at the task's own pull request a forwarded gate push moved the work to: while
     * Porelo finds none from the task's branch, the work waits there unread, saying why, and is
     * read again until one opens.
     */
    private static PlaceRead ownRead(final IssuePlace kept, final PlaceRead.Forwarded forwarded) {
        final ReviewOpen own = forwarded.own();
        return own == null
                ? new PlaceRead.Unread(
                        kept.place(),
                        forwarded.task(),
                        "Porelo finds no pull request from the task's branch yet")
                : new PlaceRead.Opened(kept.place(), forwarded.task(), own);
    }

    /**
     * Whether a read of a forwarded gate push moves an author's kept place to its task's own pull
     * request: the push kept is the one read, for its task, and no reviewer rule reads the work,
     * whose reviewer reviews at the gate.
     */
    private static boolean forwardsToOwn(
            final Board board,
            final Work work,
            final String issue,
            final IssuePlace kept,
            final Offer bound,
            final PlaceRead.Forwarded forwarded) {
        return !kept.foreign()
                && kept.place().gatePush() != null
                && forwarded.task().equals(kept.task())
                && kept.same(forwarded.gate(), bound.binding().repository())
                && reviewerRule(board, work, issue) == null;
    }

    /**
     * Ends a stage's task: its issues moved with its saved result, or stay and ask the person,
     * saying why; an end before any hand-in is recorded as the offer's missing result.
     */
    static Snapshot endedStage(
            final Snapshot snapshot,
            final Draft draft,
            final Offer known,
            final String task,
            final Ended ended) {
        final HandedResults.Handed handed = HandedResults.told(snapshot, known.id());
        if (handed != null
                && (HandedResults.SAVED.equals(handed.status())
                        || HandedResults.again(handed)
                        || HandedResults.PENDING.equals(handed.status()))) {
            // A result that waits or may stand is handed in again, its issues where they are;
            // one whose save is still in flight moves them with that save.
            if (HandedResults.UNSURE.equals(handed.status())) {
                // The task that would hand it in again is gone; one that waits asks already.
                StageResults.unavailable(draft, handed.issues(), HandedResults.why(handed));
            }
            return snapshot;
        }
        // A task that did not finish says why in its own words, Porelo's among them.
        final boolean said = handed == null && !ended.finished() && !ended.why().isBlank();
        final String why =
                said ? "its task did not finish: " + line(ended.why()) : HandedResults.why(handed);
        // Of a result refused in part, the issues saved stand and ask nothing.
        final List<String> asking =
                handed != null && HandedResults.REFUSED.equals(handed.status())
                        ? handed.issues()
                        : known.binding().issues();
        for (final String id : asking) {
            final NextStep.Progress p = draft.progress.get(id);
            if (p != null) {
                draft.unavailable(id, p, why);
            }
        }
        return handed != null
                ? snapshot
                : HandedResults.with(
                        snapshot,
                        known.id(),
                        HandedResults.MISSING,
                        task,
                        known.binding().issues(),
                        List.of(),
                        "The task ended without handing in a result.");
    }

    /** The first line of words, at most {@value HandedResults#MOST_LINE} code points of it. */
    private static String line(final String words) {
        final String first = words.strip().lines().findFirst().orElse("");
        return first.codePointCount(0, first.length()) <= HandedResults.MOST_LINE
                ? first
                : first.substring(0, first.offsetByCodePoints(0, HandedResults.MOST_LINE));
    }

    /** Whether an offer's end is one a landing may follow: work that ended done and not landed. */
    static boolean takesLanding(final Offer offer) {
        final Ended ended = offer.ended();
        return ended != null
                && ended.landed().isEmpty()
                && offer.binding().role().pushesWork()
                && WorkEnds.judge(false, WorkEnds.Outcome.of(ended), ended.answer())
                        instanceof WorkEnds.Done;
    }

    /** Plans a landing report as one step under the record's lock; it writes no store item. */
    ReportIntake.Step landedStep(final Session outer, final String task, final Report report) {
        final List<NextStep.Landing> landed = report.landed();
        final Function<Session, ReportIntake.Step> step =
                session -> {
                    final Snapshot snapshot = parts.saves.read(session);
                    final Run run =
                            snapshot.runs().values().stream()
                                    .filter(
                                            r ->
                                                    r.offers().stream()
                                                            .anyMatch(
                                                                    o ->
                                                                            o.id().equals(
                                                                                            report
                                                                                                    .offer())))
                                    .findFirst()
                                    .orElseThrow(
                                            () ->
                                                    RunSaves.conflict(
                                                            task,
                                                            Event.LANDED,
                                                            "No offer answers this task."));
                    final PendingSave inFlight = run.pending();
                    if (inFlight != null) {
                        return new ReportIntake.Waiting(run.story(), inFlight.id());
                    }
                    final Offer known =
                            run.offers().stream()
                                    .filter(o -> o.id().equals(report.offer()))
                                    .findFirst()
                                    .orElseThrow();
                    if (!task.equals(known.task())
                            || !report.container().equals(known.containerId())
                            || known.machine() != null
                                    && !report.machine().equals(known.machine())) {
                        throw RunSaves.conflict(
                                task, Event.LANDED, "The report contradicts the task binding.");
                    }
                    final Ended ended = known.ended();
                    if (ended == null) {
                        throw RunSaves.conflict(task, Event.LANDED, "The task has not ended.");
                    }
                    if (!ended.landed().isEmpty()) {
                        throw RunSaves.conflict(
                                task, Event.LANDED, "The task's work has already landed.");
                    }
                    if (!takesLanding(known)) {
                        throw RunSaves.conflict(task, Event.LANDED, "The task did not end done.");
                    }
                    final Draft draft = new Draft(run);
                    final Board board = NoStoryRuns.with(store.board(), run);
                    // A reader is offered only for an issue the run took; one it holds no take of
                    // is another planner's.
                    final List<String> anothers =
                            known.binding().issues().stream()
                                    .filter(id -> !Takes.held(board, run.offers(), id))
                                    .toList();
                    // A run that is over keeps the landing and offers nothing more.
                    final boolean over = run.stopped() || run.halted();
                    final NextStep.Result next =
                            landedNext(
                                    board,
                                    RunSaves.without(
                                            known.binding(),
                                            known.binding().issues().stream()
                                                    .filter(
                                                            id ->
                                                                    over
                                                                            || reworkFollows(
                                                                                    run, known, id)
                                                                            || ReportIntake
                                                                                    .placeChanged(
                                                                                            draft
                                                                                                    .progress
                                                                                                    .get(
                                                                                                            id))
                                                                            || anothers.contains(
                                                                                    id))
                                                    .collect(java.util.stream.Collectors.toSet())),
                                    draft.progress,
                                    draft.comment,
                                    new NextStep.Build(task, landed),
                                    PlanChat.of(run.plan(), null),
                                    run.plan() != null);
                    draft.progress.putAll(next.progress());
                    draft.unavailable.putAll(next.unavailable());
                    anothers.stream()
                            .filter(draft.progress::containsKey)
                            .forEach(
                                    id ->
                                            draft.unavailable(
                                                    id,
                                                    draft.progress(id),
                                                    Takes.said(
                                                            board.issue(id)
                                                                    .map(Issue::state)
                                                                    .orElse("no state"))));
                    final List<String> readers = new ArrayList<>();
                    for (final NextStep.Planned planned : next.tasks()) {
                        final Offer offer = parts.saves.offer(planned, run.story(), run.plan());
                        draft.offers.add(offer);
                        readers.add(offer.id());
                    }
                    final List<String> following = new ArrayList<>(known.following());
                    following.addAll(readers);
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
                                    new Ended(
                                            ended.at(),
                                            ended.finished(),
                                            ended.why(),
                                            ended.answer(),
                                            ended.unpushed(),
                                            landed,
                                            ended.outcome()),
                                    known.fingerprint(),
                                    following,
                                    known.deferred(),
                                    known.refusal(),
                                    known.reviewAnyway(),
                                    known.reworkComment(),
                                    known.rework(),
                                    known.startRefusal(),
                                    known.claim(),
                                    known.judged()));
                    draft.compact(known.id());
                    final Run saved =
                            RunSaves.written(
                                    parts.saves.save(
                                            session,
                                            snapshot,
                                            draft,
                                            RunGuards.NOTHING,
                                            known.id(),
                                            board,
                                            null,
                                            Basis.none()));
                    return new ReportIntake.Answered(parts.saves.answer(saved, readers));
                };
        return step.apply(outer);
    }

    /**
     * Whether a rework of an issue was offered after its build and is not over: a person wrote a
     * point and approved the push all the same. Its own landing brings the one reader, since a
     * reader beside it would read work that changes, and move the issue under it.
     */
    private static boolean reworkFollows(final Run run, final Offer build, final String issue) {
        return run.offers().subList(run.offers().indexOf(build) + 1, run.offers().size()).stream()
                .anyMatch(
                        o ->
                                o.binding().role().pushesWork()
                                        && (o.status().equals("OFFERED")
                                                || o.status().equals("STARTED"))
                                        && o.binding().issues().contains(issue));
    }

    private NextStep.Result landedNext(
            final Board board,
            final NextStep.Binding binding,
            final Map<String, NextStep.Progress> progress,
            final String comment,
            final NextStep.Build build,
            final @Nullable String conversation,
            final boolean plan) {
        final Work work = rules.current();
        try {
            return NextStep.landed(
                    board, work, binding, progress, comment, build, conversation, plan);
        } catch (final WorkRefusal
                | IllegalArgumentException
                | UnsupportedOperationException cannotBuild) {
            return RunSaves.unavailable(binding, progress, cannotBuild);
        }
    }
}
