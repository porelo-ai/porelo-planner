package org.fuin.porelo.planner.analysis;

import java.util.List;

/** The port through which an analysis writes what the person accepted, implemented outside it. */
public interface IssueWrites {

    /**
     * Writes an issue's analysis into its sections: its plan, size, estimate and what is still to
     * be checked.
     *
     * @param issue the issue
     * @param plan the plan
     * @param size the size
     * @param estimate the estimate in minutes
     * @param toCheck what is still to be checked
     */
    void analysis(String issue, String plan, String size, int estimate, List<String> toCheck);

    /**
     * Files a new issue in a story.
     *
     * @param story the story
     * @param repository the repository
     * @param title the title
     * @param text the text
     * @param size the size
     * @param estimate the estimate in minutes
     * @return the new issue's id
     */
    String file(
            String story, String repository, String title, String text, String size, int estimate);

    /**
     * Changes an issue's size.
     *
     * @param issue the issue
     * @param size the new size
     */
    void size(String issue, String size);

    /**
     * Changes an issue's estimate.
     *
     * @param issue the issue
     * @param estimate the new estimate in minutes
     */
    void estimate(String issue, int estimate);

    /**
     * Adds or removes a blocker of an issue.
     *
     * @param issue the issue that waits
     * @param blocker the issue it waits on
     * @param added true to add the blocker, false to remove it
     */
    void blocker(String issue, String blocker, boolean added);
}
