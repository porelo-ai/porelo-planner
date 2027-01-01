package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.MovesRead;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.jspecify.annotations.Nullable;

/**
 * The work record as the runs write it, with what the runs do about the moves others made of their
 * issues: a move is an ordinary save that knows no run, and the runs read it from the saves that
 * ended. It answers what the issue asked, lifts a halt, drops a refused start and frees what a run
 * had taken; an issue a task still works on asks the person instead. A run's own saves are not
 * among those read. The board itself tells the rest, so a change made on the tracker or before a
 * restart is seen too: an issue a person works now while a task does, and a story that is gone.
 *
 * <p>Every write of the record carries the number of the last save read, so each move is answered
 * once, also when the planner stops between the save and the answer. Whoever takes the record's
 * lock finds the moves that ended before answered; a move that ends while another holds the lock is
 * answered by that holder when it lets go, so no save ever waits for the lock.
 */
final class MoveReactions implements WorkRun.Record {

    private final WorkRun.Record record;
    private final Supplier<EndedSaves> ended;
    private final Supplier<Board> board;
    private final Consumer<String> told;

    /** Whether a move ended that nobody has answered yet. */
    private final AtomicBoolean due = new AtomicBoolean();

    /** Whether the board is to be looked at by whoever takes the lock next. */
    private final AtomicBoolean look = new AtomicBoolean();

    /** The runs, each id by its story, whose story the last complete read lacked. */
    private Map<String, String> lacked = Map.of();

    /** The runs whose story two complete reads in a row lacked. */
    private volatile Map<String, String> gone = Map.of();

    /** The issues with a last build that the last complete read lacked. */
    private Set<String> lackedBuilds = Set.of();

    /** The issues with a last build that two complete reads in a row lacked. */
    private volatile Set<String> goneBuilds = Set.of();

    /**
     * The newest save as the project was opened: what a record that keeps no count yet has read; -1
     * until it is known.
     */
    private volatile long before = -1;

    /** Whether the queue lost its count, so moves nobody read may have ended before the open. */
    private volatile boolean uncounted;

    /** What the caller that holds the lock read when it took it; none on any other thread. */
    private final ThreadLocal<@Nullable MovesRead> held = new ThreadLocal<>();

    /**
     * Wraps the record.
     *
     * @param record the record the runs write
     * @param ended the project's ended saves
     * @param board the board the store holds
     * @param told is told a line about a move that could not be answered yet
     */
    MoveReactions(
            final WorkRun.Record record,
            final Supplier<EndedSaves> ended,
            final Supplier<Board> board,
            final Consumer<String> told) {
        this.record = record;
        this.ended = ended;
        this.board = board;
        this.told = told;
    }

    /**
     * Answers the moves that ended before the project was opened, first of all: a save made from
     * here on is numbered above those read.
     */
    void opened() {
        final long read = record.latest().moves().number();
        before = ended.get().newest();
        if (read > before) {
            ended.get().past(read);
            uncounted = true;
        }
        ended();
    }

    /**
     * Answers the moves of the saves that ended since the last look. The lock is not asked for
     * while no run is concerned, and never waited for.
     */
    void ended() {
        try {
            final Snapshot now = record.latest();
            final EndedSaves.Since unread = unread(now);
            final boolean waits = !noted(now, unread).waiting().isEmpty();
            if (!waits && (now.runs().isEmpty() || now.moves().number() >= 0 && !unread.lost())) {
                return;
            }
            if (waits) {
                // A store that holds no board reads it here, never with the record locked.
                board.get();
            }
        } catch (final RuntimeException unread) {
            told.accept("The moves of the ended saves were not read: " + unread.getMessage());
            return;
        }
        due.set(true);
        settleDue();
    }

