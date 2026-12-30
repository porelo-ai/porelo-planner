package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.contracts.daemon.agents.AgentSignIn;
import org.fuin.porelo.contracts.daemon.agents.AgentSignInsAnswer;
import org.fuin.porelo.contracts.daemon.agents.AgentSignInsRequest;
import org.fuin.porelo.contracts.daemon.agents.AgentsClient;
import org.fuin.porelo.contracts.daemon.agents.Operation;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.SignInLooks;

/** How the agents are signed in, as this machine's Porelo reads it from the Porelo-Vault. */
public final class SignInLooksOverCalls implements SignInLooks {

    /** How long the call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public SignInLooksOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Look look() {
        try {
            final AgentSignInsAnswer answer =
                    calls.call(
                            Operation.AGENT_SIGN_INS,
                            LIMIT,
                            (porelod, limits) ->
                                    new AgentsClient(porelod)
                                            .agentSignIns(new AgentSignInsRequest(), limits));
            final Map<String, State> agents = new HashMap<>();
            for (final AgentSignIn each : answer.signIns()) {
                agents.put(each.agent(), state(each.state()));
            }
            return new Look.Answered(agents);
        } catch (final PoreloCalls.Refusal refused) {
            // Porelo says nothing of any agent, so the start is tried and its own answer tells.
            return new Look.Answered(Map.of());
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Look.Unanswered();
        }
    }

    private static State state(final String word) {
        return switch (word) {
            case "NOT_SIGNED_IN" -> State.SIGNED_OUT;
            case "SIGNED_IN" -> State.SIGNED_IN;
            case "VAULT_LOCKED" -> State.VAULT_LOCKED;
            default -> State.CANNOT_SAY;
        };
    }
}
