package org.fuin.porelo.planner.store;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Takes the command groups of one project's saves and answers what became of each. */
public interface CommandQueue {

    /** The place a group has among the saves before it is submitted. */
    @FunctionalInterface
    interface Placed extends AutoCloseable {

        /** The place in a queue where nothing waits for anything. */
        Placed NONE = () -> {};

        /** Gives the place up; nothing once the group was submitted, whose end gives it up. */
        @Override
        void close();
    }

    /**
     * Gives a group its place among the saves before it is submitted, so a caller that first tells
     * of it elsewhere, as a run's mark in the work record does, is never passed in between by a
     * save of what the group touches. It never waits. Where nothing that runs now touches the same,
     * the place is the group's turn already. The same thread submits the group, or closes the place
     * when it does not.
     *
     * @param group the group, as it will be submitted
     * @return its place
     */
    default Placed place(final CommandGroup group) {
        return Placed.NONE;
    }

    /**
     * Gives a save that is still to be judged its place behind every save that came before, so a
     * later save of what it touches is not written while it is judged. It never waits. The next
     * group this thread gives to {@link #queue} takes the place over; until then, and where none is
     * queued, closing it gives it up.
     *
     * @param names what the save's request touches, as far as it tells
     * @return its place
     */
    default Placed arrives(final SaveOrder.Names names) {
        return Placed.NONE;
    }

    /**
     * Writes a group's commands in order, stopping at the first refused.
     *
     * @param group the group
     * @return its outcome
     */
    CommandOutcome submit(CommandGroup group);

    /**
     * Takes a group to be written later, after every group taken before it, and answers at once;
     * its end is told where the queue keeps its groups. A queue that keeps no groups writes it at
     * once, as {@link #submit} does, and answers its outcome.
     *
     * @param group the group
     * @return its outcome when it was written on the call, or null when it waits its turn
     */
    default @Nullable CommandOutcome queue(final CommandGroup group) {
        return submit(group);
    }

    /**
     * Answers the versions a window's new save is judged on when it is taken: for an item the board
     * holds at the version the window's own last save written left of it, while the window saw it
     * before that save, that version, so the person's own earlier move is no change to refuse the
     * new one for; every other item as the window saw it. A queue that keeps no groups answers what
     * the window saw.
     *
     * @param window the window's id, empty for none
     * @param seen the versions the window saw
     * @param board the board the store holds
     * @return the versions to judge the save on
     */
    default Basis seenBy(final String window, final Basis seen, final Board board) {
        return seen;
    }

    /**
     * Writes a group as {@link #submit} does, reading nothing after one written whole: its caller
     * reads what several groups wrote once. The outcome then holds no board to answer from.
     *
     * @param group the group
     * @return its outcome
     */
    default CommandOutcome submitUnread(final CommandGroup group) {
        return submit(group);
    }

    /**
     * Reads again what groups written with {@link #submitUnread} wrote.
     *
     * @param written the ids of the items written
     * @return the board after them, or null when it could not be read: every write stands then
     */
    default @Nullable Board readAfter(final Set<String> written) {
        return null;
    }

    /** What a queue tells of a group by its id alone, as after a stop of the planner. */
    sealed interface Known {

        /**
         * It is written whole.
         *
         * @param items the items it wrote or made, a new idea's story first
         */
        record Written(List<String> items) implements Known {

            /** Copies the items. */
            public Written {
                items = List.copyOf(items);
            }
        }

        /** The queue surely never took it, so nothing of it was sent. */
        record NeverTaken() implements Known {}

        /** It still waits for its turn, is being written or is held back: it may yet be written. */
        record Waiting() implements Known {}

        /**
         * It is held, refused or left, or the queue cannot tell; nothing of it is sent any more
         * unless somebody sends it again.
         *
         * @param standing the items of those of its commands that are surely written
         * @param changed the items of those refused since they changed, each with the places, none
         *     when the store named none
         */
        record Untold(List<String> standing, Map<String, List<String>> changed) implements Known {

            /** Copies the items. */
            public Untold {
                standing = List.copyOf(standing);
                changed = Map.copyOf(changed);
            }

            /** Opens the place of a part a person wrote that a stage's result would write over. */
            public static final String THEIRS = "THEIRS:";

            /** The parts a person wrote among the places of a change. */
            public static List<String> theirs(final List<String> places) {
                return places.stream()
                        .filter(place -> place.startsWith(THEIRS))
                        .map(place -> place.substring(THEIRS.length()))
                        .toList();
            }

            /** A group of which no command is known as refused since its item changed. */
            public Untold(final List<String> standing) {
                this(standing, Map.of());
            }

            /** A group of which no command is known as written. */
            public Untold() {
                this(List.of());
            }
        }
    }

    /**
     * Tells what the queue knows of a group it may have taken. A queue that keeps no groups cannot
     * tell.
     *
     * @param group the group's id
     * @return what it knows
     */
    default Known known(final String group) {
        return new Known.Untold();
    }

    /**
     * Tells what became of each command of a group it took, by the command's id.
     *
     * @param group the group's id
     * @param commands the ids of the group's commands
     * @return by id what is known; empty where the queue keeps nothing of the group, so what the
     *     tracker shows tells
     */
    default Map<String, CommandFate> fates(final String group, final List<String> commands) {
        return Map.of();
    }

    /**
     * Whether a stage's result of one of the issues was sent, its end was not told, and the tracker
     * may still not show what that try wrote: until it must, the result is neither looked up nor
     * sent again, or what it adds would stand twice. A queue that keeps no groups knows of none.
     *
     * @param issues the issues' ids
     * @return true while nothing read of one of them can tell
     */
    default boolean settling(final Set<String> issues) {
        return false;
    }

    /**
     * Lets go of a group kept refused of which surely nothing was written, so its caller may make
     * the same save anew and no copy of it is sent beside. A queue that cannot tell lets go of
     * none.
     *
     * @param group the group's id
     * @return whether it is let go; false when any of it may stand, waits or runs
     */
    default boolean letGo(final String group) {
        return false;
    }

    /**
     * Whether a group has ended and what of it stands is known, so its caller can take that back:
     * it is written, refused, also with a part of it written, given up or never taken. What is kept
     * of it for the owner account is given up with it, so nothing sends the rest later. A queue
     * that cannot tell answers false.
     *
     * @param group the group's id
     * @return whether nothing of it is sent any more; false while any of it waits, runs or may
     *     stand unseen
     */
    default boolean ends(final String group) {
        return false;
    }

    /**
     * The places of the saves written while their callers wait. A queue that keeps no groups has
     * nothing a save could wait behind.
     *
     * @return the turns
     */
    default SaveTurns turns() {
        return SaveTurns.NONE;
    }

    /**
     * The saves this queue ended, for whoever reads them later.
     *
     * @return them, none for a queue that keeps none
     */
    default EndedSaves ended() {
        return EndedSaves.NONE;
    }

    /**
     * Gives up a group refused before any of it was sent again, whose caller judges what of it does
     * not stand anew and sends that in a group of its own: nothing of it is kept for the owner
     * account, so no copy of a command is sent later beside the one sent again. A queue that keeps
     * nothing has nothing to give up.
     *
     * @param group the group's id, as it was submitted and answered
     */
    default void forget(final String group) {}
}
