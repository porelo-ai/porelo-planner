package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;

/**
 * Gives back what an offer took on the board once it ended without its task starting: each issue
 * its own take moved to the working state goes back to the state it came from, in one write checked
 * against the versions read just before, outside the record's lock, as a run's save lands. Only an
 * issue the offer's own take names is ever moved, so a take of another planner is never given back
 * here, and one that is no longer in the working state is left where it stands and the person is
 * asked.
 */
final class GiveBacks {

    /** How often one pass judges a give-back again whose items changed while it was written. */
    static final int ATTEMPTS = 3;

    private final RunParts parts;
    private final PlanningStore store;
    private final Record record;
    private final Consumer<String> told;

    GiveBacks(
            final RunParts parts,
            final PlanningStore store,
            final Record record,
            final Consumer<String> told) {
        this.parts = parts;
        this.store = store;
        this.record = record;
        this.told = told;
    }

    /** What one step under the record's lock leads to. */
    private sealed interface Step permits Done, Flying {}

    /**
     * Nothing is left to write for the offer.
     *
     * @param changed whether the step wrote the record
     */
    private record Done(boolean changed) implements Step {}

    /**
     * The give-back marked on the run, its write still to be landed.
     *
     * @param flight the save
     */
    private record Flying(RunSaves.Flight flight) implements Step {}

    /**
     * One pass over every offer that owes back what it took: each is written once, judged again at
     * most {@link #ATTEMPTS} times where its items changed meanwhile; one the store refused before
     * writing, as busy or rate-limited, stays owed for the next pass. A failure of one never ends
     * the pass for the others; it is told in one line.
     *
     * @return the stories whose runs changed, none when nothing did
     */
    Set<String> pass() {
        final Set<String> changed = new LinkedHashSet<>();
        for (final Map.Entry<String, String> owed : owed(record.latest())) {
            final String key = owed.getKey();
            final String story = RunKeys.story(key);
            try {
                if (giveBack(key, owed.getValue())) {
                    changed.add(story);
                }
            } catch (final RuntimeException failed) {
                // The run may have changed, by the save's halt or its own outcome.
                changed.add(story);
                try {
                    told.accept(
                            "The give-back of offer "
                                    + owed.getValue()
                                    + " of story "
                                    + story
                                    + " failed: "
                                    + failed.getMessage());
                } catch (final RuntimeException untold) {
                    // The record stands as the save left it; only the line is lost.
                }
            }
        }
        return changed;
    }

