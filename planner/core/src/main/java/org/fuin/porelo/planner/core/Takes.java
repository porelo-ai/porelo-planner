package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/**
 * Which issues a run took on the board: those a claim of its offers holds. An issue in an offer's
 * working state that none holds was taken by another planner, so the run moves it no further.
 */
public final class Takes {

    private Takes() {}

    /**
     * Whether a claim of the offers given holds the issue: one not owed back, of an offer that was
     * started or still waits for its Start. A take whose task this run started holds by the state
     * alone, since the run moves the issue on itself; one carried void from an earlier run holds
     * only while the issue did not move since.
     *
     * @param board the board as read now, by which a take's issue moved again since is no longer
     *     its own
     * @param offers the run's offers
     * @param issue the issue's id
     * @return whether a take of the run holds it
     */
    public static boolean held(final Board board, final List<Offer> offers, final String issue) {
        for (final Offer offer : offers) {
            final Claim claim = offer.claim();
            if (claim != null
                    && (offer.task() == null || offer.status().equals("VOID")
                            ? stands(claim, board, issue)
                            : claim.holds(issue))
                    && !claim.owedBack()
                    && (claim.startSent() || !offer.status().equals("VOID"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a claim of the offers given that is owed back still holds the issue: it stands where
     * that take put it until the give-back writes it back, and is nobody else's meanwhile.
     *
     * @param board the board as read now, by which a take's issue moved again since is no longer
     *     its own
     * @param offers the run's offers
     * @param issue the issue's id
     * @return whether a take owed back holds it
     */
    public static boolean owed(final Board board, final List<Offer> offers, final String issue) {
        for (final Offer offer : offers) {
            final Claim claim = offer.claim();
            if (claim != null && stands(claim, board, issue) && claim.owedBack()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The issues of the offer's binding that stand in its working state while no claim of the run's
     * offers holds them, each with the one line why; the run moves none of them.
     *
     * @param board the board as read now
     * @param offers the run's offers
     * @param offer the offer whose move is judged
     * @return the issues another planner holds, by id
     */
    static Map<String, String> anothers(
            final Board board, final List<Offer> offers, final Offer offer) {
        final String working = offer.binding().state();
        final Map<String, String> anothers = new LinkedHashMap<>();
        for (final String id : offer.binding().issues()) {
            final Issue issue = board.issue(id).orElse(null);
            if (issue != null && issue.state().equals(working) && !held(board, offers, id)) {
                anothers.put(id, said(working));
            }
        }
        return anothers;
    }

    /**
     * The mark of an issue's last move as its store tells it: when it entered its state. A version
     * is no mark, since it is the hash of the issue's values, which a move back and a new take
     * restore.
     *
     * @param issue the issue as read
     * @return the mark, or null where the store tells none
     */
    public static @Nullable String mark(final Issue issue) {
        final java.time.Instant since = issue.stateSince();
        return since == null ? null : "since " + since;
    }

    /**
     * Whether a take still holds the issue on the board as read: it moved it, and its mark, where
     * kept, is the issue's now. An issue the board does not hold is judged by the take alone.
     *
     * @param claim the take
     * @param board the board as read now
     * @param issue the issue's id
     * @return whether the take holds it now
     */
    public static boolean stands(final Claim claim, final Board board, final String issue) {
        final Issue now = board.issue(issue).orElse(null);
        return now == null ? claim.holds(issue) : claim.stands(issue, mark(now));
    }

    /** Why an issue in the working state given is not the run's to move. */
    static String said(final String working) {
        return "it stands in "
                + working
                + ", which no take of this run made, so another planner holds it and nothing"
                + " moves it";
    }
}
