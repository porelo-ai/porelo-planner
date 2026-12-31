package org.fuin.porelo.planner.analysis;

import java.util.ArrayList;
import java.util.List;

/**
 * The analysis a story's run would get with the work rules' values; working it out makes nothing.
 *
 * @param agents its agents, the lanes before the whole-set reviewers
 * @param hours how long it runs
 * @param tokensPerIssue its usage bound per issue
 * @param offers the agent programs the project names, once each
 */
public record Proposed(
        List<Agent> agents, int hours, long tokensPerIssue, List<Rules.Offer> offers) {

    /** Keeps its lists as they are. */
    public Proposed {
        agents = List.copyOf(agents);
        offers = List.copyOf(offers);
    }

    /**
     * What one of its agents may run with: its own program first, then every other the project
     * names.
     *
     * @param agent the agent
     * @return each program once, with the model proposed for it
     */
    public List<Rules.Offer> offered(final Agent agent) {
        final List<Rules.Offer> offered = new ArrayList<>();
        offered.add(new Rules.Offer(agent.agent(), agent.model()));
        offers.stream().filter(offer -> !offer.agent().equals(agent.agent())).forEach(offered::add);
        return List.copyOf(offered);
    }
}
