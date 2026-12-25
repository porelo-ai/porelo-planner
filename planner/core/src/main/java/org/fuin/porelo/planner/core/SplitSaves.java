package org.fuin.porelo.planner.core;

import java.util.Set;

/**
 * Makes the issues of a split in the project's tracker, each by a save of its own under an id drawn
 * before, so the queue can be asked by that id what became of it.
 */
public interface SplitSaves {

    /** What is known of a save. */
    sealed interface Fate {

        /**
         * The issue stands.
         *
         * @param issue its id
         */
        record Made(String issue) implements Fate {}

        /**
         * The issue was not made and will not be.
         *
         * @param problem why, as the answer carries it
         */
        record Refused(String problem) implements Fate {}

        /**
         * It is not known yet.
         *
         * @param queued whether the queue still has the save and tells of its end
         */
        record Open(boolean queued) implements Fate {}
    }

    /**
     * An issue to make in the workflow's backlog state.
     *
     * @param story the story it is made in
     * @param title its title
     * @param mustBeTrue the paragraph its text opens with
     * @param repository the repository it is made in
     * @param minutes its estimate
     */
    record NewIssue(String story, String title, String mustBeTrue, String repository, int minutes) {

        /** Names the members, never a value. */
        @Override
        public String toString() {
            return "NewIssue[story, title, mustBeTrue, repository, minutes]";
        }
    }

    /**
     * Makes an issue.
     *
     * @param group the id of its save, which the queue never took
     * @param issue the issue
     * @return what became of it
     */
    Fate make(String group, NewIssue issue);

    /**
     * Finds out what became of a save the queue cannot tell of: one still held for the person stays
     * open, an issue found on the board that is none of the others is that save's, and one that is
     * on no board was not made.
     *
     * @param group the id of its save
     * @param issue the issue
     * @param others the issues known to be made by another save
     * @return what became of it
     */
    Fate found(String group, NewIssue issue, Set<String> others);

    /**
     * Moves an issue made into the workflow's backlog state, where it was not made in it.
     *
     * @param group the id of the move's save
     * @param issue the issue's id
     * @param first whether that save was surely never tried
     * @return the issue as made, once nothing is left to do for its state, or open
     */
    Fate placed(String group, String issue, boolean first);
}