    /**
     * Looks at the board, after a save ended and after a read of the tracker: an issue a person
     * works while a task of a run does asks the person, and the run of a story that two complete
     * reads in a row lacked goes; a plan's run notes which blockers of its waiting issues are done.
     * So does the last build of an issue that two such reads lacked. The lock is not asked for
     * while there is nothing to do, and never waited for.
     *
     * @param read the board a read of the tracker found, or null after a save
     */
    void looked(final @Nullable Board read) {
        try {
            final Snapshot now = record.standing();
            if (read != null) {
                lacking(now, read);
            }
            if (now.runs().isEmpty() && now.builds().isEmpty()) {
                return;
            }
            // A store that holds no board reads it here, never with the record locked.
            final Snapshot next = atBoard(now, board.get(), line -> {});
            if (next.runs().equals(now.runs()) && next.builds().equals(now.builds())) {
                return;
            }
        } catch (final RuntimeException unread) {
            told.accept("The runs did not look at the board: " + unread.getMessage());
            return;
        }
        look.set(true);
        due.set(true);
        settleDue();
    }

    /**
     * Notes which runs a read lacks the story of, and which last builds the issue of; one with
     * faults ends every row of reads.
     */
    private synchronized void lacking(final Snapshot now, final Board read) {
        final Map<String, String> lacks =
                read.faults().isEmpty() ? RunSaves.goneRuns(now, read) : Map.of();
        final Map<String, String> twice = new LinkedHashMap<>(lacks);
        twice.entrySet().retainAll(lacked.entrySet());
        lacked = lacks;
        gone = twice;
        final Set<String> builds = read.faults().isEmpty() ? withoutIssue(now, read) : Set.of();
        goneBuilds =
                builds.stream()
                        .filter(lackedBuilds::contains)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
        lackedBuilds = builds;
    }

