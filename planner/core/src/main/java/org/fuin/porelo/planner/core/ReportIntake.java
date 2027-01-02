package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * Takes what is reported of the planner's tasks: each report is kept once, replayed when sent
 * again, and settled on the run.
 */
final class ReportIntake {

    /** The store's refusals that come before it writes anything. */
    private static final Set<String> BEFORE_WRITING = StoreException.BEFORE_WRITING;

    private final PlanningStore store;
    private final ProjectRules rules;
    private final Record record;
    private final Clock clock;
    private final Set<String> waiting;

    /** Whether the plan of an id is known to have ended. */
    private final Predicate<String> planEnded;

    private final RunParts parts;

    ReportIntake(
            final RunParts parts,
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final Clock clock,
            final Set<String> waiting,
            final Predicate<String> planEnded) {
        this.parts = parts;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.clock = clock;
        this.waiting = waiting;
        this.planEnded = planEnded;
    }

    /**
     * Accepts one checked report, replaying an identical report without another save or judgment.
     */
    Answer report(final String task, final Report report) {
        WorkInputs.checkedReport(task, report);
        if (report.event() == Event.LANDED) {
            return parts.saves.landed(task, report);
        }
        return taken(report.offer(), session -> reportStep(session, task, report));
    }

    /**
     * Takes the landing of all the work a finished task had left unpushed: the end is judged again
     * as one whose work arrived.
     */
    Answer landedAfterAll(final String task, final Report report) {
        WorkInputs.checkedReport(task, report);
        final AtomicReference<@Nullable Set<String>> apart = new AtomicReference<>();
        return taken(report.offer(), session -> landedStep(session, task, report, apart));
    }

    /**
     * Takes a step until it is answered, and gives up each refused save of the offer's event that a
     * later judgment of it replaced, so it is not held for the person beside the one that stands.
     */
    private Answer taken(final String offer, final Function<Session, Step> taking) {
        final Set<String> refused = new LinkedHashSet<>();
        final Set<String> flown = new HashSet<>();
        try {
            return taken(offer, taking, refused, flown);
        } finally {
            final List<Run> runs = List.copyOf(record.latest().runs().values());
            // A save of this event left pending has an end nobody recorded, so nothing goes; one of
            // another task of the run, often under way beside it, holds nothing back.
            if (runs.stream()
                    .map(Run::pending)
                    .filter(Objects::nonNull)
                    .map(PendingSave::id)
                    .noneMatch(flown::contains)) {
                parts.saves.forget(
                        refused.stream()
                                .filter(
                                        group ->
                                                runs.stream()
                                                        .flatMap(run -> run.offers().stream())
                                                        .noneMatch(each -> refusedIn(each, group)))
                                .toList());
            }
        }
    }

    /** How often a save is judged anew for changes around its issues, so none goes on forever. */
    private static final int MOST_ELSEWHERE = 20;

    /** Whether one of the items is an issue the offer works. */
    private boolean works(final String offer, final List<String> items) {
        return record.latest().runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .filter(each -> each.id().equals(offer))
                .flatMap(each -> each.binding().issues().stream())
                .anyMatch(items::contains);
    }

    private static boolean holds(final Run run, final String offer) {
        return run.offers().stream().anyMatch(each -> each.id().equals(offer));
    }

    /** The refused saves the offer keeps its event under, each refused before writing. */
    private List<String> kept(final String offer) {
        return record.latest().runs().values().stream()
                .filter(run -> holds(run, offer))
                .flatMap(run -> resavable(run).stream().filter(group -> names(run, offer, group)))
                .toList();
    }

    private static boolean names(final Run run, final String offer, final String group) {
        return run.offers().stream()
                .anyMatch(each -> each.id().equals(offer) && refusedIn(each, group));
    }

    /**
     * Takes a step until it is answered, waiting for a save in flight and writing its own.
     *
     * @param refused takes each save of the offer's event refused before writing: those kept before
     *     a step, and this report's own, since another copy of the report may replace it before the
     *     next step
     * @param flown takes each save this report sends
     */
    private Answer taken(
            final String offer,
            final Function<Session, Step> taking,
            final Set<String> refused,
            final Set<String> flown) {
        boolean retried = false;
        int elsewhere = 0;
        @Nullable String waited = null;
        while (true) {
            refused.addAll(kept(offer));
            final Step step = parts.saves.locked(taking::apply);
            switch (step) {
                case Answered answered -> {
                    return answered.answer();
                }
                case Waiting wait -> {
                    waitFor(wait.story(), wait.id(), waited);
                    waited = wait.id();
                }
                case Flying flying -> {
                    flown.add(flying.flight().group().id());
                    try {
                        return parts.saves.answer(
                                parts.saves.land(flying.flight(), refused::add),
                                flying.following());
                    } catch (final StoreException.Changed moved) {
                        // Nothing was written, and the event stands with the refusal; the store
                        // holds the items named read anew, so the event is judged once more on
                        // them by the next step, as its identical resend would be. A store that
                        // lost its board would read it whole there, so it is refused.
                        if (store.held().isEmpty()) {
                            throw moved;
                        }
                        // What the offer works is judged anew once; its story and the issues around
                        // it change with every task that ends beside it, by the planner's own
                        // saves.
                        if (works(offer, moved.ids())) {
                            if (retried || !flying.retriable()) {
                                throw moved;
                            }
                            retried = true;
                        } else if (++elsewhere > MOST_ELSEWHERE) {
                            throw moved;
                        }
                    }
                }
            }
        }
    }

    /**
     * What one step of a report under the record's lock leads to: an answer, a save whose commands
     * are written once the lock is let go, or a wait for the story's save in flight.
     */
    sealed interface Step permits Answered, Flying, Waiting {}

    /**
     * A report answered under the lock.
     *
     * @param answer the answer
     */
    record Answered(Answer answer) implements Step {}

    /**
     * A report whose save flies.
     *
     * @param flight the save
     * @param following the offers that follow it
     * @param retriable whether a {@code Changed} refusal naming an issue the offer works is judged
     *     once more
     */
    private record Flying(RunSaves.Flight flight, List<String> following, boolean retriable)
            implements Step {}

    /**
     * A report that met its story's save in flight.
     *
     * @param story the story
     * @param id the id of the save in flight
     */
    record Waiting(String story, String id) implements Step {}

