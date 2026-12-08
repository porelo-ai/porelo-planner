package org.fuin.porelo.planner.app.porelo;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.store.Role;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's Start, called once as a stream with its steps and answered as the planner's rules know
 * it. The task's name is the final reply's container; no step's.
 */
public final class StartsOverCalls implements PoreloStarts {

    /** The origin Porelo records for a parameter the planner gave. */
    private static final String ORIGIN = "planner";

    private final PoreloCalls calls;

    /**
     * Starts over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public StartsOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Outcome start(final Offer offer) {
        final Map<String, Object> parameters = parameters(offer);
        final AtomicReference<String> container = new AtomicReference<>();
        final AtomicReference<Object> exitCode = new AtomicReference<>();
        try {
            calls.follow(
                    "Start",
                    parameters,
                    reply -> {
                        if (reply.get("container") instanceof String name && !name.isBlank()) {
                            container.set(name);
                        }
                        if (reply.get("exitCode") != null) {
                            exitCode.set(reply.get("exitCode"));
                        }
                        return true;
                    });
        } catch (final PoreloCalls.Refusal refused) {
            return new Outcome.Refused(refusal(refused));
        } catch (final TaskRecords.Unanswered unknown) {
            // Whether the task started is found by its key.
            return new Outcome.NoAnswer();
        }
        if (container.get() != null) {
            return new Outcome.Started(container.get());
        }
        if (exitCode.get() instanceof Number code && code.intValue() != 0) {
            return new Outcome.Refused(
                    new Refusal.Other(
                            "StartFailed",
                            List.of(new Parameter("exitCode", String.valueOf(code))),
                            "Porelo's Start ended with exit code " + code + " and made no task."));
        }
        return new Outcome.NoAnswer();
    }

    private static Map<String, Object> parameters(final Offer offer) {
        final WorkOrder.Task task = offer.order();
        final Role role = task.role();
        final Map<String, Object> p = new LinkedHashMap<>();
        if (offer.rerun() != null) {
            p.put("task", offer.rerun());
        }
        p.put("project", offer.project());
        // A discussion works over every repository and names none.
        if (!task.repository().isBlank()) {
            p.put("repository", task.repository());
        }
        p.put("agent", task.agent());
        if (!task.model().isBlank()) {
            p.put("model", task.model());
        }
        if (task.effort() != null && !task.effort().isBlank()) {
            p.put("effort", task.effort());
        }
        p.put("mode", task.mode());
        p.put("prompt", task.prompt());
        p.put("minutes", offer.runMinutes());
        p.put("callerKey", offer.callerKey());
        if (offer.certifiedAhead() != null) {
            p.put("certifiedAhead", offer.certifiedAhead());
        }
        p.put("steps", offer.more());
        if (role != null) {
            p.put("rights", role.rights().stream().map(Role.Right::word).toList());
            p.put("projectServices", role.projectServices());
            if (role.workspace() == Role.Workspace.READ_ONLY
                    || role.workspace() == Role.Workspace.ALL_REPOSITORIES) {
                p.put("readOnly", true);
            }
            if (role.workspace() == Role.Workspace.ALL_REPOSITORIES) {
                p.put("allRepositories", true);
            }
            if (role.workspace() == Role.Workspace.NONE) {
                p.put("noGate", true);
            }
        }
        p.put("readLanded", task.readLanded());
        if (task.result() != null) {
            p.put("result", task.result());
        }
        if (!task.given().isEmpty()) {
            final Map<String, Object> given = new LinkedHashMap<>();
            task.given().forEach(file -> given.put(file.name(), file.text()));
            p.put("given", given);
        }
        if (!task.parameters().isEmpty()) {
            final Map<String, Object> values = new LinkedHashMap<>();
            task.parameters()
                    .forEach(
                            (name, each) ->
                                    values.put(name, Map.of("values", each, "origin", ORIGIN)));
            p.put("parameters", values);
        }
        if (task.place() != null) {
            p.put("place", place(task.place()));
        }
        return p;
    }

    private static Map<String, Object> place(final RunPlace place) {
        final Map<String, Object> p = new LinkedHashMap<>();
        if (place.gatePush() != null) {
            final Map<String, Object> gate = new LinkedHashMap<>();
            if (place.gatePush().repository() != null) {
                gate.put("repository", place.gatePush().repository());
            }
            gate.put("name", place.gatePush().name());
            p.put("gatePush", gate);
        }
        if (place.pullRequest() != null) {
            p.put("pullRequest", place.pullRequest());
        }
        if (place.ownPullRequest() != null) {
            p.put("ownPullRequest", place.ownPullRequest());
        }
        return p;
    }

    private static Refusal refusal(final PoreloCalls.Refusal refused) {
        final Map<String, Object> given = refused.parameters();
        return switch (refused.error()) {
            case "CallerKeyUsed" ->
                    new Refusal.CallerKeyUsed(
                            text(given.get("task")),
                            instant(given.get("startedAt")),
                            Boolean.TRUE.equals(given.get("ended")));
            case "VaultLocked" -> new Refusal.VaultLocked();
            case "StartsHeld" -> new Refusal.StartsHeld(holds(given.get("holds")));
            case "NoCertifiedKey" ->
                    new Refusal.NoCertifiedKey(
                            text(given.get("project")), text(given.get("purpose")));
            default -> {
                final List<Parameter> named = new ArrayList<>();
                given.forEach((name, value) -> named.add(new Parameter(name, text(value))));
                yield new Refusal.Other(
                        refused.error(),
                        named,
                        given.get("detail") instanceof String detail && !detail.isBlank()
                                ? detail
                                : "Porelo refused the start: " + refused.error() + ".");
            }
        };
    }

    private static List<StartsHolds.Hold> holds(final @Nullable Object listed) {
        final List<StartsHolds.Hold> holds = new ArrayList<>();
        if (listed instanceof List<?> each) {
            for (final Object one : each) {
                if (one instanceof Map<?, ?> hold) {
                    holds.add(
                            new StartsHolds.Hold(
                                    text(hold.get("kind")),
                                    text(hold.get("id")),
                                    instant(hold.get("since")),
                                    hold.get("by") instanceof String by ? by : null));
                }
            }
        }
        return holds;
    }

    private static String text(final @Nullable Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Instant instant(final @Nullable Object value) {
        try {
            return Instant.parse(text(value));
        } catch (final DateTimeParseException unread) {
            return Instant.EPOCH;
        }
    }
}
