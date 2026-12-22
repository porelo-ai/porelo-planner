package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;
import org.fuin.porelo.contracts.daemon.taskcontrol.AgentsAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.AgentsRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The agents installed on this machine that take no model, read from Porelo's agent list: an agent
 * whose definition declares no model flag, which Porelo's Start refuses any model for.
 */
public final class PoreloAgents {

    private static final Logger LOG = LoggerFactory.getLogger(PoreloAgents.class);

    /** How long the list may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloAgents(final PoreloCalls calls) {
        this.calls = calls;
    }

    /**
     * Names the listed agents whose definition declares no model flag.
     *
     * @return their names, or null when Porelo could not list its agents
     */
    public @Nullable Set<String> takingNoModel() {
        final AgentsAnswer answer;
        try {
            answer =
                    calls.call(
                            Operation.AGENTS,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod)
                                            .agents(new AgentsRequest(), limits));
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "Porelo's agents could not be listed, so each start keeps the model ordered: {}",
                    LogText.of(unread.toString()));
            return null;
        }
        final Set<String> none = new TreeSet<>();
        for (final org.fuin.porelo.contracts.daemon.taskcontrol.Agent agent : answer.agents()) {
            if (agent.modelFlag() == null || agent.modelFlag().isBlank()) {
                none.add(agent.name());
            }
        }
        return Set.copyOf(none);
    }

    /**
     * Names the listed agents that take no model, none where Porelo could not say.
     *
     * @return their names
     */
    public Set<String> takingNoModelOrNone() {
        final Set<String> none = takingNoModel();
        return none == null ? Set.of() : none;
    }
}
