package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.jspecify.annotations.Nullable;

/**
 * The saves one project's outbox keeps for the person, and the calls that resend or drop them: the
 * seam between the owner account's calls and the project's outbox, its runner and its runs.
 */
interface HeldSaves {

    /** Runs that keep no refused event: nothing of a run is saved again. */
    RefusedEventResave NO_RUNS =
            new RefusedEventResave() {
                @Override
                public boolean resavable(final String story, final String group) {
                    return false;
                }

                @Override
                public Board resave(final String story, final String group) {
                    throw WorkRefusal.runChanged(story, "The run keeps no refused event.");
                }
            };

    /** A project whose saves go through no outbox: it keeps nothing, so nothing is resent. */
    HeldSaves NONE =
            new HeldSaves() {
                @Override
                public List<CommandOutbox.Group> groups() {
                    return List.of();
                }

                @Override
                public CommandOutcome resend(final String group) {
                    throw new IllegalStateException("The project keeps no group " + group + ".");
                }

                @Override
                public void drop(final String group) {
                    throw new IllegalStateException("The project keeps no group " + group + ".");
                }

                @Override
                public RefusedEventResave runs() {
                    return NO_RUNS;
                }
            };

    /**
     * The keys callers gave the project's saves.
     *
     * @return the keys, or null for a project that takes no save
     */
    default @Nullable KeptKeys keys() {
        return null;
    }

    /**
     * A group written whole that the outbox still keeps.
     *
     * @param group the group's id
     * @return the group as kept, or empty when it keeps it no more or never wrote it
     */
    default java.util.Optional<CommandOutbox.Saved> written(final String group) {
        return java.util.Optional.empty();
    }

    /**
     * The window whose save queued a group the outbox holds.
     *
     * @param group the group's id
     * @return the window's id; empty for none, or for a group the outbox does not hold
     */
    default String window(final String group) {
        return "";
    }

    /**
     * A group written on the call that the store stopped, with nothing kept to send again.
     *
     * @param why why it was stopped
     * @param items the items of it that stand, or those it would have written where none does
     * @param thrown the class of a failure the planner did not foresee, empty for any other
     * @param sure whether surely nothing of what was stopped was written
     */
    record Stopped(SaveFailure why, List<String> items, String thrown, boolean sure) {

        /**
         * The refusals made before the refused call writes anything. Any other one, as a tracker
         * that did not answer or a save written in part, may have left more than the items name.
         */
        private static final java.util.Set<String> BEFORE_WRITING =
                java.util.Set.of(
                        "NoSuchStory",
                        "NoSuchIssue",
                        "WorkflowMissing",
                        "CredentialRefused",
                        "NoForgeAccess",
                        "VaultLocked",
                        "ItemsDirectoryRefused",
                        "StaleRevision",
                        "Changed",
                        "BasisIncomplete",
                        "NotSavable",
                        "InStory",
                        "Busy");

        /** Copies the items. */
        public Stopped {
            items = List.copyOf(items);
        }

        /**
         * One stopped on its call. Where a write of it stands the reason tells nothing of the
         * whole: a later stage is refused before it writes though an earlier one was written.
         *
         * @param why why it was stopped
         * @param items the items of it that stand, or those it would have written
         * @param stands whether a write of it stands
         * @return the stopped save
         */
        static Stopped onCall(
                final SaveFailure why, final List<String> items, final boolean stands) {
            return new Stopped(why, items, "", !stands && BEFORE_WRITING.contains(why.name()));
        }
    }

    /**
     * A group written on the call that the store stopped and that is kept no more for a resend.
     *
     * @param group the group's id
     * @return why it was stopped, or empty when it was written, is kept no more or never ran
     */
    default java.util.Optional<Stopped> stopped(final String group) {
        return java.util.Optional.empty();
    }

    /**
     * Keeps how a save written on the call ended, a batch of moves through stages, which no queue
     * took: written whole with the revision it left, or stopped with the store's reason, so getSave
     * reads it as it reads a queued save's end. Nothing of it is held to be sent again.
     *
     * @param group the save's id, drawn by the caller
     * @param revision the board's revision after it, empty when none was read
     * @param items the items of which a write stands, each once, in order
     * @param stopped why the store stopped it part way, or null when it was written whole
     * @return whether it is kept; false for a project that keeps no save's end, whose caller then
     *     names no save
     */
    default boolean wroteOnCall(
            final String group,
            final String revision,
            final List<String> items,
            final @Nullable SaveFailure stopped) {
        return false;
    }

    /**
     * The items of the group the project's worker writes now, while it is no longer pending in the
     * outbox and not yet kept written: a save in that gap is still saving.
     *
     * @param group the group's id
     * @return its items, or empty when the worker does not write it now
     */
    default java.util.Optional<List<String>> working(final String group) {
        return java.util.Optional.empty();
    }

