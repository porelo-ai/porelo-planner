package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.contracts.daemon.common.ParameterValue;
import org.fuin.porelo.contracts.daemon.taskcontrol.CanStartAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.CanStartRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.MemoryLooks;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/** Whether memory is still short for a start, as this machine's Porelo judges it by CanStart. */
public final class MemoryLooksOverCalls implements MemoryLooks {

    /** How long the call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /** What Porelo calls each project's repositories, by the project's name. */
    private final Function<String, RepositoryKeys> repositories;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param repositories what Porelo calls each project's repositories, by the project's name
     */
    public MemoryLooksOverCalls(
            final PoreloCalls calls, final Function<String, RepositoryKeys> repositories) {
        this.calls = calls;
        this.repositories = repositories;
    }

    @Override
    public Look look(final PoreloStarts.Offer offer) {
        final @Nullable String name = StartsOverCalls.repository(offer.order());
        @Nullable String repository = null;
        if (name != null) {
            try {
                repository = repositories.apply(offer.project()).key(name);
            } catch (final StoreException unread) {
                return new Look.Unanswered();
            }
            if (repository == null) {
                // Start refuses it in its own words.
                return new Look.Goes();
            }
        }
        final CanStartRequest request = request(offer, repository);
        try {
            final CanStartAnswer answer =
                    calls.call(
                            Operation.CAN_START,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod).canStart(request, limits));
            // Answered before every obstacle that passes, so any other answer lets the start go.
            return "MEMORY_SHORT".equals(answer.outcome())
                    ? new Look.Short(StartRefusal.words(answer.detail()))
                    : new Look.Goes();
        } catch (final PoreloCalls.Refusal refused) {
            // A start as asked would be refused the same way, which its own answer tells.
            return new Look.Goes();
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Look.Unanswered();
        }
    }

    /** The question with what the start itself names of its project, repository and values. */
    private static CanStartRequest request(
            final PoreloStarts.Offer offer, final @Nullable String repository) {
        final WorkOrder.Task task = offer.order();
        final @Nullable Role role = task.role();
        final CanStartRequest.Builder request =
                CanStartRequest.builder().project(offer.project()).repository(repository);
        if (role != null) {
            request.projectServices(role.projectServices());
            switch (role.workspace()) {
                case READ_ONLY -> request.readOnly(true);
                case ALL_REPOSITORIES -> request.allRepositories(true);
                case NONE -> request.noGate(true);
                default -> {}
            }
        }
        // A task that stands keeps its values, and its start names none.
        if (offer.rerun() == null && !task.parameters().isEmpty()) {
            final Map<String, ParameterValue> values = new LinkedHashMap<>();
            task.parameters()
                    .forEach(
                            (key, value) ->
                                    values.put(
                                            key,
                                            new ParameterValue(value, StartsOverCalls.ORIGIN)));
            request.parameters(values);
        }
        return request.build();
    }
}
