package org.fuin.porelo.planner.core.plan;

import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** Says who makes the change being written: the caller the app knows, the planner otherwise. */
@FunctionalInterface
public interface PlanMakers {

    /** Every change is the planner's own. */
    PlanMakers PLANNER = work -> Maker.PLANNER;

    /**
     * The maker of the change being written now.
     *
     * @param work the work record as it stood before the change, for a task's role and offer
     * @return the maker
     */
    Maker maker(Snapshot work);

    /**
     * The maker of the change being written now to a story's run.
     *
     * @param work the work record as it stood before the change, for a task's role and offer
     * @param story the story whose run the write changes, or null where it names none
     * @return the maker
     * @throws Unattributed when the change cannot be given to one maker
     */
    default Maker maker(final Snapshot work, final @Nullable String story) {
        return maker(work);
    }

    /**
     * The maker of a save that ended, named by the label the save kept of its caller: a person for
     * none, else the task by its role and offer where the work record still names one, and by the
     * label itself where it names none.
     *
     * @param work the work record as it stands
     * @param story the story whose item the save moved
     * @param caller the save's label of its caller, empty for the person's
     * @return the maker
     */
    default Maker saved(final Snapshot work, final String story, final String caller) {
        return caller.isEmpty() ? Maker.PERSON : Maker.label(caller);
    }

    /**
     * The reason the maker of the change being written gave for it.
     *
     * @param work the work record as it stood before the change
     * @return the reason, or null when the maker gave none
     */
    default @Nullable Reason reason(final Snapshot work) {
        return null;
    }

    /** A change no maker can be named for: it is written without its plan's events, and told. */
    final class Unattributed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * A change that cannot be given to one maker.
         *
         * @param reason why, in words that name no account
         */
        public Unattributed(final String reason) {
            super(reason);
        }
    }
}
