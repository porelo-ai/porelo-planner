package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.contracts.daemon.messaging.MessagingClient;
import org.fuin.porelo.contracts.daemon.messaging.TellRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.ListAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.Mode;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.ResultAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.ResultRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.RunningStart;
import org.fuin.porelo.contracts.daemon.taskcontrol.RunningStartState;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.StopAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.StopRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.app.PlanListService;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskNames;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/**
 * An analysis's agents as Porelo tasks of one project, over porelod's socket in the person's own
 * account: each started attended with its prompt as its first turn, in the analysis's chat, drawing
 * a key of the analysis's own stock; its newest result taken while it runs; the person's words put
 * into its inbox; its usage summed from Porelo's task records; stopped by its name. A failed start
 * removes nothing, since removing the last task of a chat retires the chat's name.
 */
public final class AnalysisTasks implements AgentTasks {

    /** How long a start may take, before the factor {@code services}: an image may be pulled. */
    public static final Duration START = Duration.ofMinutes(10);

    /** How long any other call may take, before the factor {@code services}. */
    public static final Duration CALL = Duration.ofSeconds(60);

    /** The outcomes of a Stop after which the task runs no more. */
    private static final Set<String> OVER = Set.of("STOPPED", "NOT_A_TASK", "NOTHING_TO_STOP");

    /** The activities Porelo lists for an agent that rests: seen at its prompt, or said by it. */
    private static final Set<String> RESTING = Set.of("AT_REST", "DONE");

    /** The activity Porelo lists for a task whose agent ended. */
    private static final String ENDED = "ENDED";

    private final PoreloCalls calls;
    private final ToolSupport support;
    private final String project;
    private final String machine;
    private final Function<String, @Nullable Role> roles;
    private final Supplier<Set<String>> takingNoModel;
    private final PlanListService.Records records;

    private final Supplier<RepositoryKeys> repositories;
    private final UnaryOperator<String> numbers;

    /**
     * Runs the tasks of one project.
     *
     * @param calls the calls to porelod
     * @param project the project's name, as Porelo names it too
     * @param machine this machine's name, which a task's console is opened on
     * @param roles the role an agent's role name stands for, or null for none
     * @param takingNoModel the agent programs that take no model
     * @param records Porelo's task records, which the usage is summed from
     * @param repositories what Porelo calls the project's repositories
     * @param numbers the number of a story as its tracker writes it, by its id
     */
    public AnalysisTasks(
            final PoreloCalls calls,
            final String project,
            final String machine,
            final Function<String, @Nullable Role> roles,
            final Supplier<Set<String>> takingNoModel,
            final PlanListService.Records records,
            final Supplier<RepositoryKeys> repositories,
            final UnaryOperator<String> numbers) {
        this.calls = calls;
        this.support = new ToolSupport(calls);
        this.project = project;
        this.machine = machine;
        this.roles = roles;
        this.takingNoModel = takingNoModel;
        this.records = records;
        this.repositories = repositories;
        this.numbers = numbers;
    }

