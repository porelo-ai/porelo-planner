package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AgentTasks;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.app.PlanListService;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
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

    private final PoreloCalls calls;
    private final String project;
    private final String machine;
    private final Function<String, @Nullable Role> roles;
    private final Supplier<Set<String>> takingNoModel;
    private final PlanListService.Records records;

    /**
     * Runs the tasks of one project.
     *
     * @param calls the calls to porelod
     * @param project the project's name, as Porelo names it too
     * @param machine this machine's name, which a task's console is opened on
     * @param roles the role an agent's role name stands for, or null for none
     * @param takingNoModel the agent programs that take no model
     * @param records Porelo's task records, which the usage is summed from
     */
    public AnalysisTasks(
            final PoreloCalls calls,
            final String project,
            final String machine,
            final Function<String, @Nullable Role> roles,
            final Supplier<Set<String>> takingNoModel,
            final PlanListService.Records records) {
        this.calls = calls;
        this.project = project;
        this.machine = machine;
        this.roles = roles;
        this.takingNoModel = takingNoModel;
        this.records = records;
    }

    @Override
    public Task start(final Start start) {
        final String callerKey = "planner/analysis/" + start.analysis() + "/" + UUID.randomUUID();
        final Map<String, Object> answer;
        try {
            answer = calls.call("Start", parameters(start, callerKey), START);
        } catch (final PoreloCalls.Refusal refused) {
            throw refused;
        } catch (final TaskRecords.Unanswered lost) {
            // The reply was lost: the task stands where the list names its key.
            final ListedTasks.@Nullable Row row = ListedTasks.read(calls, project).byKey(callerKey);
            if (row == null) {
                throw lost;
            }
            return new Task(machine, project, row.name());
        }
        if (!(answer.get("container") instanceof String container) || container.isBlank()) {
            throw new TaskRecords.Unanswered(
                    "Porelo's Start of the agent "
                            + start.agent().name()
                            + " ended without a task"
                            + (answer.get("exitCode") == null
                                    ? ""
                                    : " (exit code " + answer.get("exitCode") + ")")
                            + (answer.get("reason") instanceof String reason ? ": " + reason : ".")
                            + said(answer.get("output")));
        }
        return new Task(machine, project, container);
    }

    /**
     * The lines Porelo said before its Start ended without a task, its refusal among them, as a
     * refusal keeps Porelo's words; nothing where it said none.
     *
     * @param output the reply's {@code output}: its lines, or one line
     * @return the words after the sentence, or nothing
     */
    private static String said(final @Nullable Object output) {
        final List<String> lines = new java.util.ArrayList<>();
        if (output instanceof String line) {
            lines.add(line);
        } else if (output instanceof List<?> each) {
            each.forEach(line -> lines.add(String.valueOf(line)));
        }
        final String words = String.join("\n", lines).strip();
        return words.isEmpty()
                ? ""
                : "\n" + org.fuin.porelo.planner.core.work.StartRefusal.words(words);
    }

    /** What Start is called with for one agent. */
    Map<String, Object> parameters(final Start start, final String callerKey) {
        final Agent agent = start.agent();
        final Map<String, Object> p = new LinkedHashMap<>();
        p.put("project", project);
        p.put("agent", agent.agent());
        if (!takingNoModel.get().contains(agent.agent()) && !agent.model().isBlank()) {
            p.put("model", agent.model());
        }
        p.put("mode", "AGENT");
        // The attended session starts at once, detached, with the prompt as its first turn: an
        // agent's task otherwise runs nothing until someone attaches.
        p.put("openSession", true);
        p.put("prompt", start.prompt());
        p.put("callerKey", callerKey);
        p.put("certifiedAhead", StockPurposes.analysis(start.analysis()));
        p.put("conversation", start.chat());
        p.put("result", start.result());
        p.put("given", Map.copyOf(start.given()));
        // A lane of one repository reads that one; any other agent reads them all, which Porelo
        // takes as read only by itself and refuses readOnly beside.
        if (!agent.wholeProject() && agent.repositories().size() == 1) {
            p.put("repository", agent.repositories().getFirst());
            p.put("readOnly", true);
        } else {
            p.put("allRepositories", true);
        }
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
        p.put("rights", role.rights().stream().map(Role.Right::word).toList());
        p.put("projectServices", role.projectServices());
        return p;
    }

    @Override
    public Newest newest(final Task task) {
        final Map<String, Object> answer =
                calls.call("Result", Map.of("task", task.name(), "now", true), CALL);
        final @Nullable String content =
                "handed".equals(answer.get("state")) && answer.get("content") instanceof String text
                        ? text
                        : null;
        return new Newest(
                content,
                answer.get("takenAt") instanceof String at ? at : null,
                answer.get("found") instanceof String found ? found : null);
    }

    @Override
    public void tell(final Task task, final String words) {
        calls.call("Tell", Map.of("task", task.name(), "text", words), CALL);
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
        final Map<String, Long> found = new LinkedHashMap<>();
        for (final TaskRecord record : read) {
            if (wanted.contains(record.task())) {
                final @Nullable Long tokens = record.tokens();
                if (tokens == null) {
                    return null;
                }
                found.merge(record.task(), tokens, Long::sum);
            }
        }
        if (!found.keySet().containsAll(wanted)) {
            return null;
        }
        long sum = 0;
        for (final long tokens : found.values()) {
            sum += tokens;
        }
        return sum;
    }

    @Override
    public void stop(final Task task) {
        calls.call("Stop", Map.of("task", task.name()), CALL);
    }
}
