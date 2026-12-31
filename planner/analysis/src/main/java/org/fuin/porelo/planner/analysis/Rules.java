package org.fuin.porelo.planner.analysis;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What the work rules give an analysis.
 *
 * @param owners the agent responsible for each repository, by the repository's name; a repository
 *     it does not name is a lane of its own
 * @param lane the role, agent program and model of a lane's agent
 * @param reviewers the whole-set reviewers, each reading every repository of the project
 * @param hours how long an analysis runs, 1 to 168, or null where the rules name none
 * @param tokensPerIssue its usage bound per issue in its scope, above 0, or null where the rules
 *     name none
 * @param offers each agent program the project names with its model, once, in the order the person
 *     is offered them
 */
public record Rules(
        Map<String, String> owners,
        Agent lane,
        List<Reviewer> reviewers,
        @Nullable Integer hours,
        @Nullable Long tokensPerIssue,
        List<Offer> offers) {

    /** The hours an analysis runs where the rules name none, or none in range. */
    public static final int HOURS = 1;

    /** The usage bound per issue where the rules name none, or none in range. */
    public static final long TOKENS_PER_ISSUE = 40_000_000L;

    /** Keeps its map and list as they are. */
    public Rules {
        owners = Map.copyOf(owners);
        reviewers = List.copyOf(reviewers);
        offers = List.copyOf(offers);
    }

    /**
     * Rules that offer each agent its own program alone.
     *
     * @param owners the agent responsible for each repository
     * @param lane the role, agent program and model of a lane's agent
     * @param reviewers the whole-set reviewers
     * @param hours how long an analysis runs, or null
     * @param tokensPerIssue its usage bound per issue, or null
     */
    public Rules(
            final Map<String, String> owners,
            final Agent lane,
            final List<Reviewer> reviewers,
            final @Nullable Integer hours,
            final @Nullable Long tokensPerIssue) {
        this(owners, lane, reviewers, hours, tokensPerIssue, List.of());
    }

    /**
     * The hours an analysis runs: the rules' where they lie in 1 to 168, else {@value #HOURS}.
     *
     * @return the hours
     */
    public int hoursOrBuiltIn() {
        return hours != null && hours >= 1 && hours <= 168 ? hours : HOURS;
    }

    /**
     * The usage bound per issue: the rules' where it is above 0, else {@value #TOKENS_PER_ISSUE}.
     *
     * @return the tokens per issue
     */
    public long tokensPerIssueOrBuiltIn() {
        return tokensPerIssue != null && tokensPerIssue > 0 ? tokensPerIssue : TOKENS_PER_ISSUE;
    }

    /**
     * The role, agent program and model an agent runs with.
     *
     * @param role the role
     * @param agent the agent program, as a run's work rule names it
     * @param model the model
     */
    public record Agent(String role, String agent, String model) {}

    /**
     * A whole-set reviewer.
     *
     * @param name its name, unique among the analysis's agents
     * @param role the role
     * @param agent the agent program, as a run's work rule names it
     * @param model the model
     */
    public record Reviewer(String name, String role, String agent, String model) {}

    /**
     * An agent program an analysis's agent may run with instead of its own.
     *
     * @param agent the agent program
     * @param model the model the project names for it
     */
    public record Offer(String agent, String model) {}
}