    /** Plans a report as one step under the record's lock. */
    private Step reportStep(final Session session, final String task, final Report report) {
        final Snapshot snapshot = parts.saves.read(session);
        final Run run =
                snapshot.runs().values().stream()
                        .filter(
                                r ->
                                        r.offers().stream()
                                                .anyMatch(o -> o.id().equals(report.offer())))
                        .findFirst()
                        .orElseThrow(() -> WorkRefusal.taskNotAnswered(task, report.offer()));
        final PendingSave inFlight = run.pending();
        if (inFlight != null) {
            // The run stands tentative while its save is in flight: nothing is judged or
            // answered from it until that save is settled.
            return new Waiting(run.story(), inFlight.id());
        }
        final Offer known =
                run.offers().stream()
                        .filter(o -> o.id().equals(report.offer()))
                        .findFirst()
                        .orElseThrow();
        if (known.status().equals("VOID")) {
            if (report.event() == Event.REFUSED && known.startRefusal() != null) {
                // The refusal that ended the offer, sent again.
                return new Answered(parts.saves.answer(run, known.following()));
            }
            throw WorkRefusal.taskNotAnswered(task, report.offer());
        }
        if (report.event() == Event.REFUSED) {
            if (known.status().equals("STARTED")) {
                throw RunSaves.conflict(task, report.event(), "Porelo started the offered task.");
            }
            if (!known.status().equals("OFFERED") || known.startRefusal() != null) {
                // An offer that ended or was refused already keeps what it has; the report is a
                // resend, answered as one.
                return new Answered(parts.saves.answer(run, known.following()));
            }
            final Board board = NoStoryRuns.with(store.board(), run);
            if (!NextStep.owns(board, run.offers(), known.binding()) || asksAlready(run, known)) {
                // An offer whose issues were moved away by hand, or whose issues all ask the
                // person already, keeps nothing of the refusal: the report is answered as a
                // resend, so nothing is raised that no Start of it could clear or that hides the
                // refusal which made the issue ask. What it took still goes back.
                final Claim taken = known.claim();
                if (taken == null || taken.owedBack()) {
                    return new Answered(parts.saves.answer(run, known.following()));
                }
                final Draft owing = new Draft(run);
                owing.set(known.withClaim(taken.owed()));
                final Run owed = owing.freeze();
                final Snapshot next = RunSaves.replace(snapshot, owed);
                session.preflight(next);
                session.write(next);
                return new Answered(parts.saves.answer(owed, known.following()));
            }
            final Judged judged = judge(snapshot, run, known, task, report, board);
            return step(
                    parts.saves.saved(session, snapshot, judged, board), judged.following(), true);
        }
        if (known.task() != null
                && (!task.equals(known.task())
                        || !report.container().equals(known.containerId())
                        || known.machine() != null && !report.machine().equals(known.machine()))) {
            throw RunSaves.conflict(
                    task, report.event(), "The report contradicts the task binding.");
        }
        if (report.event() == Event.STARTED && known.task() != null) {
            // Only the start itself is judged again; a start resent after the task's end is
            // answered with what stands, so the end is never undone.
            if (known.status().equals("STARTED") && unsaved(run, known)) {
                return again(session, snapshot, run, known, task, report, "SAVE_REFUSED", Set.of());
            }
            replayFailure(known);
            final String waits = waitsForAgain(run, known, task);
            if (waits != null) {
                // The person started the author's task again by hand at the place its work waits
                // at: the run works there, its end stands.
                return runAgain(session, snapshot, run, known, waits, clock.instant().toString());
            }
            return new Answered(parts.saves.answer(run, known.following()));
        }
        if (report.event() != Event.STARTED && !known.status().equals("STARTED")) {
            final boolean same =
                    known.status().equals(report.event().name())
                            && known.fingerprint().equals(RunSaves.fingerprint(report));
            if (same && unsaved(run, known)) {
                return again(session, snapshot, run, known, task, report, "SAVE_REFUSED", Set.of());
            }
            if (same) {
                // The author's own end resent, never the end of a run started by hand since.
                replayFailure(known);
                return new Answered(parts.saves.answer(run, known.following()));
            }
            final String rerun = runningAgain(run, known);
            if (rerun != null) {
                // A run started by hand ends whatever it pushed; the place reads that push.
                return runAgain(session, snapshot, run, known, rerun, null);
            }
            if (report.event() == Event.STOPPED
                    && known.status().equals("ENDED")
                    && !unsaved(run, known)) {
                // The stop of a task whose end is recorded, as of its container kept after the
                // end, changes nothing and is answered as the end's resend is: with what stands,
                // or with the end's kept refusal. While the end's save waits to be sent again, the
                // stop stays a conflict, so the end's own resend still saves it.
                replayFailure(known);
                return new Answered(parts.saves.answer(run, known.following()));
            }
            throw RunSaves.conflict(
                    task, report.event(), "The task has not started or already ended differently.");
        }
        if (report.event() == Event.STARTED && (run.stopped() || run.halted())) {
            throw WorkRefusal.taskNotAnswered(task, report.offer());
        }
        if (report.event() == Event.STARTED && authorsOwn(run, known, task)) {
            throw RunSaves.conflict(
                    task,
                    report.event(),
                    "A task that reads another's work starts under a task of its own, never the"
                            + " one whose work it reads.");
        }
        final Board board = NoStoryRuns.with(store.board(), run);
        final Judged judged = judge(snapshot, run, known, task, report, board);
        return step(parts.saves.saved(session, snapshot, judged, board), judged.following(), true);
    }

    /**
     * Judges the end of a task again whose unpushed work landed whole since.
     *
     * @param judged holds the issues that take no step from it once it was judged, so a judgment
     *     anew after a refusal before writing leaves the same ones alone
     */
    private Step landedStep(
            final Session session,
            final String task,
            final Report report,
            final AtomicReference<@Nullable Set<String>> judged) {
        final Snapshot snapshot = parts.saves.read(session);
        final Run run =
                snapshot.runs().values().stream()
                        .filter(
                                r ->
                                        r.offers().stream()
                                                .anyMatch(o -> o.id().equals(report.offer())))
                        .findFirst()
                        .orElseThrow(() -> WorkRefusal.taskNotAnswered(task, report.offer()));
        final PendingSave inFlight = run.pending();
        if (inFlight != null) {
            return new Waiting(run.story(), inFlight.id());
        }
        final Offer known =
                run.offers().stream()
                        .filter(o -> o.id().equals(report.offer()))
                        .findFirst()
                        .orElseThrow();
        final Ended saved = known.ended();
        final Ended ended = report.ended();
        final Set<String> left = judged.get();
        if (left != null && saved != null && unsaved(run, known)) {
            return again(
                    session,
                    snapshot,
                    run,
                    known,
                    task,
                    new Report(
                            known.id(),
                            Event.ENDED,
                            report.container(),
                            Objects.requireNonNullElse(known.machine(), report.machine()),
                            saved),
                    "SAVE_REFUSED",
                    left);
        }
        final Set<String> asking = askingForLeftWork(run, known);
        if (!task.equals(known.task())
                || !report.container().equals(known.containerId())
                || saved == null
                || ended == null
                || ended.landed().isEmpty()
                || WorkEnds.Outcome.of(ended) != WorkEnds.Outcome.DONE
                || asking.isEmpty()) {
            throw RunSaves.conflict(task, Event.LANDED, "No issue waits for this work to land.");
        }
        final List<NextStep.Landing> landed = new ArrayList<>(saved.landed());
        landed.addAll(ended.landed());
        final Set<String> apart = new HashSet<>(known.binding().issues());
        apart.removeAll(asking);
        judged.set(apart);
        final Ended arrived =
                new Ended(
                        ended.at(),
                        ended.finished(),
                        ended.why(),
                        ended.answer(),
                        0,
                        landed,
                        ended.outcome());
        return again(
                session,
                snapshot,
                run,
                known,
                task,
                new Report(
                        known.id(),
                        Event.ENDED,
                        report.container(),
                        Objects.requireNonNullElse(known.machine(), report.machine()),
                        arrived),
                WorkEnds.Outcome.of(saved).name(),
                apart);
    }