    /**
     * The version the window's newest save written whole left of each item it wrote, as the outbox
     * keeps it.
     *
     * @param window the window's id
     * @return the versions by item id; empty for none kept
     */
    default java.util.Map<String, String> left(final String window) {
        return java.util.Map.of();
    }

    /**
     * How long after a try whose outcome the tracker did not tell a board read begins before it
     * judges that try: how long one call may write, as the limits are set, and the tracker's lag.
     *
     * @return the wait
     */
    default java.time.Duration untoldWait() {
        return UnknownOutcomes.WAIT;
    }

    /**
     * What the store shows now of the commands of a held group whose write the tracker did not
     * tell; looked up once for a try, and again only after the wait.
     *
     * @param group the group
     * @param tried its untold try
     * @return the looks by command id, without those the store cannot tell of; empty when the
     *     tracker could not be read, so nothing is judged now
     */
    default java.util.Optional<java.util.Map<String, org.fuin.porelo.planner.store.Sought>> looks(
            final CommandOutbox.Group group, final CommandOutbox.Try tried) {
        return java.util.Optional.of(java.util.Map.of());
    }

    /**
     * What the last look for the commands of a held group showed, asking the tracker nothing.
     *
     * @param group the group
     * @param tried its untold try
     * @return the looks by command id; empty when that try was not looked up yet
     */
    default java.util.Optional<java.util.Map<String, org.fuin.porelo.planner.store.Sought>> looked(
            final CommandOutbox.Group group, final CommandOutbox.Try tried) {
        return java.util.Optional.of(java.util.Map.of());
    }

    /**
     * Tells whether a group waits for the tracker to take calls again.
     *
     * @param group the group's id
     * @return true while it waits so
     */
    default boolean waits(final String group) {
        return false;
    }

    /**
     * Sends a held window's group whose write the tracker did not tell again on the planner's own
     * judgment, without the commands it found standing, only while its one untold try, its newest,
     * ended at the time given.
     *
     * @param group the group's id
     * @param tried when its untold try ended, as judged
     * @param judged the judgment
     * @return what became of it
     * @throws IllegalStateException when it runs, or no longer stands as judged
     */
    default CommandOutcome resendUntold(
            final String group,
            final java.time.Instant tried,
            final UnknownOutcomes.Judgment judged) {
        throw new IllegalStateException("The project sends no group " + group + " again.");
    }

    /**
     * The clock the saves' tries are timed by, which the tracker's lag after a try is measured by.
     *
     * @return the clock
     */
    default java.time.Clock clock() {
        return java.time.Clock.systemUTC();
    }

    /**
     * Takes a held group the board shows written out of the held saves and keeps it written, its
     * state then reading saved; where no group is kept written it is dropped.
     *
     * @param group the group's id
     * @param revision the revision of the board that showed it written
     * @param items the items it wrote or made
     * @param tries the group's tries as it was judged by; it is kept written only while it still
     *     holds exactly these, held
     * @throws IllegalStateException when it runs, or no longer stands as judged
     */
    default void landed(
            final String group,
            final String revision,
            final List<String> items,
            final List<CommandOutbox.Try> tries) {
        drop(group);
    }

    /**
     * Takes a held group of which nothing is left to write, as the board shows it or a later change
     * replaced it, out of the held saves and keeps its end to be read; where no end is kept it is
     * dropped.
     *
     * @param group the group's id
     * @param revision the revision of the board it was judged by
     * @param items the items it would have written
     * @param tries the group's tries as it was judged by; it leaves only while it still holds
     *     exactly these, held
     * @throws IllegalStateException when it runs, or no longer stands as judged
     */
    default void needless(
            final String group,
            final String revision,
            final List<String> items,
            final List<CommandOutbox.Try> tries) {
        drop(group);
    }

    /**
     * Every group the outbox holds not written whole, this source's first in order, then those kept
     * from other sources; those still running included.
     *
     * @return the groups
     */
    List<CommandOutbox.Group> groups();

    /**
     * Sends a window's held group again through the project's runner, each command with the
     * versions it was judged on.
     *
     * @param group the group's id
     * @return what became of it
     * @throws IllegalStateException when the outbox holds the group no longer, or not held
     * @throws org.fuin.porelo.planner.store.StoreException.Busy while the project's saves stop; the
     *     group stays as it was
     */
    CommandOutcome resend(String group);

    /**
     * Removes a held group from the outbox.
     *
     * @param group the group's id
     * @throws IllegalStateException when the outbox holds the group no longer, or not held
     * @throws org.fuin.porelo.planner.store.StoreException.Busy while the project's saves stop; the
     *     group stays as it was
     */
    void drop(String group);

    /**
     * The project's runs, which save their own refused groups again; the adapter given takes a
     * group saved again out of the outbox.
     *
     * @return the runs
     */
    RefusedEventResave runs();
}
