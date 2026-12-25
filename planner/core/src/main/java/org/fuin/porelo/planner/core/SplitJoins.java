package org.fuin.porelo.planner.core;

import java.util.Set;

/** Takes the issues a split made in a story into the plan that works the story. */
public interface SplitJoins {

    /**
     * What became of the issues.
     *
     * @param joined those the plan works now
     * @param outside those left in the backlog
     */
    record Joined(Set<String> joined, Set<String> outside) {

        /** Copies the issues. */
        public Joined {
            joined = Set.copyOf(joined);
            outside = Set.copyOf(outside);
        }
    }

    /**
     * Refuses a story whose new issues the plan would not take, before any is made.
     *
     * @param plan the plan's id
     * @param story the story's id
     * @throws WorkRefusal why it takes none
     */
    void refuseUnlessTakes(String plan, String story);

    /**
     * Takes the issues into the plan; the same call again changes nothing.
     *
     * @param plan the plan's id
     * @param story the story they were made in
     * @param issues their ids
     * @return which the plan works now
     */
    Joined join(String plan, String story, Set<String> issues);
}