    /** The issues whose last build the record keeps and the board lacks. */
    private static Set<String> withoutIssue(final Snapshot now, final Board shown) {
        return now.builds().keySet().stream()
                .filter(issue -> shown.issue(issue).isEmpty())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * The record as the board has it: what a person works asks, and gone stories' runs and gone
     * issues' last builds go.
     */
    private Snapshot atBoard(final Snapshot now, final Board shown, final Consumer<String> lines) {
        // A story saved again since the reads has its run back.
        final Map<String, String> still = new LinkedHashMap<>(gone);
        still.entrySet().retainAll(RunSaves.goneRuns(now, shown).entrySet());
        Snapshot next = now;
        for (final Run run : now.runs().values()) {
            if (run.pending() != null || run.stopped() || still.containsKey(RunKeys.of(run))) {
                continue;
            }
            final Draft waiting = new Draft(run);
            if (waiting.looked(shown)) {
                // Seen at each save, as a blocker's link goes with its move into review, which may
                // be taken back before anything else looks at the run.
                next = RunSaves.replace(next, waiting.freeze());
            }
            final Run looked = Objects.requireNonNull(next.runs().get(RunKeys.of(run)));
            final Run asking = asking(looked, issue -> RunGuards.manual(shown, issue));
            if (asking != looked) {
                next = RunSaves.replace(next, asking);
                asked(run, asking)
                        .forEach(
                                issue ->
                                        lines.accept(
                                                issue
                                                        + ": a person works it now while a task of "
                                                        + run.story()
                                                        + " is at work on it."));
            }
        }
        final Map<String, IssueBuild> builds = new LinkedHashMap<>(next.builds());
        final Set<String> issues = goneBuilds;
        withoutIssue(next, shown).stream().filter(issues::contains).forEach(builds::remove);
        final Snapshot left = RunSaves.without(next, still).withBuilds(builds);
        for (final String key : still.keySet()) {
            final String story = RunKeys.story(key);
            final Run before = Objects.requireNonNull(next.runs().get(key));
            final Run after = left.runs().get(key);
            if (after == null) {
                lines.accept(story + ": its run goes, as the story is gone from the board.");
            } else if (!asked(before, after).isEmpty()) {
                lines.accept(
                        story
                                + ": the story is gone from the board while "
                                + String.join(", ", RunSaves.atWork(after))
                                + " is at work for it.");
            }
        }
        return left;
    }

    /** The issues that ask the person in the second state of a run and did not in the first. */
    private static List<String> asked(final Run before, final Run after) {
        return after.issues().entrySet().stream()
                .filter(each -> each.getValue().needsYou())
                .filter(
                        each -> {
                            final var was = before.issues().get(each.getKey());
                            return was == null || !was.needsYou();
                        })
                .map(Map.Entry::getKey)
                .toList();
    }

    /** Takes the lock while it is free and a move waits for its answer; never throws. */
    private void settleDue() {
        if (held.get() != null) {
            // Within the lock: answered when this caller lets go of it.
            return;
        }
        try {
            while (due.get()) {
                if (!record.tryLocked(session -> entered(session, within -> Boolean.TRUE))) {
                    // Its holder looks at what is due once it has let go.
                    return;
                }
            }
        } catch (final RuntimeException closed) {
            told.accept(
                    "The moves of the ended saves wait for the next look: " + closed.getMessage());
        }
    }

    private <T extends @Nullable Object> T entered(
            final WorkRun.Session session, final WorkRun.Action<T> action) {
        due.set(false);
        held.set(answered(session));
        try {
            return action.apply(new Noting(session));
        } finally {
            held.remove();
        }
    }

    /** Answers what can be answered now and tells how far the saves are read. */
    private MovesRead answered(final WorkRun.Session session) {
        final Snapshot now = session.read();
        try {
            final EndedSaves.Since unread = unread(now);
            final boolean lost = unread.lost() && !now.runs().isEmpty();
            final Snapshot noted = now.withMoves(noted(now, unread));
            final List<String> lines = new ArrayList<>();
            final Snapshot answered = settled(noted);
            final Snapshot settled =
                    look.getAndSet(false) ? atBoard(answered, board.get(), lines::add) : answered;
            if (!settled.runs().equals(now.runs())
                    || !settled.builds().equals(now.builds())
                    || !settled.moves().waiting().equals(now.moves().waiting())
                    || now.moves().number() < 0 && !now.runs().isEmpty()
                    || lost) {
                session.write(settled.withGeneration(Math.addExact(now.generation(), 1)));
            }
            uncounted = false;
            if (lost) {
                tellLost();
            }
            lines.forEach(this::tell);
            return settled.moves();
        } catch (final RuntimeException unanswered) {
            // Nothing is taken as read, so the next look answers it.
            told.accept(
                    "The moves of the ended saves were not answered: " + unanswered.getMessage());
            return now.moves();
        }
    }

    /** Tells that moves may have passed unread. */
    private void tellLost() {
        tell(
                "Some ended saves are kept no more though the runs had not read them: each issue a"
                        + " task works on is judged by where it stands now.");
    }

    /** Tells a line; a failure to tell changes nothing. */
    private void tell(final String line) {
        try {
            told.accept(line);
        } catch (final RuntimeException untold) {
            // The written record stands; only its line is lost.
        }
    }

    /** The number of the last save read; a record without one has read those before the open. */
    private long read(final Snapshot now) {
        final long number = now.moves().number();
        if (number >= 0) {
            return number;
        }
        if (before < 0) {
            before = ended.get().newest();
        }
        return before;
    }

    /** The saves that ended after the last one the record has read. */
    private EndedSaves.Since unread(final Snapshot now) {
        final EndedSaves saves = ended.get();
        final long read = read(now);
        if (saves.newest() <= read) {
            return new EndedSaves.Since(List.of(), read, uncounted, Set.of(), Map.of());
        }
        final EndedSaves.Since since = saves.since(read);
        return uncounted
                ? new EndedSaves.Since(
                        since.saves(), since.newest(), true, since.open(), since.standing())
                : since;
    }

    /**
     * The record's count with the saves given read: each issue of a run they moved waits for its
     * answer, with what it asks now. The issues a task works on wait too when their story moved,
     * and, to be judged by where they stand, when saves are kept no more that nobody read.
     */
    private MovesRead noted(final Snapshot now, final EndedSaves.Since unread) {
        final long read = read(now);
        final Map<String, Map<String, MovesRead.Asked>> waiting = new LinkedHashMap<>();
        now.moves()
                .waiting()
                .forEach((story, issues) -> waiting.put(story, new LinkedHashMap<>(issues)));
        for (final EndedSave save : unread.saves()) {
            // What the planner moved on by a rule is a run's own save, which answers nothing.
            if (save.number() <= read || !save.rules().isEmpty()) {
                continue;
            }
            save.after()
                    .forEach(
                            (item, to) -> {
                                if (to.equals(save.before().get(item))) {
                                    // A move to where it stood answers nothing.
                                    return;
                                }
                                for (final Run run : now.runs().values()) {
                                    if (concerns(run, item)) {
                                        waiting.computeIfAbsent(
                                                        RunKeys.of(run), _ -> new LinkedHashMap<>())
                                                .put(item, asked(run, item));
                                    } else if (run.story().equals(item)) {
                                        worked(waiting, run, MovesRead.Asked.STORY);
                                    }
                                }
                            });
        }
        if (unread.lost()) {
            now.runs().values().forEach(run -> worked(waiting, run, MovesRead.Asked.LOST));
        }
        return new MovesRead(Math.max(read, unread.newest()), waiting);
    }

    /** Has each issue a task of the run works on wait, unless a move of its own does already. */
    private static void worked(
            final Map<String, Map<String, MovesRead.Asked>> waiting,
            final Run run,
            final MovesRead.Asked why) {
        for (final Offer offer : run.offers()) {
            if (offer.status().equals("STARTED")) {
                for (final String issue : offer.binding().issues()) {
                    waiting.computeIfAbsent(RunKeys.of(run), _ -> new LinkedHashMap<>())
                            .putIfAbsent(issue, why);
                }
            }
        }
    }

    /**
     * Whether an issue stands where the last task that took it left it. One whose task handed in
     * its result, or is followed by another's, was moved on by the run itself.
     */
    private static boolean stands(
            final Snapshot now, final Run run, final String issue, final Board board) {
        Offer last = null;
        for (final Offer offer : run.offers()) {
            if (!offer.status().equals("VOID") && offer.binding().issues().contains(issue)) {
                last = offer;
            }
        }
        if (last == null || !last.status().equals("STARTED")) {
            return true;
        }
        final HandedResults.@Nullable Handed result = now.results().get(last.id());
        if (result != null
                && (result.status().equals(HandedResults.SAVED)
                        || result.status().equals(HandedResults.PENDING))) {
            return true;
        }
        final String state = last.binding().state();
        return board.issue(issue).map(found -> found.state().equals(state)).orElse(false);
    }

    private static boolean concerns(final Run run, final String issue) {
        return run.issues().containsKey(issue)
                || run.offers().stream()
                        .anyMatch(
                                offer -> {
                                    final Claim taken = offer.claim();
                                    return offer.binding().issues().contains(issue)
                                            || taken != null && taken.holds(issue);
                                });
    }

    private static MovesRead.Asked asked(final Run run, final String issue) {
        final NextStep.@Nullable Progress progress = run.issues().get(issue);
        return new MovesRead.Asked(progress == null ? "NONE" : progress.reason(), run.halted());
    }

    /** The record with every waiting issue answered whose run has no save under way. */
    private Snapshot settled(final Snapshot noted) {
        if (noted.moves().waiting().isEmpty()) {
            return noted;
        }
        Snapshot next = noted;
        final Map<String, Map<String, MovesRead.Asked>> left = new LinkedHashMap<>();
        for (final Map.Entry<String, Map<String, MovesRead.Asked>> each :
                noted.moves().waiting().entrySet()) {
            final @Nullable Run run = noted.runs().get(each.getKey());
            if (run == null) {
                continue;
            }
            if (run.pending() != null) {
                // Its own save settles the run as it was marked, so the answer comes after it.
                left.put(each.getKey(), each.getValue());
                continue;
            }
            final Board now = board.get();
            final Map<String, MovesRead.Asked> moved = new LinkedHashMap<>(each.getValue());
            moved.keySet().removeIf(issue -> RunGuards.manual(now, issue));
            moved.entrySet()
                    .removeIf(
                            waits ->
                                    waits.getValue().equals(MovesRead.Asked.LOST)
                                            && stands(noted, run, waits.getKey(), now));
            final Run answered = answered(run, moved);
            if (answered != run) {
                next = RunSaves.replace(next, answered);
            }
        }
        return next.withMoves(new MovesRead(noted.moves().number(), left));
    }

    /**
     * The run after its issues were moved by someone else: the move answers what the issue asked
     * when it was made, a halted run is no longer halted, since the refused save it held is moot
     * once the other's save stands, and an owed take lets go of each issue moved. An issue a task
     * still works on asks the person, since the task goes on from where the issue no longer stands.
     */
    private static Run answered(final Run run, final Map<String, MovesRead.Asked> moved) {
        final Draft draft = new Draft(run);
        // Only a move of the issue itself answers what it asked.
        final Set<String> itself = new java.util.HashSet<>();
        moved.forEach(
                (issue, asked) -> {
                    if (!asked.workedOnly()) {
                        itself.add(issue);
                    }
                });
        boolean changed = false;
        if (run.halted()
                && moved.entrySet().stream()
                        .anyMatch(
                                each ->
                                        each.getValue().halted()
                                                && run.issues().containsKey(each.getKey()))) {
            draft.halted = false;
            changed = true;
        }
        for (final Map.Entry<String, MovesRead.Asked> each : moved.entrySet()) {
            final NextStep.@Nullable Progress p = draft.progress.get(each.getKey());
            if (p != null
                    && (p.needsYou() || p.rounds().stopped())
                    && p.reason().equals(each.getValue().reason())) {
                draft.progress.put(
                        each.getKey(),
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
            if ((offer.status().equals("OFFERED") || offer.status().equals("STARTED"))
                    && offer.startRefusal() != null
                    && offer.binding().issues().stream().anyMatch(itself::contains)
                    && offer.binding().issues().stream()
                            .noneMatch(id -> refusalAsks(draft.progress.get(id)))) {
                // The refusal goes with the ask it raised, so a later refusal of the same
                // offer is judged afresh and asks the person again.
                draft.set(withoutStartRefusal(offer));
                changed = true;
            }
        }
        changed |= letGo(draft, itself);
        if (!run.stopped()) {
            changed |= askAtWork(draft, moved::containsKey);
        }
        return changed ? draft.freeze() : run;
    }

    /** The run with each such issue a task of it works on asking the person; the same if none. */
    static Run asking(final Run run, final Predicate<String> which) {
        final Draft draft = new Draft(run);
        return askAtWork(draft, which) ? draft.freeze() : run;
    }

    /** Has each such issue that a task of the run works on ask the person. */
    private static boolean askAtWork(final Draft draft, final Predicate<String> which) {
        boolean changed = false;
        final List<String> atWork =
                draft.offers.stream()
                        .filter(offer -> offer.status().equals("STARTED"))
                        .flatMap(offer -> offer.binding().issues().stream())
                        .filter(which)
                        .distinct()
                        .toList();
        for (final String issue : atWork) {
            final NextStep.Progress p =
                    draft.progress.getOrDefault(issue, NextStep.Progress.start(2));
            if (!p.needsYou()) {
                draft.progress.put(issue, p.attention("NEXT_STEP_UNAVAILABLE"));
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Takes issues out of every owed take of a run and out of the moves of its analysis, since
     * whoever moves them answers for them: nothing moves them back or asks about them again.
     *
     * @param draft the run
     * @param issues the issues moved, or about to be
     * @return whether a take held one
     */
    static boolean letGo(final Draft draft, final Set<String> issues) {
        boolean changed = false;
        for (final Offer offer : List.copyOf(draft.offers)) {
            final Claim taken = offer.claim();
            if (taken != null && taken.owedBack() && issues.stream().anyMatch(taken::holds)) {
                draft.set(offer.withClaim(without(taken, issues)));
                changed = true;
            }
        }
        final @Nullable Claim analyzed = draft.taken;
        if (analyzed != null && issues.stream().anyMatch(analyzed::holds)) {
            // Owed back or not: an issue somebody moved is theirs, so the end of its analysis
            // moves it neither on nor back.
            draft.taken = AnalysisMoves.without(analyzed, issues);
            changed = true;
        }
        return changed;
    }

    /** An owed take without the issues given, or null when none of it is left. */
    private static @Nullable Claim without(final Claim taken, final Set<String> issues) {
        final Map<String, String> left = new LinkedHashMap<>(taken.from());
        left.keySet().removeAll(issues);
        return left.isEmpty() ? null : new Claim(left, taken.startSent(), true);
    }

    /** Whether an issue asks the person because a Start of its work was refused. */
    private static boolean refusalAsks(final NextStep.@Nullable Progress progress) {
        return progress != null
                && progress.needsYou()
                && Stream.of(WorkRun.START_REFUSED, WorkRun.PLACE_CHANGED)
                        .anyMatch(progress.reason()::equals);
    }

    /** The same offer with no refusal of its Start standing on it. */
    static Offer withoutStartRefusal(final Offer offer) {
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
                null,
                offer.claim(),
                offer.judged());
    }

    /** A session whose writes carry how far the saves were read when the lock was taken. */
    private final class Noting implements WorkRun.Session {

        private final WorkRun.Session session;

        Noting(final WorkRun.Session session) {
            this.session = session;
        }

        @Override
        public Snapshot read() {
            return session.read();
        }

        @Override
        public void write(final Snapshot snapshot) {
            final MovesRead read = Objects.requireNonNull(held.get());
            session.write(
                    snapshot.moves().number() < read.number()
                            ? snapshot.withMoves(
                                    new MovesRead(read.number(), snapshot.moves().waiting()))
                            : snapshot);
        }

        @Override
        public void preflight(final Snapshot snapshot) {
            session.preflight(snapshot);
        }

        @Override
        public void preflightIssue(final Snapshot snapshot, final Board shown, final String issue) {
            session.preflightIssue(snapshot, shown, issue);
        }
    }

    @Override
    public Snapshot latest() {
        return record.latest();
    }

    @Override
    public Snapshot standing() {
        return record.standing();
    }

    @Override
    public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
        if (held.get() != null) {
            return record.locked(session -> action.apply(new Noting(session)));
        }
        try {
            return record.locked(session -> entered(session, action));
        } finally {
            settleDue();
        }
    }

    @Override
    public <T extends @Nullable Object> boolean tryLocked(final WorkRun.Action<T> action) {
        if (held.get() != null) {
            return record.tryLocked(session -> action.apply(new Noting(session)));
        }
        try {
            return record.tryLocked(session -> entered(session, action));
        } finally {
            settleDue();
        }
    }

    /**
     * The change of one step of the record with the saves that ended before it read first: an issue
     * the step has ask the person asks after their moves, so none of them answers it.
     */
    private UnaryOperator<Snapshot> noting(final UnaryOperator<Snapshot> change) {
        // Read outside the step, as the queue has a lock of its own.
        final EndedSaves.Since saves = unread(record.latest());
        return now -> change.apply(now.withMoves(noted(now, saves)));
    }

    @Override
    public WorkRun.Mark mark(final String id, final UnaryOperator<Snapshot> change) {
        return record.mark(id, noting(change));
    }

    @Override
    public Snapshot outcome(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final Snapshot after = record.outcome(mark, noting(change));
        ended();
        return after;
    }

    @Override
    public Snapshot saved(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final Snapshot after = record.saved(mark, noting(change));
        ended();
        return after;
    }

    @Override
    public void abandon(final WorkRun.Mark mark) {
        record.abandon(mark);
    }

    @Override
    public boolean awaitEnded(final String id) {
        return record.awaitEnded(id);
    }

    @Override
    public org.fuin.porelo.planner.core.plan.PlanJournal plan(final String id) {
        return record.plan(id);
    }

    @Override
    public Set<String> planIds() {
        return record.planIds();
    }

    @Override
    public @Nullable String planFor(final @Nullable Run old, final @Nullable String into) {
        return record.planFor(old, into);
    }

    @Override
    public org.fuin.porelo.planner.store.PlanStore.Line commitPlan(
            final String id, final java.util.function.LongFunction<String> line) {
        return record.commitPlan(id, line);
    }

    @Override
    public void rewritePlan(final String id, final UnaryOperator<byte[]> change) {
        record.rewritePlan(id, change);
    }
}
