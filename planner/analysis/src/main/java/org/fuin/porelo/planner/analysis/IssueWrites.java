package org.fuin.porelo.planner.analysis;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The port through which an analysis writes what the person accepted, implemented outside it. */
public interface IssueWrites {

    /**
     * What an acceptance writes into one issue: its analysis, where the person accepted one, and
     * the person's decisions, in the order they are written.
     *
     * @param analysis the issue's accepted analysis, or null for none
     * @param decisions the decisions written under its Operator decisions
     */
    record Accepted(Result.@Nullable IssueAnalysis analysis, List<String> decisions) {

        /** Keeps a copy of the decisions. */
        public Accepted {
            decisions = List.copyOf(decisions);
        }
    }

    /**
     * A proposal the acceptance applies.
     *
     * @param point the point, as a refusal names it
     * @param proposal the proposal
     */
    record Change(String point, Result.Proposal proposal) {}

    /**
     * Everything one acceptance writes.
     *
     * @param issues what it writes into each issue, by issue
     * @param changes the proposals it applies, the blockers taken out before those added
     * @param blockers the blockers held beside the board's, by the issue that waits
     */
    record Whole(
            Map<String, Accepted> issues,
            List<Change> changes,
            Map<String, List<String>> blockers) {

        /** Keeps the issues in their order, and copies. */
        public Whole {
            issues = Collections.unmodifiableMap(new LinkedHashMap<>(issues));
            changes = List.copyOf(changes);
            blockers = Map.copyOf(blockers);
        }
    }

    /**
     * Checks, before the acceptance writes anything, that the board takes all of it together, so
     * everything the board is known to refuse refuses the acceptance with nothing written.
     *
     * @param whole what the acceptance writes
     * @throws AnalysisRefusal NOT_ACCEPTABLE, with one reason for each issue and each proposal the
     *     board refuses
     */
    void check(Whole whole);

    /**
     * Writes an issue's analysis into its sections: its plan, size, estimate and what is still to
     * be checked.
     *
     * @param issue the issue
     * @param plan the plan
     * @param size the size
     * @param estimate the estimate in minutes
     * @param toCheck what is still to be checked
     * @param acceptance the issue's Acceptance, written into its Acceptance section; null where the
     *     analysis gave none, which leaves the section as it is
     * @throws AnalysisRefusal NOT_ACCEPTABLE, naming the issue and why the board refused it
     */
    void analysis(
            String issue,
            String plan,
            String size,
            int estimate,
            List<String> toCheck,
            @Nullable String acceptance);

    /**
     * Writes one decision of the person under the issue's Operator decisions.
     *
     * @param issue the issue
     * @param decision the decision, one line
     * @throws AnalysisRefusal NOT_ACCEPTABLE, naming the issue and why the board refused it
     */
    void decision(String issue, String decision);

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