    /**
     * The issues of a builder's end that left work not landed which still ask the person for
     * exactly that; one answered or moved on since is not taken up again.
     */
    static Set<String> askingForLeftWork(final Run run, final Offer offer) {
        final Ended ended = offer.ended();
        if (run.stopped()
                || run.halted()
                || !offer.status().equals("ENDED")
                || ended == null
                || !author(offer)) {
            return Set.of();
        }
        final WorkEnds.Outcome outcome = WorkEnds.Outcome.of(ended);
        if (!outcome.leftWork()) {
            return Set.of();
        }
        return offer.binding().issues().stream()
                .filter(
                        id -> {
                            final NextStep.Progress p = run.issues().get(id);
                            return p != null && p.needsYou() && p.reason().equals(outcome.name());
                        })
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * The issue whose work waits at a place kept for the task given, whose last author run is the
     * ended offer given, and which no run started by hand works at yet; null when there is none or
     * the run is stopped or halted.
     */
    private @Nullable String waitsForAgain(final Run run, final Offer known, final String task) {
        if (run.stopped() || run.halted()) {
            return null;
        }
        final List<String> issues =
                run.places().entrySet().stream()
                        .filter(
                                e ->
                                        e.getValue().again() == null
                                                && kept(e.getValue(), known, task))
                        .map(Map.Entry::getKey)
                        .toList();
        if (issues.isEmpty()) {
            return null;
        }
        final Board board = NoStoryRuns.with(store.board(), run);
        return issues.stream()
                .filter(i -> ReadingPlaces.stillWaits(board, run, i))
                .findFirst()
                .orElse(null);
    }

    /** The issue whose kept place a run started by hand in the ended offer's task works at. */
    private static @Nullable String runningAgain(final Run run, final Offer known) {
        final String task = known.task();
        return task == null
                ? null
                : run.places().entrySet().stream()
                        .filter(
                                e ->
                                        e.getValue().again() != null
                                                && kept(e.getValue(), known, task))
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse(null);
    }

    /** Whether a place is kept for the task's author whose last run there is the offer given. */
    static boolean kept(final IssuePlace place, final Offer offer, final String task) {
        return !place.foreign()
                && place.task().equals(task)
                && place.authorRuns().getLast().equals(offer.id());
    }

    /**
     * Records that a run started by hand works at an issue's kept place since the time given, or
     * that it ended, and answers what stands of the offer.
     */
    private Step runAgain(
            final Session session,
            final Snapshot snapshot,
            final Run run,
            final Offer known,
            final String issue,
            final @Nullable String since) {
        final Draft draft = new Draft(run);
        final IssuePlace kept = Objects.requireNonNull(run.places().get(issue), "a kept place");
        draft.places.put(issue, kept.runAgain(notBeforeAuthorsEnd(run, kept, since)));
        final Run next = draft.freeze();
        session.write(RunSaves.replace(snapshot, next));
        return new Answered(parts.saves.answer(next, known.following()));
    }

    /**
     * The time a run started by hand is kept from: the planner's clock, or the end of the place's
     * last author run when the reporting task's clock stood ahead of it.
     */
    private static @Nullable String notBeforeAuthorsEnd(
            final Run run, final IssuePlace kept, final @Nullable String since) {
        if (since == null || kept.authorRuns().isEmpty()) {
            return since;
        }
        final String last = kept.authorRuns().getLast();
        return run.offers().stream()
                .filter(o -> o.id().equals(last) && o.ended() != null)
                .map(o -> WorkInputs.reportedAt(Objects.requireNonNull(o.ended()).at()))
                .filter(end -> end.isAfter(Instant.parse(since)))
                .findFirst()
                .map(Instant::toString)
                .orElse(since);
    }

    /** The step a planned save leads to. */
    private Step step(
            final RunSaves.Planned planned, final List<String> following, final boolean retry) {
        return switch (planned) {
            case RunSaves.Written written ->
                    new Answered(parts.saves.answer(written.run(), following));
            case RunSaves.Flight flight -> new Flying(flight, following, retry);
        };
    }

    /**
     * Waits for the story's save in flight to be settled, at most the record's bound; refused as
     * busy when it is not, when it stands still after a wait, or when another report of the story
     * already waits.
     */
    void waitFor(final String story, final String id, final @Nullable String waited) {
        if (id.equals(waited) || !waiting.add(story)) {
            throw new StoreException.Busy("");
        }
        try {
            if (!record.awaitEnded(id)) {
                throw new StoreException.Busy("");
            }
        } finally {
            waiting.remove(story);
        }
    }

    /**
     * Whether an offer's event stands recorded with a refusal the store gave before it wrote
     * anything, so the task's next identical report saves what its judgment planned once more.
     */
    static boolean unsaved(final Run run, final Offer known) {
        final SaveFailure refusal = known.refusal();
        return !run.halted() && refusal != null && BEFORE_WRITING.contains(refusal.name());
    }

    /** The saves a run takes to save again, each once in its offers' order. */
    static List<String> resavable(final Run run) {
        if (run.pending() != null) {
            return List.of();
        }
        return run.offers().stream()
                .map(Offer::refusal)
                .filter(Objects::nonNull)
                .map(SaveFailure::group)
                .filter(Objects::nonNull)
                .filter(group -> kept(run, group) != null)
                .distinct()
                .toList();
    }

    boolean resavable(final String group) {
        return record.latest().runs().values().stream()
                .anyMatch(run -> run.pending() == null && kept(run, group) != null);
    }

    Board resave(final String group) {
        return resave(group, id -> true);
    }

    Board resave(final String group, final Predicate<String> stands) {
        // The group is the one key: the run is whichever names it in a refusal it keeps.
        final String story =
                record.latest().runs().values().stream()
                        .filter(run -> run.offers().stream().anyMatch(o -> refusedIn(o, group)))
                        .map(RunKeys::of)
                        .findFirst()
                        .orElseThrow(() -> WorkRefusal.saveOfRun(group));
        @Nullable String waited = null;
        while (true) {
            // The kept event is found by its group anew at each step, so one a repeated report or
            // an earlier resave saved meanwhile is refused, never saved a second time.
            final Step step =
                    parts.saves.locked(
                            session -> {
                                final Run run = parts.saves.read(session).runs().get(story);
                                if (run == null) {
                                    throw WorkRefusal.noSuchStory(RunKeys.story(story));
                                }
                                final PendingSave inFlight = run.pending();
                                if (inFlight != null) {
                                    return new Waiting(story, inFlight.id());
                                }
                                final RunGuards.InFlight beside =
                                        RunGuards.inFlight(
                                                parts.saves.read(session),
                                                run.issues().keySet(),
                                                Set.of(run.story()));
                                if (beside != null) {
                                    return new Waiting(RunKeys.of(beside.run()), beside.save());
                                }
                                final KeptEvent kept = kept(run, group);
                                if (kept == null) {
                                    throw WorkRefusal.runChanged(
                                            run.story(),
                                            "The run keeps no event refused before writing under"
                                                    + " this save.");
                                }
                                return reportStep(session, kept.task(), kept.report());
                            });
            switch (step) {
                case Answered answered -> {
                    return store.board();
                }
                case Waiting wait -> {
                    waitFor(wait.story(), wait.id(), waited);
                    waited = wait.id();
                }
                case Flying flying -> {
                    try {
                        parts.saves.land(flying.flight());
                    } catch (final RuntimeException refused) {
                        throw RunSaves.settledAfter(
                                refused,
                                () ->
                                        keptUnder(
                                                story,
                                                flying.flight().group().id(),
                                                group,
                                                stands));
                    }
                    return store.board();
                }
            }
        }
    }

    private static boolean refusedIn(final Offer offer, final String group) {
        final SaveFailure refusal = offer.refusal();
        return refusal != null && group.equals(refusal.group());
    }

    /**
     * Names a kept event's refusal under the group it was resaved from again, when its resave's
     * group was refused before writing but the outbox keeps no such group, so the owner account can
     * send it again from the group that still stands.
     */
    private void keptUnder(
            final String story,
            final String resaved,
            final String group,
            final Predicate<String> stands) {
        if (stands.test(resaved)) {
            return;
        }
        record.locked(
                session -> {
                    final Snapshot snapshot = parts.saves.read(session);
                    final Run run = snapshot.runs().get(story);
                    if (run == null || run.pending() != null) {
                        return false;
                    }
                    final Draft draft = new Draft(run);
                    boolean named = false;
                    for (final Offer offer : run.offers()) {
                        final SaveFailure refusal = offer.refusal();
                        if (refusal != null
                                && resaved.equals(refusal.group())
                                && unsaved(run, offer)) {
                            draft.set(refused(offer, refusal.naming(group)));
                            named = true;
                        }
                    }
                    if (named) {
                        session.write(RunSaves.replace(snapshot, draft.freeze()));
                    }
                    return named;
                });
    }

    /** An offer with its kept refusal replaced. */
    private static Offer refused(final Offer o, final SaveFailure refusal) {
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
                refusal,
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal(),
                o.claim(),
                o.judged());
    }

