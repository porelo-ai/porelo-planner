package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Porelo's Start, called once as a stream with its steps and answered as the planner's rules know
 * it. The task's name is the container of the step that says its agent started, else the final
 * reply's.
 */
public final class StartsOverCalls implements PoreloStarts {

    private static final Logger LOG = LoggerFactory.getLogger(StartsOverCalls.class);

    /** The origin Porelo records for a parameter the planner gave. */
    private static final String ORIGIN = "planner";

    /** The reason of a start whose conversation is out of reach for now, which passes by itself. */
    private static final String CHAT_TAKEN_OUT = "conversation_being_taken_out";

    /** The reasons of a start that only the locked Porelo-Vault keeps back. */
    private static final Set<String> NEED_VAULT = Set.of("vault_needed", "vault_locked");

    /**
     * The reasons that pass by themselves for a task that stands: its run goes on, as one of a
     * start whose answer was lost does, or its last one ended just now. It is looked for and
     * started again later.
     */
    private static final Set<String> PASSING = Set.of("task_running", "last_run_just_ended");

    /** The reason of a start kept back while starts are held. */
    private static final String HELD = "starts_held";

    /** How often the records are asked whether a task that stands runs again, before the factor. */
    public static final Duration PAUSE = Duration.ofSeconds(1);

    private final PoreloCalls calls;

    private final TaskLookup runs;

    private final Duration pause;

    private final UsedKeys usedKeys;

    /** Which agents take no model, asked before each start. */
    private final PoreloAgents agents;

    /**
     * Starts over porelod's socket with no task records, so what a used key stands for stays open.
     *
     * @param calls the calls to porelod
     * @param runs finds the run of an offer in Porelo's records
     * @param pause how long to wait between two looks for the run of a task that stands
     */
    StartsOverCalls(final PoreloCalls calls, final TaskLookup runs, final Duration pause) {
        this(
                calls,
                runs,
                pause,
                (project, since) -> {
                    throw new TaskRecords.Unanswered("no task records");
                });
    }

    /**
     * Starts over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param runs finds the run of an offer in Porelo's records
     * @param pause how long to wait between two looks for the run of a task that stands
     * @param records the task records, which say whether a used key's task ran
     */
    public StartsOverCalls(
            final PoreloCalls calls,
            final TaskLookup runs,
            final Duration pause,
            final TaskRecords records) {
        this.usedKeys = new UsedKeys(calls, records, Clock.systemUTC());
        this.calls = calls;
        this.runs = runs;
        this.pause = pause;
        this.agents = new PoreloAgents(calls);
    }

    /** The run modes Porelo's Start takes. */
    private static final Set<String> MODES = Set.of("SHELL", "AGENT", "UNATTENDED");

    @Override
    public Outcome start(final Offer offer) {
        if (!MODES.contains(offer.order().mode())) {
            return new Outcome.Refused(
                    new Refusal.Other(
                            "InvalidMode",
                            List.of(new Parameter("parameter", "mode")),
                            "The run mode is none of SHELL, AGENT or UNATTENDED"));
        }
        final Map<String, Object> parameters = parameters(offer);
        final Set<String> noModel = agents.takingNoModel();
        if (noModel != null
                && noModel.contains(offer.order().agent())
                && parameters.remove("model") != null) {
            // Porelo refuses any model for an agent whose definition declares no model flag.
            LOG.info(
                    "Agent {} takes no model, so its start names none",
                    LogText.of(offer.order().agent()));
        }
        return offer.rerun() == null
                ? read(offer, parameters, new Run())
                : again(offer, parameters, new Run());
    }

    @Override
    public UsedKey usedKey(
            final String project, final String key, final Refusal.CallerKeyUsed used) {
        return usedKeys.settled(project, key, used);
    }

    /** What is known of a run while its Start is read. */
    private static final class Run {
        /** Porelo said that the agent started; it may refuse the run after it. */
        final AtomicBoolean agentStarted = new AtomicBoolean();

        /** Nobody needs the rest of the replies. */
        final AtomicBoolean enough = new AtomicBoolean();
    }

