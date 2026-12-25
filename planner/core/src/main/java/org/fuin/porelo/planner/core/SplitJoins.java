package org.fuin.porelo.planner.core;

import java.util.Map;
import java.util.Set;

/** Takes the issues a split made in a story into the plan that works the story. */
public interface SplitJoins {

    /** Takes no issue into a plan and refuses none: each stays in the backlog. */
    SplitJoins NONE =
            new SplitJoins() {
                @Override
                public void refuseUnlessTakes(final String plan, final String story) {
                    // It takes none, whatever the story, so there is nothing to refuse.
                }

                @Override
                public Joined join(
                        final String plan,
                        final String story,
                        final Map<String, Integer> minutesByIssue) {
                    return new Joined(Set.of(), minutesByIssue.keySet());
                }
            };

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
     * @param minutesByIssue each issue's estimate, by its id
     * @return which the plan works now
     */
    Joined join(String plan, String story, Map<String, Integer> minutesByIssue);
}