    /**
     * A task's event kept with a refusal the store gave before writing, as its identical report.
     *
     * @param task the task bound to the offer
     * @param report the report the event was judged on
     */
    private record KeptEvent(String task, Report report) {}

    /**
     * The event a run keeps refused before writing under the group named: found on the offer whose
     * kept refusal names the group, which the refused save's mark was named by too; null for a
     * halted run, a group no refusal names, or a refusal that may have written.
     */
    static @Nullable KeptEvent kept(final Run run, final String group) {
        for (final Offer offer : run.offers()) {
            final SaveFailure refusal = offer.refusal();
            final String task = offer.task();
            final String container = offer.containerId();
            // As for the task's repeated report, a halted run keeps no event to save again.
            if (refusal == null
                    || !group.equals(refusal.group())
                    || !unsaved(run, offer)
                    || task == null
                    || container == null) {
                continue;
            }
            final @Nullable Event event =
                    switch (offer.status()) {
                        case "STARTED" -> Event.STARTED;
                        case "ENDED" -> Event.ENDED;
                        case "STOPPED" -> Event.STOPPED;
                        default -> null;
                    };
            if (event == null) {
                return null;
            }
            return new KeptEvent(
                    task,
                    new Report(
                            offer.id(),
                            event,
                            container,
                            Objects.requireNonNullElse(offer.machine(), "unknown"),
                            offer.ended()));
        }
        return null;
    }

    /**
     * Judges an event the store refused before writing once more, on the board read now, from the
     * offer as it stood before the event, and saves it; a state the board already holds writes
     * nothing, and a save that stands clears the refusal. The ask of its issues for the reason
     * {@code asked} ends with it; the issues {@code apart} keep what stands of them.
     */
    private Step again(
            final Session session,
            final Snapshot snapshot,
            final Run run,
            final Offer known,
            final String task,
            final Report report,
            final String asked,
            final Set<String> apart) {
        final boolean start = report.event() == Event.STARTED;
        if (start && run.stopped()) {
            throw WorkRefusal.taskNotAnswered(task, report.offer());
        }
        final Offer before =
                new Offer(
                        known.id(),
                        known.arguments(),
                        known.binding(),
                        start ? "OFFERED" : "STARTED",
                        start ? null : known.task(),
                        start ? null : known.containerId(),
                        start ? null : known.machine(),
                        known.since(),
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null,
                        known.reviewAnyway(),
                        known.reworkComment(),
                        known.rework(),
                        known.startRefusal(),
                        known.claim(),
                        known.judged());
        final Draft draft = new Draft(run);
        draft.set(before);
        known.binding()
                .issues()
                .forEach(
                        id ->
                                draft.progress.computeIfPresent(
                                        id,
                                        (key, p) ->
                                                p.reason().equals(asked)
                                                        ? new NextStep.Progress(
                                                                p.rounds(),
                                                                p.findings(),
                                                                false,
                                                                "NONE",
                                                                p.answer())
                                                        : p));
        final Run reverted = draft.freeze();
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        runs.put(RunKeys.of(run), reverted);
        final Snapshot base = snapshot.withRuns(snapshot.generation(), runs);
        final Board board = NoStoryRuns.with(store.board(), run);
        final Judged judged = judge(base, reverted, before, task, report, board, apart);
        return step(parts.saves.saved(session, snapshot, judged, board), judged.following(), false);
    }

    /** An event's judgment on one board: the record and run to save and the store's writes. */
    record Judged(
            Snapshot recorded, Draft draft, Writes writes, String offer, List<String> following) {}

    /** Judges a task's start or end on one board, refusing an event that board no longer allows. */
    Judged judge(
            final Snapshot snapshot,
            final Run run,
            final Offer known,
            final String task,
            final Report report,
            final Board board) {
        return judge(snapshot, run, known, task, report, board, Set.of());
    }