    /**
     * Starts a task that stands. Porelo may refuse its run after it said that the agent started, so
     * the replies are read on beside the wait, until the records say that the offer's task runs.
     */
    private Outcome again(final Offer offer, final Map<String, Object> parameters, final Run run) {
        final CompletableFuture<Outcome> answer = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("start-read")
                .start(
                        () -> {
                            try {
                                answer.complete(read(offer, parameters, run));
                            } catch (final Throwable failed) {
                                answer.completeExceptionally(failed);
                            }
                        });
        try {
            while (true) {
                try {
                    return answer.get(pause.toMillis(), TimeUnit.MILLISECONDS);
                } catch (final TimeoutException goesOn) {
                    if (run.agentStarted.get()
                            && runs.byCallerKey(offer.project(), offer.callerKey())
                                    instanceof TaskLookup.Found.Task found
                            && found.state() == TaskLookup.State.RUNNING) {
                        run.enough.set(true);
                        return new Outcome.Started(found.container());
                    }
                }
            }
        } catch (final ExecutionException failed) {
            throw failed.getCause() instanceof RuntimeException cause
                    ? cause
                    : new IllegalStateException(failed.getCause());
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            run.enough.set(true);
            return new Outcome.NoAnswer();
        }
    }

    /**
     * Sends a Start and reads its replies: for a new task until its agent started, since the run
     * goes on without its reader, else to the last one.
     */
    private Outcome read(final Offer offer, final Map<String, Object> parameters, final Run run) {
        final AtomicReference<String> container = new AtomicReference<>();
        final AtomicReference<Object> exitCode = new AtomicReference<>();
        final AtomicReference<String> reason = new AtomicReference<>();
        final AtomicReference<String> last = new AtomicReference<>();
        final AtomicReference<String> failed = new AtomicReference<>();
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
                        if (reply.get("reason") instanceof String word && !word.isBlank()) {
                            reason.set(LogText.of(word));
                        }
                        final String said = said(reply);
                        if (said != null) {
                            last.set(said);
                            // The failed step says why the start failed, whatever follows it.
                            if (reply.get("step") instanceof Map<?, ?> step
                                    && "FAILED".equals(step.get("state"))) {
                                failed.set(said);
                            }
                        }
                        final String began = agentStarted(reply);
                        if (began != null) {
                            run.agentStarted.set(true);
                            if (offer.rerun() == null) {
                                container.set(began);
                                return false;
                            }
                        }
                        return !run.enough.get();
                    });
        } catch (final PoreloCalls.Refusal refused) {
            return new Outcome.Refused(refusal(refused));
        } catch (final TaskRecords.Unanswered unknown) {
            // Whether the task started is found by its key.
            return new Outcome.NoAnswer();
        }
        // A refused start of a task that stands names its container beside the reason; an agent
        // that ran and failed names no reason.
        final boolean refusedAgain = offer.rerun() != null && reason.get() != null;
        if (refusedAgain && PASSING.contains(reason.get())) {
            return new Outcome.NoAnswer();
        }
        if (refusedAgain && HELD.equals(reason.get())) {
            return new Outcome.Refused(new Refusal.StartsHeld(List.of()));
        }
        if (container.get() != null && !refusedAgain) {
            return new Outcome.Started(container.get());
        }
        if (exitCode.get() instanceof Number code && code.intValue() != 0) {
            if (CHAT_TAKEN_OUT.equals(reason.get())) {
                final String said = failed.get() != null ? failed.get() : last.get();
                return new Outcome.Refused(
                        new Refusal.ConversationUnreachable(
                                said == null ? "Porelo gave no reason." : said));
            }
            if (reason.get() != null && NEED_VAULT.contains(reason.get())) {
                return new Outcome.Refused(new Refusal.VaultLocked());
            }
            final List<Parameter> named = new ArrayList<>();
            named.add(new Parameter("exitCode", String.valueOf(code)));
            if (reason.get() != null) {
                named.add(new Parameter("reason", reason.get()));
            }
            return new Outcome.Refused(
                    new Refusal.Other(
                            "StartFailed",
                            List.copyOf(named),
                            org.fuin.porelo.planner.core.work.StartRefusal.words(
                                    "Porelo's Start ended with exit code "
                                            + code
                                            + (reason.get() == null
                                                    ? ""
                                                    : " (" + reason.get() + ")")
                                            + " and made no task"
                                            + (words(failed.get(), last.get())))));
        }
        return new Outcome.NoAnswer();
    }

    /** The container of the step that says the agent started, or null for any other reply. */
    private static @Nullable String agentStarted(final Map<String, Object> reply) {
        return reply.get("step") instanceof Map<?, ?> step
                        && "AGENT".equals(step.get("step"))
                        && "STARTED".equals(step.get("state"))
                        && step.get("container") instanceof String name
                        && !name.isBlank()
                ? name
                : null;
    }

    /** The end of the refusal's sentence: the failed step's words, else the last said. */
    private static String words(final @Nullable String failed, final @Nullable String last) {
        final String said = failed != null ? failed : last;
        return said == null ? "." : ": " + said;
    }

    /**
     * What one reply said for a person: a step's text with its cause, or a line; whole, with its
     * line breaks, as a refusal keeps Porelo's words, so a warning never pushes the reason out.
     */
    private static @Nullable String said(final Map<String, Object> reply) {
        String words = null;
        if (reply.get("step") instanceof Map<?, ?> step) {
            final String text = step.get("text") instanceof String t ? t.strip() : "";
            final String cause = step.get("cause") instanceof String c ? c.strip() : "";
            words = cause.isEmpty() ? text : text.isEmpty() ? cause : text + ": " + cause;
        } else if (reply.get("line") instanceof String line) {
            words = line.strip();
        }
        return words == null || words.isEmpty()
                ? null
                : org.fuin.porelo.planner.core.work.StartRefusal.words(words);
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
        // A task that stands keeps its model, effort, files, values and the work it reads, and
        // Porelo refuses others. Its rights are named still: changed in the rules, they are
        // refused.
        final boolean made = offer.rerun() != null;
        if (!made && !task.model().isBlank()) {
            p.put("model", task.model());
        }
        if (!made && task.effort() != null && !task.effort().isBlank()) {
            p.put("effort", task.effort());
        }
        p.put("mode", task.mode());
        p.put("prompt", task.prompt());
        p.put("minutes", offer.runMinutes());
        p.put("callerKey", offer.callerKey());
        if (offer.certifiedAhead() != null) {
            p.put("certifiedAhead", offer.certifiedAhead());
        }
        if (offer.conversation() != null) {
            p.put("conversation", offer.conversation());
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
        if (!made) {
            p.put("readLanded", task.readLanded());
        }
        if (task.result() != null) {
            p.put("result", task.result());
        }
        if (!made && !task.given().isEmpty()) {
            final Map<String, Object> given = new LinkedHashMap<>();
            task.given().forEach(file -> given.put(file.name(), file.text()));
            p.put("given", given);
        }
        if (!made && !task.parameters().isEmpty()) {
            final Map<String, Object> values = new LinkedHashMap<>();
            task.parameters()
                    .forEach(
                            (name, each) ->
                                    values.put(name, Map.of("values", each, "origin", ORIGIN)));
            p.put("parameters", values);
        }
        if (offer.goesOnIn() != null) {
            p.put("goesOnIn", offer.goesOnIn());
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
            // Absent where reading the whole project is what is not released.
            case "NotReleased" ->
                    new Refusal.NotReleased(
                            text(given.get("project")),
                            text(given.get("purpose")),
                            given.get("repository") == null ? null : text(given.get("repository")));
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
                final StartsHolds.@Nullable Hold hold = StartsHoldsOverCalls.hold(one);
                if (hold != null) {
                    holds.add(hold);
                }
            }
        }
        // A refusal for holds is never one for none: what cannot be read is named as such.
        if (holds.isEmpty()) {
            holds.add(new StartsHolds.Hold(StartsHolds.UNREADABLE, "", null, null));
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