    @Override
    public Task start(final Start start) {
        // Looked up once: the rules may change before the start is sent.
        final Role named = role(start.agent());
        final @Nullable String lacking = named.tools().isEmpty() ? null : support.lacking();
        if (lacking != null) {
            throw new TaskRecords.Unanswered(
                    String.valueOf(WorkRefusal.toolsNotJudged(named.name(), lacking).getMessage()));
        }
        final String callerKey = start.key();
        final StartAnswer answer;
        final StartRequest request = request(start, named, callerKey);
        try {
            answer =
                    calls.call(
                            Operation.START,
                            START,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod).start(request, limits));
        } catch (final PoreloCalls.Refusal refused) {
            throw new AnalysisStartRefused(refusal(refused), refused);
        } catch (final TaskRecords.Unanswered lost) {
            // The reply was lost: the task stands where the list names its key.
            final ListedTasks.@Nullable Row row = ListedTasks.read(calls, project).byKey(callerKey);
            if (row == null) {
                throw lost;
            }
            return new Task(machine, project, row.name());
        }
        final @Nullable String container = answer.container();
        if (container == null || container.isBlank()) {
            if (answer.exitCode() == null) {
                throw new TaskRecords.Unanswered(
                        "Porelo's Start of the agent "
                                + start.agent().name()
                                + " did not say what became of it.");
            }
            throw new AnalysisStartRefused(failed(answer));
        }
        return new Task(machine, project, container);
    }

    @Override
    public Became became(final String key, final Instant since) {
        final ListAnswer listed = ListedTasks.list(calls, ListedTasks.LIMIT);
        final List<RunningStart> starts = listed.starts();
        if (starts != null
                && starts.stream()
                        .filter(start -> project.equals(start.project()))
                        .filter(start -> key.equals(start.callerKey()))
                        .anyMatch(start -> RunningStartState.STARTING.equals(start.state()))) {
            return new Became.UnderWay();
        }
        final org.fuin.porelo.contracts.daemon.taskcontrol.@Nullable Task row =
                listed.tasks().stream()
                        .filter(task -> project.equals(task.project()))
                        .filter(task -> key.equals(task.callerKey()))
                        .findFirst()
                        .orElse(null);
        if (row != null && row.running()) {
            return new Became.Ran(new Task(machine, project, row.name()));
        }
        // A container stays listed also where its agent never ran; only a run leaves a record, and
        // a task counted without one would leave the usage unread for good.
        return records.since(project, since.minus(Duration.ofMinutes(1))).stream()
                .filter(record -> key.equals(record.callerKey()))
                .findFirst()
                .<Became>map(record -> new Became.Ran(new Task(machine, project, record.task())))
                .orElseGet(Became.None::new);
    }

    private static StartRefusal refusal(final PoreloCalls.Refusal refused) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        refused.parameters()
                .forEach(
                        (name, value) ->
                                parameters.put(name, value == null ? "" : value.toString()));
        return StartRefusal.clipped(
                refused.error(), parameters, parameters.getOrDefault("detail", ""));
    }

    /** A Start that ended without a task, as the planner names it for every other start. */
    private static StartRefusal failed(final StartAnswer answer) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("exitCode", String.valueOf(answer.exitCode()));
        if (answer.reason() != null) {
            parameters.put("reason", answer.reason());
        }
        final List<String> output = answer.output();
        return StartRefusal.clipped(
                "StartFailed", parameters, output == null ? "" : String.join("\n", output).strip());
    }

    private Role role(final Agent agent) {
        final @Nullable Role role = roles.apply(agent.role());
        if (role == null) {
            throw new IllegalStateException(
                    "The agent "
                            + agent.name()
                            + " names the role "
                            + agent.role()
                            + ", which the"
                            + " work rules do not define.");
        }
        return role;
    }

    /** What Start is called with for one agent. */
    StartRequest request(final Start start, final Role role, final String callerKey) {
        final Agent agent = start.agent();
        final StartRequest.Builder request =
                StartRequest.builder()
                        .project(project)
                        .agent(agent.agent())
                        .mode(Mode.AGENT)
                        // The attended session starts at once, detached, with the prompt as its
                        // first turn: an agent's task otherwise runs nothing until someone
                        // attaches.
                        .openSession(true)
                        .prompt(start.prompt())
                        .callerKey(callerKey)
                        .certifiedAhead(StockPurposes.analysis(start.analysis()))
                        // Nothing of the agent's work outlives the time the person released.
                        .certificateMeantToEnd(true)
                        .conversation(start.chat())
                        .result(start.result())
                        .given(Map.copyOf(start.given()));
        if (!takingNoModel.get().contains(agent.agent()) && !agent.model().isBlank()) {
            request.model(agent.model());
        }
        final @Nullable String effort = agent.effort();
        if (effort != null && !effort.isBlank()) {
            request.effort(effort);
        }
        // A lane of one repository reads that one; any other agent reads them all, which Porelo
        // takes as read only by itself and refuses readOnly beside.
        final List<String> stories = start.stories().stream().map(numbers).toList();
        if (!agent.wholeProject() && agent.repositories().size() == 1) {
            final String name = agent.repositories().getFirst();
            final @Nullable String repository = repositories.get().key(name);
            if (repository == null) {
                throw new TaskRecords.Unanswered(
                        "The project's project.yml names no repository "
                                + name
                                + ", so the agent "
                                + agent.name()
                                + " was not started there.");
            }
            request.repository(repository)
                    .readOnly(true)
                    .display(TaskNames.analysis(stories, repository));
        } else {
            request.allRepositories(true).display(TaskNames.analysis(stories, null));
        }
        return request.rights(DaemonWords.rights(role.rights()))
                .projectServices(role.projectServices())
                .toolGrants(DaemonWords.grants(role))
                .build();
    }

    @Override
    public Newest newest(final Task task) {
        final ResultAnswer answer =
                calls.call(
                        Operation.RESULT,
                        CALL,
                        (porelod, limits) ->
                                new TaskControlClient(porelod)
                                        .result(new ResultRequest(task.name(), true), limits));
        return new Newest(
                "handed".equals(answer.state()) ? answer.content() : null,
                answer.takenAt(),
                answer.found());
    }

    @Override
    public Doing doing(final Collection<Task> tasks) {
        if (tasks.isEmpty()) {
            return new Doing(Set.of(), Set.of());
        }
        // The agent's session can end while its container stays up.
        final Set<String> run = new HashSet<>();
        final Set<String> rest = new HashSet<>();
        ListedTasks.list(calls, ListedTasks.LIMIT).tasks().stream()
                .filter(listed -> project.equals(listed.project()))
                .filter(listed -> listed.running() && !ENDED.equals(listed.activity()))
                .forEach(
                        listed -> {
                            run.add(listed.name());
                            if (RESTING.contains(listed.activity())) {
                                rest.add(listed.name());
                            }
                        });
        final Set<Task> ended = new HashSet<>(tasks);
        ended.removeIf(task -> run.contains(task.name()));
        final Set<Task> resting = new HashSet<>(tasks);
        resting.removeIf(task -> !rest.contains(task.name()));
        return new Doing(ended, resting);
    }

    @Override
    public void tell(final Task task, final String words) {
        calls.call(
                org.fuin.porelo.contracts.daemon.messaging.Operation.TELL,
                CALL,
                (porelod, limits) ->
                        new MessagingClient(porelod)
                                .tell(new TellRequest(task.name(), words), limits));
    }

    @Override
    public @Nullable Long usage(final List<Task> tasks, final Instant since) {
        if (tasks.isEmpty()) {
            return 0L;
        }
        final List<TaskRecord> read;
        try {
            // A task starts after the analysis's first start; the minute covers a clock read twice.
            read = records.since(project, since.minus(Duration.ofMinutes(1)));
        } catch (final TaskRecords.Unanswered unanswered) {
            return null;
        }
        final Set<String> wanted = new HashSet<>();
        tasks.forEach(task -> wanted.add(task.name()));
        final List<TaskRecord> found =
                read.stream().filter(record -> wanted.contains(record.task())).toList();
        found.forEach(record -> wanted.remove(record.task()));
        return wanted.isEmpty()
                ? TaskTokens.sum(found.stream().map(TaskRecord::tokens).toList())
                : null;
    }

    @Override
    public void stop(final Task task) {
        final StopAnswer answer =
                calls.call(
                        Operation.STOP,
                        CALL,
                        (porelod, limits) ->
                                new TaskControlClient(porelod)
                                        .stop(new StopRequest(task.name()), limits));
        if (!OVER.contains(answer.outcome())) {
            throw new TaskRecords.Unanswered(
                    "Porelo did not stop the task " + task.name() + ": " + answer.outcome() + ".");
        }
    }
}
