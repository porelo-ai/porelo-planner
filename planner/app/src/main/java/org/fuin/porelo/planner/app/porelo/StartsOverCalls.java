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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.fuin.porelo.contracts.daemon.common.ParameterValue;
import org.fuin.porelo.contracts.daemon.common.StartsHold;
import org.fuin.porelo.contracts.daemon.common.VaultLocked;
import org.fuin.porelo.contracts.daemon.taskcontrol.CallerKeyUsed;
import org.fuin.porelo.contracts.daemon.taskcontrol.Mode;
import org.fuin.porelo.contracts.daemon.taskcontrol.NoCertifiedKey;
import org.fuin.porelo.contracts.daemon.taskcontrol.NotReleased;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.RunningStart;
import org.fuin.porelo.contracts.daemon.taskcontrol.RunningStartState;
import org.fuin.porelo.contracts.daemon.taskcontrol.SignInNeeded;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartStep;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartsHeld;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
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
    static final String ORIGIN = "planner";

    /** The reason of a start whose conversation is out of reach for now, which passes by itself. */
    private static final String CHAT_TAKEN_OUT = "conversation_being_taken_out";

    /** The reason of a start for which too little of the person's memory is free now. */
    private static final String MEMORY_SHORT = "memory_short";

    /** The line that ends Porelo's words for a start that made nothing. */
    private static final String NOTHING_CREATED = "porelo: nothing was created";

    /** The reason of a start whose agent has no sign-in for the provider of its model. */
    private static final String SIGN_IN_NEEDED = "sign_in_needed";

    /** The reason of a start somebody stopped before its task was up. */
    private static final String STOPPED = "start_stopped";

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

    /** What Porelo calls each project's repositories, by the project's name. */
    private final Function<String, RepositoryKeys> repositories;

    private final Duration pause;

    private final UsedKeys usedKeys;

    /**
     * The starts whose answer broke off, by project and caller's key, and whether Porelo is known
     * to have taken them.
     */
    private final Map<List<String>, Boolean> brokenOff = new ConcurrentHashMap<>();

    /** Which agents take no model, asked before each start. */
    private final PoreloAgents agents;

    /**
     * Starts over porelod's socket with no task records, so what a used key stands for stays open,
     * and with repositories Porelo calls as the planner does.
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
                },
                project -> RepositoryKeys.SAME);
    }

    /**
     * Starts over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param runs finds the run of an offer in Porelo's records
     * @param pause how long to wait between two looks for the run of a task that stands
     * @param records the task records, which say whether a used key's task ran
     * @param repositories what Porelo calls each project's repositories, by the project's name
     */
    public StartsOverCalls(
            final PoreloCalls calls,
            final TaskLookup runs,
            final Duration pause,
            final TaskRecords records,
            final Function<String, RepositoryKeys> repositories) {
        this.usedKeys = new UsedKeys(calls, records, Clock.systemUTC());
        this.calls = calls;
        this.runs = runs;
        this.pause = pause;
        this.repositories = repositories;
        this.agents = new PoreloAgents(calls);
    }

    @Override
    public Outcome start(final Offer offer) {
        final Mode mode = Mode.of(offer.order().mode());
        if (mode == null) {
            return new Outcome.Refused(
                    new Refusal.Other(
                            "InvalidMode",
                            List.of(new Parameter("parameter", "mode")),
                            "The run mode is none of SHELL, AGENT or UNATTENDED"));
        }
        final @Nullable String name = repository(offer.order());
        @Nullable String repository = null;
        if (name != null) {
            try {
                repository = repositories.apply(offer.project()).key(name);
            } catch (final StoreException unread) {
                // Nothing was sent, and the next pass finds that no task has the key.
                LOG.warn(
                        "A start in project {} waits, as its repositories cannot be read: {}",
                        LogText.of(offer.project()),
                        LogText.of(String.valueOf(unread.getMessage())));
                return new Outcome.NoAnswer();
            }
            if (repository == null) {
                return new Outcome.Refused(
                        new Refusal.Other(
                                "UnknownRepository",
                                List.of(new Parameter("repository", name)),
                                "The project's project.yml names no repository "
                                        + name
                                        + ", so no task was started there."));
            }
        }
        final Set<String> noModel = agents.takingNoModel();
        final boolean takesModel = noModel == null || !noModel.contains(offer.order().agent());
        if (!takesModel && offer.rerun() == null && !offer.order().model().isBlank()) {
            // Porelo refuses any model for an agent whose definition declares no model flag.
            LOG.info(
                    "Agent {} takes no model, so its start names none",
                    LogText.of(offer.order().agent()));
        }
        final Outcome before = brokenOff(offer);
        if (before != null) {
            return before;
        }
        final StartRequest request = request(offer, repository, mode, takesModel);
        return offer.rerun() == null
                ? read(offer, request, new Run())
                : again(offer, request, new Run());
    }

    @Override
    public UsedKey usedKey(
            final String project, final String key, final Refusal.CallerKeyUsed used) {
        return usedKeys.settled(project, key, used);
    }

    /**
     * What became of the offer's last Start where its answer broke off; null where it is sent, for
     * the first time or again. A stop may break the answer off too, and a start the person stopped
     * is never sent again: Porelo lists one under way and one that failed, so one it took that is
     * on neither list nor among the tasks was stopped.
     */
    private @Nullable Outcome brokenOff(final Offer offer) {
        final List<String> key = key(offer);
        final Boolean taken = brokenOff.get(key);
        if (taken == null) {
            return null;
        }
        final List<RunningStart> starts;
        try {
            final List<RunningStart> listed = ListedTasks.list(calls, ListedTasks.LIMIT).starts();
            starts =
                    listed == null
                            ? List.of()
                            : listed.stream()
                                    .filter(each -> offer.project().equals(each.project()))
                                    .filter(each -> offer.callerKey().equals(each.callerKey()))
                                    .toList();
        } catch (final TaskRecords.Unanswered unread) {
            return new Outcome.NoAnswer();
        }
        if (starts.stream().anyMatch(each -> RunningStartState.STARTING.equals(each.state()))) {
            brokenOff.put(key, true);
            return new Outcome.NoAnswer();
        }
        final boolean stopped = starts.stream().anyMatch(each -> STOPPED.equals(each.reason()));
        if (stopped || starts.isEmpty() && taken) {
            // Read after the list: a start leaves it once its task is up.
            return switch (runs.byCallerKey(offer.project(), offer.callerKey())) {
                case TaskLookup.Found.Task found -> {
                    brokenOff.remove(key);
                    yield new Outcome.Started(found.container());
                }
                case TaskLookup.Found.NotReadable unread -> new Outcome.NoAnswer();
                case TaskLookup.Found.NotFound none -> {
                    brokenOff.remove(key);
                    LOG.info(
                            "The start {} in project {} was stopped and is not asked again",
                            LogText.of(offer.callerKey()),
                            LogText.of(offer.project()));
                    yield new Outcome.Refused(
                            new Refusal.Other(
                                    "StartFailed",
                                    List.of(new Parameter("reason", STOPPED)),
                                    "It was stopped while it was being started."));
                }
            };
        }
        brokenOff.remove(key);
        return null;
    }

    private static List<String> key(final Offer offer) {
        return List.of(offer.project(), offer.callerKey());
    }

    /** What is known of a run while its Start is read. */
    private static final class Run {
        /** Porelo said something of the start, so it took it. */
        final AtomicBoolean taken = new AtomicBoolean();

        /** Porelo said that the agent started; it may refuse the run after it. */
        final AtomicBoolean agentStarted = new AtomicBoolean();

        /** Nobody needs the rest of the replies. */
        final AtomicBoolean enough = new AtomicBoolean();
    }

    /**
     * Starts a task that stands. Porelo may refuse its run after it said that the agent started, so
     * the replies are read on beside the wait, until the records say that the offer's task runs.
     */
    private Outcome again(final Offer offer, final StartRequest request, final Run run) {
        final CompletableFuture<Outcome> answer = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("start-read")
                .start(
                        Traces.carrying(
                                () -> {
                                    try {
                                        answer.complete(read(offer, request, run));
                                    } catch (final Throwable failed) {
                                        answer.completeExceptionally(failed);
                                    }
                                }));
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
    private Outcome read(final Offer offer, final StartRequest request, final Run run) {
        final AtomicReference<String> container = new AtomicReference<>();
        final AtomicReference<Long> exitCode = new AtomicReference<>();
        final AtomicReference<String> reason = new AtomicReference<>();
        final AtomicReference<String> last = new AtomicReference<>();
        final AtomicReference<String> failed = new AtomicReference<>();
        try {
            calls.<StartAnswer>follow(
                    Operation.START,
                    (porelod, limits, more) ->
                            new TaskControlClient(porelod).start(request, limits, more),
                    reply -> {
                        run.taken.set(true);
                        if (reply.container() != null && !reply.container().isBlank()) {
                            container.set(reply.container());
                        }
                        if (reply.exitCode() != null) {
                            exitCode.set(reply.exitCode());
                        }
                        if (reply.reason() != null && !reply.reason().isBlank()) {
                            reason.set(LogText.of(reply.reason()));
                        }
                        final String said = said(reply);
                        // Its last line says only that nothing was made; the reason stands before.
                        if (said != null && !(NOTHING_CREATED.equals(said) && last.get() != null)) {
                            last.set(said);
                            // The failed step says why the start failed, whatever follows it.
                            if (reply.step() != null && "FAILED".equals(reply.step().state())) {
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
            return unanswered(offer, run, String.valueOf(unknown.getMessage()));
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
        if (exitCode.get() != null && exitCode.get() != 0) {
            final long code = exitCode.get();
            final String told = failed.get() != null ? failed.get() : last.get();
            final String said = told == null ? "Porelo gave no reason." : told;
            if (CHAT_TAKEN_OUT.equals(reason.get())) {
                return new Outcome.Refused(new Refusal.ConversationUnreachable(said));
            }
            if (MEMORY_SHORT.equals(reason.get())) {
                return new Outcome.Refused(new Refusal.MemoryShort(said));
            }
            // The reason names no agent, so only one the order names can be waited for.
            if (SIGN_IN_NEEDED.equals(reason.get()) && !offer.agent().isBlank()) {
                return new Outcome.Refused(new Refusal.SignInNeeded(offer.agent()));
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
        return unanswered(offer, run, "its answer ended without a task or a reason");
    }

    /** An answer that says neither a task nor a refusal, told in the log, since nobody else can. */
    private Outcome unanswered(final Offer offer, final Run run, final String why) {
        brokenOff.put(key(offer), run.taken.get());
        LOG.warn(
                "The start {} in project {} has no answer yet and is looked for: {}",
                LogText.of(offer.callerKey()),
                LogText.of(offer.project()),
                LogText.of(why));
        return new Outcome.NoAnswer();
    }

    /** The container of the step that says the agent started, or null for any other reply. */
    private static @Nullable String agentStarted(final StartAnswer reply) {
        final StartStep step = reply.step();
        return step != null
                        && "AGENT".equals(step.step())
                        && "STARTED".equals(step.state())
                        && step.container() != null
                        && !step.container().isBlank()
                ? step.container()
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
    private static @Nullable String said(final StartAnswer reply) {
        String words = null;
        final StartStep step = reply.step();
        if (step != null) {
            final String text = step.text() == null ? "" : step.text().strip();
            final String cause = step.cause() == null ? "" : step.cause().strip();
            words = cause.isEmpty() ? text : text.isEmpty() ? cause : text + ": " + cause;
        } else if (reply.line() != null) {
            words = reply.line().strip();
        }
        return words == null || words.isEmpty()
                ? null
                : org.fuin.porelo.planner.core.work.StartRefusal.words(words);
    }

    /**
     * The repository Start is asked for: none for the assistant, which works over every repository,
     * and none for a task that reads them all, whose repository is the one its run is ordered for.
     */
    static @Nullable String repository(final WorkOrder.Task task) {
        final Role role = task.role();
        return task.repository().isBlank()
                        || role != null && role.workspace() == Role.Workspace.ALL_REPOSITORIES
                ? null
                : task.repository();
    }

    private static StartRequest request(
            final Offer offer,
            final @Nullable String repository,
            final Mode mode,
            final boolean takesModel) {
        final WorkOrder.Task task = offer.order();
        final Role role = task.role();
        final StartRequest.Builder request =
                StartRequest.builder()
                        .task(offer.rerun())
                        .project(offer.project())
                        .repository(repository)
                        // A task whose role alone was chosen leaves the agent to Porelo.
                        .agent(task.agent().isBlank() ? null : task.agent())
                        .mode(mode)
                        .prompt(task.prompt())
                        .minutes((long) offer.runMinutes())
                        .callerKey(offer.callerKey())
                        .display(offer.display())
                        .certifiedAhead(offer.certifiedAhead())
                        .conversation(offer.conversation())
                        .steps(offer.more())
                        .result(task.result())
                        .goesOnIn(offer.goesOnIn())
                        .toolGrants(DaemonWords.grants(role))
                        .place(task.place() == null ? null : DaemonWords.place(task.place()));
        if (role != null) {
            request.rights(DaemonWords.rights(role.rights()))
                    .projectServices(role.projectServices());
            if (role.workspace() == Role.Workspace.READ_ONLY) {
                request.readOnly(true);
            }
            if (role.workspace() == Role.Workspace.ALL_REPOSITORIES) {
                // Read only by itself: Porelo refuses readOnly and a repository beside it.
                request.allRepositories(true);
            }
            if (role.workspace() == Role.Workspace.NONE) {
                request.noGate(true);
            }
        }
        // A task that stands keeps its model, effort, sub-agents, files, values and the work it
        // reads, and Porelo refuses others. Its rights are named still: changed in the rules, they
        // are
        // refused.
        if (offer.rerun() == null) {
            if (takesModel && !task.model().isBlank()) {
                request.model(task.model());
            }
            if (task.effort() != null && !task.effort().isBlank()) {
                request.effort(task.effort());
            }
            if (task.subAgents() != null) {
                // 0 is sent too: left out, the project file's number would hold.
                request.subagents(task.subAgents().longValue());
            }
            request.readLanded(task.readLanded());
            if (!task.given().isEmpty()) {
                final Map<String, String> given = new LinkedHashMap<>();
                task.given().forEach(file -> given.put(file.name(), file.text()));
                request.given(given);
            }
            if (!task.parameters().isEmpty()) {
                final Map<String, ParameterValue> values = new LinkedHashMap<>();
                task.parameters()
                        .forEach(
                                (name, each) -> values.put(name, new ParameterValue(each, ORIGIN)));
                request.parameters(values);
            }
        }
        return request.build();
    }

    private static Refusal refusal(final PoreloCalls.Refusal refused) {
        return switch (refused.answer()) {
            case CallerKeyUsed used ->
                    new Refusal.CallerKeyUsed(used.task(), instant(used.startedAt()), used.ended());
            case VaultLocked locked -> new Refusal.VaultLocked();
            // One that names no agent could never be waited for, so the person is asked.
            case SignInNeeded needed when !needed.agent().isBlank() ->
                    new Refusal.SignInNeeded(needed.agent());
            case StartsHeld held -> new Refusal.StartsHeld(holds(held.holds()));
            case NoCertifiedKey none -> new Refusal.NoCertifiedKey(none.project(), none.purpose());
            // The repository is absent where reading the whole project is what is not released.
            case NotReleased none ->
                    new Refusal.NotReleased(none.project(), none.purpose(), none.repository());
            default -> {
                final Map<String, Object> given = refused.parameters();
                final List<Parameter> named = new ArrayList<>();
                given.forEach((name, value) -> named.add(new Parameter(name, text(value))));
                // Empty where Porelo said nothing: the name stands beside it, and words made here
                // would pass for Porelo's own.
                yield new Refusal.Other(
                        refused.error(),
                        named,
                        given.get("detail") instanceof String detail && !detail.isBlank()
                                ? detail
                                : "");
            }
        };
    }

    private static List<StartsHolds.Hold> holds(final List<StartsHold> listed) {
        // A refusal for holds is never one for none: what cannot be read is named as such.
        return listed.isEmpty()
                ? List.of(new StartsHolds.Hold(StartsHolds.UNREADABLE, "", null, null))
                : listed.stream().map(StartsHoldsOverCalls::hold).toList();
    }

    private static String text(final @Nullable Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Instant instant(final String value) {
        try {
            return Instant.parse(value);
        } catch (final DateTimeParseException unread) {
            return Instant.EPOCH;
        }
    }
}
