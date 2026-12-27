package org.fuin.porelo.planner.store.tracker;

/**
 * Tells cheaply whether the tracker\'s board changed since the snapshot, so an unchanged one is not
 * read again.
 */
@FunctionalInterface
public interface ChangeProbe {

    /** A probe that never knows, so every refresh reads the whole project. */
    ChangeProbe ALWAYS_CHANGED = current -> false;

    /**
     * Answers whether nothing changed since the snapshot was read.
     *
     * @param current the snapshot the store holds
     * @return true only when the tracker says nothing changed
     */
    boolean unchanged(Snapshot current);

    /**
     * Looks once at what changed since the board held and answers the board to hold after it: the
     * board given when nothing changed, a board with the answer laid on and its token beside it, or
     * null when only a whole read can tell.
     *
     * @param current the snapshot the store holds
     * @return the board to hold, the one given when nothing changed, or null for a whole read
     */
    default @org.jspecify.annotations.Nullable Snapshot look(final Snapshot current) {
        if (unchanged(current)) {
            return current;
        }
        return listsChanged(current);
    }

    /**
     * The board held with only the lists of open issues off it replaced, when the last {@link
     * #unchanged} found the board itself unchanged and only those lists changed; taken once.
     *
     * @param current the snapshot the store holds, which that look was made for
     * @return the board with the new lists, or null when the board itself changed, the look was
     *     made for another board or the probe cannot tell
     */
    default @org.jspecify.annotations.Nullable Snapshot listsChanged(final Snapshot current) {
        return null;
    }

    /**
     * Tells the probe the store now holds the board {@link #listsChanged} answered, so the next
     * look asks the tracker from that board's token; until then a look asks from the token before.
     *
     * @param held the board the store took
     */
    default void held(final Snapshot held) {
        // A probe that keeps no token has nothing to move on.
    }

    /**
     * Answers why the last look failed, while the board held stands as it was.
     *
     * @return the failure, or empty after a look that answered and for a probe that keeps none
     */
    default java.util.Optional<org.fuin.porelo.planner.store.LookFailure> lookFailure() {
        return java.util.Optional.empty();
    }

    /**
     * Answers whether a look that answered confirms the board held, so the time the board was last
     * confirmed moves with each look; for a probe that answers false only a whole read moves it.
     *
     * @return true for a probe whose looks confirm the whole board
     */
    default boolean confirmsByLook() {
        return false;
    }

    /**
     * Answers whether the store looks once after its own save, so the change it wrote is taken as
     * its own; a probe whose tracker lays the store's writes on its copy needs no such look.
     *
     * @return true for a probe that looks after a save
     */
    default boolean looksAfterSaves() {
        return true;
    }

    /**
     * Answers the pace the tracker asks for; a probe that knows none never holds.
     *
     * @return the pace
     */
    default Pace pace() {
        return Pace.STEADY;
    }

    /**
     * Forgets what the probe learned of the tracker's answers, after the store read the project
     * whole outside it, so the next look starts anew rather than taking tags from before that read.
     */
    default void forget() {
        // A probe that keeps nothing has nothing to forget.
    }

    /**
     * Takes the next look's answers as the board's own, after the store wrote and read again only
     * what it wrote, so its own save is never taken for another's change and the project is not
     * read whole for it.
     */
    default void adoptNext() {
        // A probe that keeps nothing has nothing to take.
    }

    /**
     * Answers whether a whole read already gives the probe the token of the board it read, so no
     * look is made right after it to learn where the board stands.
     *
     * @return true for a probe that asks from the token of every whole read
     */
    default boolean readsGiveTheToken() {
        return false;
    }

    /**
     * Answers whether an issue the board's issues wait on, or stand under, may have changed off the
     * board, so the waits and the parents are read again; a probe that cannot tell answers true
     * whenever the board names any.
     *
     * @param current the snapshot the store holds
     * @return whether they are to be read again
     */
    default boolean waitsChanged(final Snapshot current) {
        return !current.waits().isEmpty() || !current.parents().isEmpty();
    }

    /**
     * Drops the board the last look answered, which the store does not hold since a save held a
     * newer one meanwhile: what that look laid where a save's expectations come from is given back.
     */
    default void dropped() {
        // A probe that lays nothing has nothing to give back.
    }

    /** Takes the answers of the last {@link #waitsChanged} as read, once the waits were read. */
    default void waitsRead() {
        // A probe that keeps nothing has nothing to take.
    }

    /**
     * Notes that the store read the project whole, so a repository found unreadable is asked again.
     */
    default void readWhole() {
        // A probe that keeps nothing has nothing to note.
    }

    /**
     * Takes every change a look sees for a while as the store's own save, which the tracker's lists
     * show only a moment after it was written.
     */
    default void adoptSave() {
        adoptNext();
    }
}
