package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.MoveSaved;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StoppedRun;
import org.fuin.porelo.planner.core.work.StoppedTask;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The window's moves of issues and the board's writes that move them: previewed without the lock,
 * saved under it with the runs they stop, and the attention each move answers cleared. It reads the
 * record and replaces its runs through the run's saves, which know nothing of it, and writes the
 * locked session itself.
 */
final class MoveSaves {

    private final PlanningStore store;
    private final Record record;
    private final RunSaves saves;

    MoveSaves(final PlanningStore store, final Record record, final RunSaves saves) {
        this.store = store;
        this.record = record;
        this.saves = saves;
    }

    /**
     * Answers what a batch of moves would do, read with the work last written and without waiting
     * for a save in flight, writing nothing; the confirmed save judges it again under the lock.
     *
     * @param moves the moves, in the order sent
     * @return the preview, its targets with the versions the board holds
     * @throws Moves.Refused when the save would refuse the batch itself
     */
    MovePreview preview(final List<Moves.Move> moves, final LaidBoard laid) {
        final Board board = laid.apply(store.board());
        final MovePreview quick = unchanging(board, moves, record.latest());
        if (quick != null) {
            return quick;
        }
        final Snapshot snapshot = record.latest();
        return Moves.preview(board, moves, RunGuards.owners(snapshot), RunGuards.held(snapshot));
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
            final LaidBoard laid,
            final BiFunction<Board, Moves.Runs, T> unchanged,
            final Function<Moves.Runs, T> save) {
        final Snapshot latest = record.latest();
        final Board kept = laid.apply(store.board());
        final MovePreview quick = unchanging(kept, moves, latest);
        if (quick != null) {
            // Nothing is written, so no other save is waited for; what the person saw still holds.
            Edits.unchanged(kept, basis, quick.targets().keySet());
            if (!MessageDigest.isEqual(
                    quick.digest(repository, branch, laid).getBytes(StandardCharsets.UTF_8),
                    digest.getBytes(StandardCharsets.UTF_8))) {
                throw WorkRefusal.previewChanged();
            }
            return new MoveSaved<>(unchanged.apply(kept, RunGuards.held(latest)), List.of());
        }
        return record.locked(
                session -> {
                    final Snapshot snapshot = saves.read(session);
                    final Board board = laid.apply(store.board());
                    final MovePreview again =
                            Moves.preview(
                                    board,
                                    moves,
                                    RunGuards.owners(snapshot),
                                    RunGuards.held(snapshot));
                    Edits.unchanged(board, basis, again.targets().keySet());
                    final String now = again.digest(repository, branch, laid);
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
                    // With this save laid on it too, when it waits its turn.
                    final Board after = laid.apply(store.board());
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
        final Snapshot snapshot = saves.read(session);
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
            next = RunSaves.replace(next, draft.freeze());
        }
        return next;
    }

    /**
     * Clears the attention of issues a person moved by hand, since the move is their answer to it
     * and nothing else would ever clear it; a halted run whose issue a person moved is no longer
     * halted, since the refused save it held is moot once the person's own save stands. An owed
     * take lets go of each issue the person moved, in the same write.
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
                if ((offer.status().equals("OFFERED") || offer.status().equals("STARTED"))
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
            for (final Offer offer : List.copyOf(draft.offers)) {
                final Claim taken = offer.claim();
                if (taken != null && taken.owedBack() && moved.stream().anyMatch(taken::holds)) {
                    // The person's move answers for the issue, so the give-back neither moves it
                    // nor asks about it again.
                    draft.set(offer.withClaim(without(taken, moved)));
                    changed = true;
                }
            }
            if (changed) {
                next = RunSaves.replace(next, draft.freeze());
            }
        }
        if (next != snapshot) {
            session.write(next);
        }
    }

    /** An owed take without the issues a person moved, or null when none of it is left. */
    private static @Nullable Claim without(final Claim taken, final Set<String> moved) {
        final Map<String, String> left = new LinkedHashMap<>(taken.from());
        left.keySet().removeAll(moved);
        return left.isEmpty() ? null : new Claim(left, taken.startSent(), true);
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
                null,
                offer.claim(),
                offer.judged());
    }
}