    /** As the other, with the issues {@code apart} taking no step from the event. */
    private Judged judge(
            final Snapshot snapshot,
            final Run run,
            final Offer known,
            final String task,
            final Report report,
            final Board board,
            final Set<String> apart) {
        final Draft draft = new Draft(run);
        Snapshot recorded = snapshot;
        Writes writes = RunGuards.NOTHING;
        Offer accepted;
        final List<String> following = new ArrayList<>();
        final StartRefusal refused = report.refusal();
        if (refused != null) {
            return refused(snapshot, draft, known, task, refused, run);
        }
        if (report.event() == Event.STARTED) {
            if (!NextStep.owns(board, run.offers(), known.binding())) {
                throw RunSaves.conflict(task, report.event(), "The offered ownership has changed.");
            }
            for (final Run other : snapshot.runs().values()) {
                if (!other.story().equals(run.story())) {
                    final List<String> owners =
                            other.offers().stream()
                                    .filter(o -> o.status().equals("STARTED"))
                                    .filter(
                                            o ->
                                                    o.binding().issues().stream()
                                                            .anyMatch(
                                                                    known.binding().issues()
                                                                            ::contains))
                                    .map(o -> String.valueOf(o.task()))
                                    .toList();
                    if (!owners.isEmpty()) {
                        throw WorkRefusal.workRunning(other.story(), owners);
                    }
                }
            }
            if (snapshot.runs().values().stream()
                    .flatMap(r -> r.offers().stream())
                    .anyMatch(
                            o ->
                                    task.equals(o.task())
                                            && !resumes(snapshot, run, known, task, o))) {
                throw RunSaves.conflict(task, report.event(), "The task is already bound.");
            }
            writes = NextStep.started(board, run.offers(), known.binding());
            // Issues already in the working state that no take of the run holds are another
            // planner's: the task is not refused, but nothing moves them and the person is asked.
            final Map<String, String> anothers = Takes.anothers(board, run.offers(), known);
            final Claim claim = taken(board, run, known, writes);
            if (known.arguments().atAnothersWork()) {
                reviewing(draft, known);
            }
            // The Start went through after Porelo refused one, or after no key was left: nothing
            // stands against it.
            final boolean wasRefused = known.startRefusal() != null;
            known.binding()
                    .issues()
                    .forEach(
                            id ->
                                    draft.progress.computeIfPresent(
                                            id,
                                            (key, p) ->
                                                    WorkRun.forKey(p.reason())
                                                                    || wasRefused
                                                                            && (p.reason()
                                                                                            .equals(
                                                                                                    WorkRun
                                                                                                            .START_REFUSED)
                                                                                    || p.reason()
                                                                                            .equals(
                                                                                                    WorkRun
                                                                                                            .PLACE_CHANGED))
                                                            ? new NextStep.Progress(
                                                                    p.rounds(),
                                                                    p.findings(),
                                                                    false,
                                                                    "NONE",
                                                                    p.answer())
                                                            : p));
            anothers.forEach((id, why) -> draft.unavailable(id, draft.progress(id), why));
            accepted =
                    new Offer(
                                    known.id(),
                                    known.arguments(),
                                    known.binding(),
                                    "STARTED",
                                    task,
                                    report.container(),
                                    report.machine(),
                                    started(snapshot, known, task, report),
                                    null,
                                    "",
                                    List.of(),
                                    List.of(),
                                    null)
                            .withClaim(
                                    claim == null
                                            ? null
                                            : new Claim(
                                                    claim.from(),
                                                    claim.startSent(),
                                                    false,
                                                    claim.marks()));
            // A task at work holds what the offer took, so nothing of it is owed back any more.

        } else {
            accepted =
                    new Offer(
                                    known.id(),
                                    known.arguments(),
                                    known.binding(),
                                    report.event().name(),
                                    task,
                                    report.container(),
                                    report.machine(),
                                    known.since(),
                                    report.ended(),
                                    RunSaves.fingerprint(report),
                                    List.of(),
                                    List.of(),
                                    null)
                            .withClaim(known.claim());
            draft.set(accepted);
            if (run.stopped() || run.halted() || report.event() == Event.STOPPED) {
                known.binding()
                        .issues()
                        .forEach(
                                id ->
                                        draft.progress.computeIfPresent(
                                                id,
                                                (key, value) ->
                                                        value.attention(
                                                                run.halted()
                                                                        ? "SAVE_REFUSED"
                                                                        : ReportedTasks.stopReason(
                                                                                snapshot, run,
                                                                                known))));
            } else {
                final Ended ended = report.ended();
                if (ended == null) {
                    throw WorkRefusal.invalidSettings();
                }
                // At another task's work the place is read for what the task found there; its
                // answer holds no findings.
                final boolean reviewer = known.arguments().atAnothersWork();
                known.binding()
                        .issues()
                        .forEach(
                                id -> {
                                    final NextStep.Progress p = draft.progress.get(id);
                                    if (p != null && known.binding().role().answersWithFindings()) {
                                        draft.progress.put(
                                                id,
                                                new NextStep.Progress(
                                                        p.rounds(),
                                                        p.findings(),
                                                        p.needsYou(),
                                                        p.reason(),
                                                        ended.answer()));
                                    }
                                });
                List<String> deferred = List.of();
                if (reviewer) {
                    ended(draft, known, ended);
                } else if (RunSaves.staged(known.binding())) {
                    // The store moved the issues when it saved the result; without
                    // one, they stay where the stage works on them.
                    recorded = ReadingPlaces.endedStage(snapshot, draft, known, task, ended);
                } else {
                    final WorkEnds.Judgment judgment =
                            WorkEnds.judge(
                                    known.binding().reading(),
                                    WorkEnds.Outcome.of(ended),
                                    ended.answer());
                    final boolean authored = judgment instanceof WorkEnds.Done && author(known);
                    final boolean atGate = authored && ended.landed().isEmpty();
                    // Work landed on the task's own branch, by the gate's forwarding before the
                    // end was read or with no gate at all, goes on at the task's own pull request.
                    final boolean atOwn =
                            authored
                                    && ended.landed().stream()
                                            .anyMatch(l -> l.branch().equals("porelo/" + task));
                    // An issue whose kept push still waits takes no step from another's end,
                    // landed or not.
                    final Map<String, String> elsewhere =
                            new LinkedHashMap<>(
                                    authored ? elsewhere(draft, known, task) : Map.of());
                    elsewhere.keySet().removeAll(apart);
                    // Only what the run took moves on; an issue another planner took stays.
                    final Map<String, String> anothers =
                            new LinkedHashMap<>(Takes.anothers(board, run.offers(), known));
                    anothers.keySet().removeAll(elsewhere.keySet());
                    anothers.keySet().removeAll(apart);
                    final Set<String> left = new HashSet<>(elsewhere.keySet());
                    left.addAll(anothers.keySet());
                    left.addAll(apart);
                    final NextStep.Result next =
                            parts.saves.next(
                                    board,
                                    RunSaves.without(known.binding(), left),
                                    judgment,
                                    draft.progress,
                                    draft.comment,
                                    new NextStep.Build(task, ended.landed()),
                                    PlanChat.of(run.plan(), null),
                                    run.plan() != null);
                    draft.progress.putAll(next.progress());
                    draft.unavailable.putAll(next.unavailable());
                    writes = next.writes();
                    deferred = next.deferred();
                    elsewhere.forEach(
                            (id, why) -> {
                                draft.progress.put(
                                        id, draft.progress(id).attention(WorkRun.PLACE_CHANGED));
                                draft.unavailable.put(id, why);
                            });
                    anothers.forEach((id, why) -> draft.unavailable(id, draft.progress(id), why));
                    if (atGate) {
                        keepPlaces(
                                draft,
                                known,
                                IssuePlace.atGate(task, known.id()),
                                writes,
                                deferred,
                                left);
                    } else if (atOwn) {
                        // A task offered for the landed work reads it where it landed, and an
                        // issue whose next step is unavailable asks the person: no place waits.
                        final Set<String> read = new HashSet<>(left);
                        next.tasks().forEach(p -> read.addAll(p.task().issues()));
                        read.addAll(next.unavailable().keySet());
                        known.binding().issues().stream()
                                .filter(read::contains)
                                .filter(id -> !left.contains(id))
                                .forEach(draft.places::remove);
                        keepPlaces(
                                draft,
                                known,
                                IssuePlace.atGate(task, known.id()).forwarded(),
                                writes,
                                deferred,
                                read);
                    } else if (authored) {
                        // Its work landed: no place of its issues waits for it any more.
                        known.binding().issues().stream()
                                .filter(id -> !left.contains(id))
                                .forEach(draft.places::remove);
                    }
                    for (final NextStep.Planned planned : next.tasks()) {
                        final Offer offer = parts.saves.offer(planned, run.story(), run.plan());
                        draft.offers.add(offer);
                        following.add(offer.id());
                    }
                }
                accepted =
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
                                        following,
                                        deferred,
                                        null)
                                .withClaim(accepted.claim());
            }
        }
        draft.set(accepted);
        if (reworksByItself(run, draft, accepted)) {
            ReadingChoices.rework(
                    parts.saves, snapshot, board, rules.current(), draft, run, accepted, following);
        } else if (readsAgainByItself(run, draft, accepted)) {
            ReadingChoices.again(
                    parts.saves, snapshot, board, rules.current(), draft, run, accepted, following);
        }
        writes = parts.saves.reconcile(board, draft, writes, following);
        draft.setFollowing(accepted.id(), following);
        draft.compact(accepted.id());
        return new Judged(recorded, draft, writes, accepted.id(), following);
    }

    /**
     * Whether a reading's end leads to its rework without the person: it stopped for blocking
     * findings with reading rounds left, in a run whose plan is not known to have ended.
     */
    private boolean reworksByItself(final Run run, final Draft draft, final Offer ended) {
        final String plan = run.plan();
        return plan != null
                && ended.status().equals("ENDED")
                && landedReader(ended)
                && draft.progress(ended.binding().issues().getFirst())
                        .reason()
                        .equals("BLOCKING_FINDINGS")
                && !planEnded.test(plan);
    }

    /**
     * Whether a reading's end leads to a second reading without the person: its findings blocks may
     * disagree on what blocks, in a run whose plan is not known to have ended, and it is not itself
     * such a second reading, which alone follows a reading's end.
     */
    private boolean readsAgainByItself(final Run run, final Draft draft, final Offer ended) {
        final String plan = run.plan();
        final @Nullable Ended end = ended.ended();
        if (plan == null
                || end == null
                || !ended.status().equals("ENDED")
                || !landedReader(ended)
                || planEnded.test(plan)) {
            return false;
        }
        final NextStep.Progress progress = draft.progress(ended.binding().issues().getFirst());
        return progress.rounds().stopped()
                && progress.reason().equals(WorkEnds.Reason.INVALID_FINDINGS.name())
                && WorkEnds.disagree(end.answer())
                && run.offers().stream()
                        .filter(ReportIntake::landedReader)
                        .noneMatch(before -> before.following().contains(ended.id()));
    }

    /**
     * The offer's take after its Start was reported: its claim as it stands, with each issue the
     * start's writes move added with the state it came from; a start that moves an issue of an
     * offer that took none records that move as its take, its Start sent. An issue that a take
     * carried void from an earlier run still holds becomes this offer's own, with its mark.
     */
    private static @Nullable Claim taken(
            final Board board, final Run run, final Offer known, final Writes writes) {
        final Claim claim = over(board, run, known);
        final Map<String, String> from = new LinkedHashMap<>();
        for (final String id : known.binding().issues()) {
            if (writes.issues().containsKey(id)) {
                from.put(id, board.issue(id).orElseThrow().state());
            }
        }
        if (from.isEmpty()) {
            return claim;
        }
        if (claim == null) {
            return Claim.taken(from).sent();
        }
        final Map<String, String> merged = new LinkedHashMap<>(claim.from());
        from.forEach(merged::putIfAbsent);
        // An issue moved again by this start is told by its state alone.
        final Map<String, String> marks = new LinkedHashMap<>(claim.marks());
        marks.keySet().removeAll(from.keySet());
        return new Claim(merged, claim.startSent(), claim.owedBack(), marks);
    }

    /** The offer's claim with each of its issues a take carried void into the run still holds. */
    private static @Nullable Claim over(final Board board, final Run run, final Offer known) {
        final Claim own = known.claim();
        final Map<String, String> from = new LinkedHashMap<>(own == null ? Map.of() : own.from());
        final Map<String, String> marks = new LinkedHashMap<>(own == null ? Map.of() : own.marks());
        for (final Offer carried : run.offers()) {
            final Claim taken = carried.claim();
            if (taken == null
                    || !carried.status().equals("VOID")
                    || carried.task() == null
                    || taken.owedBack()
                    || !taken.startSent()) {
                continue;
            }
            for (final String id : known.binding().issues()) {
                if (!from.containsKey(id)
                        && taken.holds(id)
                        && Takes.stands(taken, board, id)
                        && board.issue(id)
                                .filter(i -> i.state().equals(known.binding().state()))
                                .isPresent()) {
                    from.put(id, taken.from().get(id));
                    if (taken.marks().get(id) instanceof String mark) {
                        marks.put(id, mark);
                    }
                }
            }
        }
        return from.isEmpty()
                ? own
                : new Claim(
                        from, own == null || own.startSent(), own != null && own.owedBack(), marks);
    }

    /**
     * Judges Porelo's refusal of a Start: it stands on the offer, which stays offered, and each of
     * its issues asks the person under {@link WorkRun#START_REFUSED}; a rework at its kept place
     * refused as the task's push not being the place's says the place changed instead. The offer's
     * take is owed back, but for a Start whose fate a restart lost. An offer whose key is used ends
     * instead, since no Start by it is possible any more, and the person may start its issues
     * again. Nothing is written to the store.
     */
    private Judged refused(
            final Snapshot snapshot,
            final Draft draft,
            final Offer known,
            final String task,
            final StartRefusal refusal,
            final Run run) {
        if (refusal.name().equals(org.fuin.porelo.planner.core.porelo.OfferStarts.KEY_USED)) {
            return keyUsed(snapshot, draft, known, refusal);
        }
        final boolean place = refusal.name().equals("NotTheTasksPush") && atKeptPlace(run, known);
        final Claim claim = known.claim();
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
                        refusal,
                        // Where the Start's fate is unknown the person judges it; else nothing
                        // was made and the take is owed back in this write.
                        refusal.name()
                                        .equals(
                                                org.fuin.porelo.planner.core.porelo.OfferStarts
                                                        .START_UNKNOWN)
                                ? known.claim()
                                : owedBack(known),
                        known.judged()));
        for (final String id : known.binding().issues()) {
            final NextStep.Progress before = draft.progress.get(id);
            if (before == null || before.needsYou() && !WorkRun.forKey(before.reason())) {
                // The person is already asked for another reason, which stands; the refusal
                // stands on the offer. The ask for a key yields: Porelo's refusal is the cause.
                continue;
            }
            draft.progress.put(
                    id, before.attention(place ? WorkRun.PLACE_CHANGED : WorkRun.START_REFUSED));
            draft.unavailable.put(
                    id,
                    "the start of task "
                            + task
                            + " was refused as "
                            + refusal.name()
                            + (place ? ", so its place changed" : ""));
        }
        return new Judged(snapshot, draft, RunGuards.NOTHING, known.id(), known.following());
    }

    private static Judged keyUsed(
            final Snapshot snapshot,
            final Draft draft,
            final Offer known,
            final StartRefusal refusal) {
        draft.set(
                StartTakes.notStarted(
                                RunSaves.withStatus(known, "VOID"),
                                StartRefusal.clipped(
                                        org.fuin.porelo.planner.core.porelo.OfferStarts.NOT_STARTED,
                                        java.util.Map.of(),
                                        refusal.detail()))
                        .withClaim(owedBack(known)));
        for (final String id : known.binding().issues()) {
            final NextStep.Progress before = draft.progress.get(id);
            if (before != null && (!before.needsYou() || WorkRun.forKey(before.reason()))) {
                draft.unavailable(id, before, "its start was not made: " + refusal.detail());
            }
        }
        return new Judged(snapshot, draft, RunGuards.NOTHING, known.id(), known.following());
    }

    /**
     * The take of an offer whose Start Porelo refused, owed back to where its issues came from: no
     * task holds them, so they go back with the refusal in the same write.
     */
    private static @Nullable Claim owedBack(final Offer known) {
        final Claim taken = known.claim();
        return taken == null ? null : taken.owed();
    }

    /**
     * Four eyes: whether a task whose role reports findings, gives points or judges would start
     * under the task of the author whose work it reads: a task whose landed work it reads, the name
     * of the push it reads or the task its issue's place keeps.
     */
    private static boolean authorsOwn(final Run run, final Offer offer, final String task) {
        if (!offer.binding().role().needsOtherEyes()) {
            return false;
        }
        if (offer.arguments().readLanded().contains(task)) {
            return true;
        }
        final RunPlace place = offer.arguments().place();
        if (place != null && place.gatePush() != null && place.gatePush().name().equals(task)) {
            return true;
        }
        for (final String issue : offer.binding().issues()) {
            final IssuePlace kept = run.places().get(issue);
            if (kept != null && kept.task().equals(task)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether an offer has issues and each asks the person already, for whatever reason but the
     * missing key or release, which Porelo's refusal replaces.
     */
    private static boolean asksAlready(final Run run, final Offer offer) {
        return !offer.binding().issues().isEmpty()
                && offer.binding().issues().stream()
                        .allMatch(
                                id -> {
                                    final NextStep.Progress progress = run.issues().get(id);
                                    return progress != null
                                            && progress.needsYou()
                                            && !WorkRun.forKey(progress.reason());
                                });
    }

    /**
     * Whether an offer is its author's rework at the place each of its issues keeps, as a read of a
     * kept push or a gate push's end offers it.
     */
    private static boolean atKeptPlace(final Run run, final Offer offer) {
        final RunPlace place = offer.arguments().place();
        if (!author(offer)
                || !offer.arguments().again()
                || place == null
                || offer.binding().issues().isEmpty()) {
            return false;
        }
        for (final String issue : offer.binding().issues()) {
            final IssuePlace kept = run.places().get(issue);
            if (kept == null || !kept.same(place, offer.binding().repository())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a start binds the name of an earlier offer because it resumes that offer's task: the
     * new offer is its author's rework at the place each of its issues keeps, under that place's
     * task, and the earlier offer is an author run used there that ended, or was carried void into
     * the run by a Start; or it goes on at its task's own pull request in the task of each of its
     * issues' last build, whatever run the earlier offer stands in, unless that one still works.
     */
    private static boolean resumes(
            final Snapshot snapshot,
            final Run run,
            final Offer known,
            final String task,
            final Offer earlier) {
        final RunPlace place = known.arguments().place();
        if (author(known)
                && known.arguments().again()
                && RunPlace.own().equals(place)
                && !earlier.status().equals("STARTED")
                && !known.binding().issues().isEmpty()
                && known.binding().issues().stream()
                        .allMatch(
                                issue -> {
                                    final IssueBuild build =
                                            IssueBuilds.of(
                                                    snapshot, issue, known.binding().repository());
                                    return build != null && build.task().equals(task);
                                })) {
            // Its issues' last build, whatever run that stood in.
            return true;
        }
        if (!author(known)
                || !known.arguments().again()
                || place == null
                || !(earlier.status().equals("ENDED") || earlier.status().equals("VOID"))
                || !run.offers().contains(earlier)
                || known.binding().issues().isEmpty()) {
            return false;
        }
        for (final String issue : known.binding().issues()) {
            final IssuePlace kept = run.places().get(issue);
            if (kept == null
                    || !kept.task().equals(task)
                    || !kept.same(place, known.binding().repository())
                    || !kept.authorRuns().contains(earlier.id())) {
                return false;
            }
        }
        return true;
    }

    /** Whether an offer reads a build's landed work and reports findings about it. */
    static boolean landedReader(final Offer offer) {
        return offer.binding().role().answersWithFindings();
    }

    /** Whether an offer is a reading, whose answer holds findings; a reviewer's holds none. */
    static boolean reads(final Offer offer) {
        return offer.binding().role().answersWithFindings();
    }

    /**
     * Takes a reviewer's end: it wrote its points at its place, so a finished end moves nothing and
     * offers nothing, the next read of the place deciding; what it checked out is no lost work. An
     * end that did not finish asks the person why and leaves its head unreviewed.
     */
    private static void ended(final Draft draft, final Offer reviewer, final Ended ended) {
        final WorkEnds.Outcome outcome = WorkEnds.Outcome.of(ended.finished(), 0, ended.outcome());
        if (outcome == WorkEnds.Outcome.DONE) {
            return;
        }
        for (final String issue : reviewer.binding().issues()) {
            draft.progress.computeIfPresent(issue, (key, value) -> value.attention(outcome.name()));
            // Its head was not reviewed, so it is offered again once the person lets the issue go
            // on.
            draft.places.computeIfPresent(issue, (key, kept) -> kept.reviewing(null));
        }
    }

    /**
     * Keeps the head a started reviewer reviews at each place of its issues it reviews: the last
     * head read there.
     */
    private static void reviewing(final Draft draft, final Offer reviewer) {
        for (final String issue : reviewer.binding().issues()) {
            final IssuePlace kept = draft.places.get(issue);
            if (kept == null) {
                continue;
            }
            final IssuePlace.Review last = kept.last();
            final String head = last == null ? null : last.head();
            if (head != null && kept.place().equals(reviewer.arguments().place())) {
                draft.places.put(issue, kept.reviewing(head));
            }
        }
    }

    /** Whether an offer runs an author that pushes its work: a builder, never a stage or reader. */
    static boolean author(final Offer offer) {
        return offer.binding().role().pushesWork();
    }

    /**
     * The issues of an author's end whose kept place is another task's or place's push that still
     * waits, each with the one line why; they keep that place and take no step from this end.
     */
    private static Map<String, String> elsewhere(
            final Draft draft, final Offer known, final String task) {
        final RunPlace own = RunPlace.gate(null, task);
        final Map<String, String> elsewhere = new LinkedHashMap<>();
        for (final String id : known.binding().issues()) {
            final IssuePlace kept = draft.places.get(id);
            if (kept != null
                    && !(kept.task().equals(task)
                            && (kept.same(own, known.binding().repository())
                                    || RunPlace.own().equals(kept.place())))
                    && waits(draft.offers, kept)) {
                elsewhere.put(
                        id,
                        "its work waits at "
                                + said(kept.place())
                                + " of task "
                                + kept.task()
                                + ", so the end of task "
                                + task
                                + " takes no step for it and keeps no other place");
            }
        }
        return elsewhere;
    }

    /**
     * When an offer's task started: the time kept already, as a report taken again is no new start,
     * else the time of Porelo's record. That names the task's first start alone, so a task started
     * again counts from now.
     */
    private String started(
            final Snapshot snapshot, final Offer known, final String task, final Report report) {
        final String kept = known.since();
        if (kept != null) {
            return kept;
        }
        final Instant recorded = report.since();
        return (recorded == null || PlanWrites.stoodAlready(snapshot, snapshot, known.id(), task)
                        ? clock.instant()
                        : recorded)
                .toString();
    }

    /** Whether an issue asks the person because its place changed, so nothing moves it. */
    static boolean placeChanged(final NextStep.@Nullable Progress progress) {
        return progress != null
                && progress.needsYou()
                && progress.reason().equals(WorkRun.PLACE_CHANGED);
    }

    /**
     * Keeps where an author's ended work waits, for each issue its end moved or left to follow its
     * children: its own task's push at the gate, or its task's own pull request once that push was
     * forwarded. The same place counts the run once more; another place is replaced; an issue kept
     * elsewhere keeps its place.
     */
    private static void keepPlaces(
            final Draft draft,
            final Offer known,
            final IssuePlace here,
            final Writes writes,
            final List<String> deferred,
            final Set<String> elsewhere) {
        final String task = here.task();
        for (final String id : known.binding().issues()) {
            if (elsewhere.contains(id)
                    || !writes.issues().containsKey(id) && !deferred.contains(id)) {
                continue;
            }
            final IssuePlace kept = draft.places.get(id);
            final boolean same =
                    kept != null
                            && kept.task().equals(task)
                            && kept.same(here.place(), known.binding().repository());
            // The task's work moved between its gate push and its own pull request: its author
            // runs go on counting there, nothing read at the new place yet.
            final boolean moved =
                    kept != null
                            && !same
                            && kept.task().equals(task)
                            && kept.foreign() == here.foreign()
                            && (RunPlace.own().equals(kept.place())
                                    || RunPlace.own().equals(here.place()));
            final IssuePlace next;
            if (kept == null) {
                next = here;
            } else if (same) {
                next = kept.usedBy(known.id());
            } else if (moved) {
                next = kept.at(here.place()).usedBy(known.id());
            } else {
                next = here;
            }
            draft.places.put(id, next);
        }
    }

    /**
     * Whether a kept place's work still waits there: its last author run ended with its work not
     * landed, and no answer read there since took the work away. A run the record no longer holds
     * is taken as waiting.
     */
    private static boolean waits(final List<Offer> offers, final IssuePlace kept) {
        final Offer last = bound(offers, kept);
        if (last == null) {
            return true;
        }
        final Ended ended = last.ended();
        return ended != null
                && (ended.landed().isEmpty() || RunPlace.own().equals(kept.place()))
                && kept.open();
    }

    /**
     * Whether a kept place is still read: as {@link #waits}, but a landing does not end it, since
     * the gate's forwarding to the task's own pull request is reported as one. Porelo's answer read
     * at the place says whether the work goes on at that pull request or ended there.
     */
    static boolean stillRead(final List<Offer> offers, final IssuePlace kept) {
        final Offer last = bound(offers, kept);
        return last == null || last.ended() != null && kept.open();
    }

    /** The offer of a kept place's last author run, or null when the run holds none. */
    static @Nullable Offer bound(final List<Offer> offers, final IssuePlace kept) {
        final String id = kept.authorRuns().getLast();
        return offers.stream().filter(o -> o.id().equals(id)).findFirst().orElse(null);
    }

    /** A place in words. */
    static String said(final RunPlace place) {
        final RunPlace.GatePush push = place.gatePush();
        if (push != null) {
            return "the gate push "
                    + push.name()
                    + (push.repository() == null ? "" : " of repository " + push.repository());
        }
        final String address = place.pullRequest();
        return address != null ? "the pull request " + address : "the task's own pull request";
    }

    private static void replayFailure(final Offer offer) {
        final SaveFailure failure = offer.refusal();
        if (failure == null) {
            return;
        }
        throw switch (failure.name()) {
            case "NoSuchStory" -> new StoreException.NoSuchStory(failure.subject());
            case "NoSuchIssue" -> new StoreException.NoSuchIssue(failure.subject());
            case "NotOffered" -> new UnsupportedOperationException("This store does not save work");
            case "StaleRevision" -> new StoreException.StaleRevision(failure.subject());
            case "Busy" -> new StoreException.Busy(failure.subject());
            // A group refused after an earlier command of it was written halts its run, so a
            // refusal before writing reaches a halted run too.
            case "Changed" -> new StoreException.Changed(List.of(failure.subject()));
            case "BasisIncomplete" ->
                    new StoreException.BasisIncomplete(List.of(failure.subject()));
            case "NotSavable" ->
                    new StoreException.NotSavable(
                            failure.subject(), "The state could not be saved.");
            case "PartlySaved" ->
                    new StoreException.PartlySaved(
                            failure.subject(),
                            failure.pushed(),
                            "A repository could not be saved.");
            case "CredentialRefused" -> new StoreException.CredentialRefused(failure.subject());
            case "NoForgeAccess" ->
                    new StoreException.NoForgeAccess(failure.subject(), failure.right());
            case "Unreachable" ->
                    new StoreException.Unreachable(
                            failure.subject(), "The repository could not be reached.");
            case "WorkflowMissing" -> new StoreException.WorkflowMissing(failure.subject());
            case "Fault" ->
                    new StoreException.Fault(
                            failure.subject(),
                            new IllegalStateException(
                                    "The planner failed before the save was written."));
            default ->
                    new StoreException.Unreadable(
                            failure.subject(), "The repository could not be read.");
        };
    }
}
