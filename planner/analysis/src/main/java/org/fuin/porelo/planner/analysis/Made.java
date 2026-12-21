package org.fuin.porelo.planner.analysis;

import java.util.List;

/**
 * An analysis made and not yet started.
 *
 * @param id its id
 * @param chat the name of its chat
 * @param agents the agents its start will start
 */
public record Made(String id, String chat, List<Agent> agents) {

    /** Keeps its list as it is. */
    public Made {
        agents = List.copyOf(agents);
    }
}
