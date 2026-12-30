package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * The planner's take of an offer's issues on the board, written right before Porelo's Start: the
 * issues move to their working state by one write the store checks against the versions read just
 * before, so where two planners carry one project, a group's issues are worked by one of them.
 */
public interface OfferTakes {

    /**
     * Takes nothing: every offer starts as it waits, as for the assistant, which stands in no run.
     */
    OfferTakes NONE =
            new OfferTakes() {
                @Override
                public Take take(final String project, final String offer) {
                    return new Take.Free();
                }

                @Override
                public boolean sent(
                        final String project,
                        final String offer,
                        final @Nullable Instant releaseEnd) {
                    return true;
                }

                @Override
                public boolean unsent(final String project, final String offer) {
                    // Nothing was taken, so no Start is kept.
                    return true;
                }

                @Override
                public void owe(final String project, final String offer) {
                    // Nothing was taken, so nothing is owed back.
                }
            };

    /**
     * Takes the offer's issues that stand free, or finds the take its record holds.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @return what became of the take
     */
    Take take(String project, String offer);

    /**
     * Keeps in the work record that Porelo's Start of the offer is sent now, before it is sent.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @param releaseEnd the latest end of a key its stock held as read before the Start, kept on
     *     its run where it is later than the one kept, or null where none was read
     * @return whether the record keeps it; false where the record could not be written now, so the
     *     Start waits for a later pass
     */
    boolean sent(String project, String offer, @Nullable Instant releaseEnd);

    /**
     * Whether the work record keeps a Start of the offer whose answer is not known, as after a
     * restart of the planner.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @return whether Porelo may hold a task of the offer
     */
    default boolean unanswered(final String project, final String offer) {
        return false;
    }

    /**
     * Keeps in the work record that the offer's Start made no task, as when Porelo answered that it
     * waits, so a restart starts it again.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @return whether the record says so; false while a save of its run is on its way
     */
    boolean unsent(String project, String offer);

    /**
     * Keeps on the offer's run the latest end of a key a pass read in its stock, where it is later
     * than the one kept.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @param end the end read
     * @return whether the run keeps it or a later one; false while a save of its run is on its way
     */
    default boolean releaseSeen(final String project, final String offer, final Instant end) {
        return true;
    }

    /**
     * The release end the offer's run keeps, as from before a restart of the planner.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @return the end, or null where the run keeps none
     */
    default @Nullable Instant releaseEnd(final String project, final String offer) {
        return null;
    }

    /**
     * Keeps in the work record that the offer's take is owed back to where its issues came from.
     *
     * @param project the project's name
     * @param offer the offer's id
     */
    void owe(String project, String offer);

    /** What became of a take. */
    sealed interface Take {

        /** Nothing is the planner's to take, such as for an offer no run holds; it starts. */
        record Free() implements Take {}

        /**
         * The take stands in the record.
         *
         * @param sent whether the record keeps a Start of the offer sent before
         * @param written whether this call wrote the take, a new one
         */
        record Taken(boolean sent, boolean written) implements Take {}

        /**
         * The offer is never started: another planner holds its issues, or the take may have
         * written in part and halted its run.
         *
         * @param why one line why
         */
        record Lost(String why) implements Take {}

        /**
         * Nothing was written now: the store was busy or refused before writing, or the record is
         * held; the take is tried again at a later pass.
         *
         * @param why one line why
         */
        record Later(String why) implements Take {}
    }
}