    /** Each offer, by its run's key, whose take is owed back, in the record's order. */
    private static List<Map.Entry<String, String>> owed(final Snapshot snapshot) {
        final List<Map.Entry<String, String>> owed = new ArrayList<>();
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                final Claim taken = offer.claim();
                if (taken != null && taken.owedBack()) {
                    owed.add(Map.entry(RunKeys.of(run), offer.id()));
                }
            }
        }
        return owed;
    }

    /** Gives back one offer's take; whether the run changed. */
    private boolean giveBack(final String key, final String offer) {
        boolean changed = false;
        for (int attempt = 1; ; attempt++) {
            final Step step = parts.saves.locked(session -> step(session, key, offer));
            switch (step) {
                case Done done -> {
                    return changed || done.changed();
                }
                case Flying flying -> {
                    changed = true;
                    try {
                        parts.saves.land(flying.flight());
                        return true;
                    } catch (final StoreException.Changed | StoreException.StaleRevision moved) {
                        // Refused before writing: the take stands owed, judged again on the board
                        // read anew, so an issue moved meanwhile is left where it stands.
                        if (attempt >= ATTEMPTS) {
                            return true;
                        }
                    } catch (final StoreException refused) {
                        if (StoreException.refusedBeforeWriting(refused)) {
                            // Busy or rate-limited: the take stays owed for the next pass.
                            return true;
                        }
                        throw refused;
                    }
                }
            }
        }
    }

    /**
     * Judges one offer's give-back under the record's lock on the board read now: an issue no
     * longer in the working state of the take, or moved into it again since as the take's mark
     * tells, ends it with nothing given back, the person asked; a board read with faults that lacks
     * an issue of the take keeps it owed for a later pass; an issue another offer took since or
     * works on now is its own and left out; the rest is marked for its write, the take cleared once
     * it is written.
     */
    private Step step(final Session session, final String key, final String offerId) {
        final Snapshot snapshot = parts.saves.read(session);
        final Run run = snapshot.runs().get(key);
        // A run whose save is in flight is settled by that save alone; the next pass tries again.
        if (run == null || run.pending() != null) {
            return new Done(false);
        }
        final Offer offer =
                run.offers().stream().filter(o -> o.id().equals(offerId)).findFirst().orElse(null);
        final Claim taken = offer == null ? null : offer.claim();
        if (offer == null || taken == null || !taken.owedBack()) {
            return new Done(false);
        }
        final Board board = store.board();
        final String working = offer.binding().state();
        if (!board.faults().isEmpty()
                && taken.from().keySet().stream().anyMatch(id -> board.issue(id).isEmpty())) {
            // A board read with faults may lack an issue it holds: the take stays owed.
            return new Done(false);
        }
        final Draft draft = new Draft(run);
        draft.set(offer.withClaim(null));
        final Map<String, String> back = new LinkedHashMap<>();
        final List<String> moved = new ArrayList<>();
        taken.from()
                .forEach(
                        (id, from) -> {
                            final Issue issue = board.issue(id).orElse(null);
                            // Moved since the take: out of the working state, or into it again by
                            // a later move, which the take's mark tells.
                            if (issue == null
                                    || !issue.state().equals(working)
                                    || !Takes.stands(taken, board, id)) {
                                moved.add(id);
                            } else if (!heldElsewhere(snapshot, board, offerId, id)) {
                                back.put(id, from);
                            }
                        });
        if (!moved.isEmpty()) {
            for (final String id : taken.from().keySet()) {
                final NextStep.Progress p = draft.progress.get(id);
                if (p != null) {
                    draft.unavailable(
                            id,
                            p,
                            moved.contains(id)
                                    ? "it was moved since its offer took it, so nothing that"
                                            + " offer took is given back"
                                    : "an issue its offer took with it was moved since, so it"
                                            + " stays where it stands");
                }
            }
            RunSaves.written(session, snapshot, draft);
            parts.saves.tell(draft);
            return new Done(true);
        }
        if (back.isEmpty()) {
            RunSaves.written(session, snapshot, draft);
            return new Done(true);
        }
        final RunSaves.Planned planned =
                parts.saves.save(
                        session,
                        snapshot,
                        draft,
                        new Writes(back, Map.of()),
                        offerId,
                        board,
                        null,
                        Basis.of(board));
        return switch (planned) {
            case RunSaves.Written written -> new Done(true);
            case RunSaves.Flight flight -> new Flying(flight);
        };
    }

    /**
     * Whether an issue is another offer's now, in any run: one at work that binds it, or one whose
     * own take holds it and is not owed back.
     */
    static boolean heldElsewhere(
            final Snapshot snapshot, final Board board, final String offer, final String issue) {
        return snapshot.runs().values().stream()
                .flatMap(r -> r.offers().stream())
                .filter(o -> !o.id().equals(offer))
                .anyMatch(
                        o -> {
                            final Claim taken = o.claim();
                            return o.status().equals("STARTED")
                                            && o.binding().issues().contains(issue)
                                    || (o.status().equals("OFFERED")
                                                    || o.status().equals("STARTED"))
                                            && taken != null
                                            && !taken.owedBack()
                                            && Takes.stands(taken, board, issue);
                        });
    }

    /**
     * The board as it stood before an offer's own take: each issue the take holds that stands in
     * the offer's working state shown in the state it came from, its version kept.
     *
     * @param board the board as it stands
     * @param offer the offer
     * @return that board, the one given for an offer that took nothing
     */
    static Board beforeTake(final Board board, final Offer offer) {
        final Claim taken = offer.claim();
        if (taken == null) {
            return board;
        }
        final Map<String, String> from = new LinkedHashMap<>();
        taken.from()
                .forEach(
                        (id, state) ->
                                board.issue(id)
                                        .filter(i -> i.state().equals(offer.binding().state()))
                                        .ifPresent(i -> from.put(id, state)));
        if (from.isEmpty()) {
            return board;
        }
        // Each issue keeps its version, so what a person saw is still judged as it stands.
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        !from.containsKey(i.id())
                                                ? i
                                                : new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        i.title(),
                                                        from.get(i.id()),
                                                        i.size(),
                                                        i.blockedBy(),
                                                        i.parent(),
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk(),
                                                        i.estimate(),
                                                        i.minutes(),
                                                        i.tokens(),
                                                        i.priority(),
                                                        i.warnings(),
                                                        i.waitsOn(),
                                                        i.version(),
                                                        i.labels(),
                                                        i.stateSince(),
                                                        i.created(),
                                                        i.plan(),
                                                        i.names()))
                        .toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                List.of(),
                board.takes());
    }
}
