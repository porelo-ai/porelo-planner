package org.fuin.porelo.planner.app.porelo;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.jspecify.annotations.Nullable;

/**
 * The tasks of a Porelo that keeps them: it answers {@code Start}, {@code List} and {@code Records}
 * as the wire has them. A start that names a task runs that task again and changes nothing it was
 * made with: one that asks for something else is refused with Porelo's reason and exit code, in an
 * ordinary reply that names the container, or by a named error. Its record keeps the key and the
 * time of its first start.
 *
 * <p>Unlike Porelo, which answers a start with a prompt when the agent's run has ended, it answers
 * when the run began.
 */
public final class StandingTasks {

    /** The members a start that brings a task back may leave out, or must name as they were. */
    private static final List<String> PARTS = List.of("rights", "projectServices", "readLanded");

    private static final List<String> KEPT =
            List.of("result", "model", "effort", "conversation", "repository");

    private static final List<String> KIND = List.of("readOnly", "allRepositories", "noGate");

    /** One task as it was made, and its last run. */
    private static final class Task {
        final String name;
        final Map<String, Object> made;
        final Instant startedAt = Instant.now();

        /** The address it works at, or null while it works at its own gate push. */
        @Nullable String pullRequest;

        @Nullable Instant endedAt;
        @Nullable String end;
        String answer = "";
        int runs;
        boolean up = true;
        boolean certificateEnded;
        final Map<String, String> landed = new LinkedHashMap<>();

        Task(final String name, final Map<String, Object> made) {
            this.name = name;
            this.made = Map.copyOf(made);
        }

        String container() {
            return "box-" + name;
        }

        Object project() {
            return Objects.requireNonNull(made.get("project"));
        }
    }

    private final String first;
    private final Supplier<@Nullable String> pullRequest;
    private final Map<String, Task> tasks = new LinkedHashMap<>();

    /**
     * Holds no task yet.
     *
     * @param first the name of the first task made; each later one gets a number behind it
     * @param pullRequest the address of the one open pull request of a task's branch, null for none
     */
    public StandingTasks(final String first, final Supplier<@Nullable String> pullRequest) {
        this.first = first;
        this.pullRequest = pullRequest;
    }

    /**
     * Answers a start.
     *
     * @param asked its arguments
     * @return the final reply
     * @throws PoreloCalls.Refusal where Porelo answers with a named error
     */
    public synchronized Map<String, Object> start(final Map<String, Object> asked) {
        final Object named = asked.get("task");
        if (named != null && asked.get("certifiedAhead") != null) {
            return reply("", 64, "wrong_use", "CREATE");
        }
        final boolean own =
                asked.get("place") instanceof Map<?, ?> place
                        && Boolean.TRUE.equals(place.get("ownPullRequest"));
        if (own && pullRequest.get() == null) {
            throw refusal("NoPullRequest", Map.of());
        }
        final Task standing = named == null ? null : tasks.get(named.toString());
        return standing == null ? made(asked, named) : again(standing, asked, own);
    }

    private Map<String, Object> made(final Map<String, Object> asked, final @Nullable Object name) {
        for (final Task each : tasks.values()) {
            if (each.project().equals(asked.get("project"))
                    && Objects.equals(each.made.get("callerKey"), asked.get("callerKey"))) {
                throw refusal(
                        "CallerKeyUsed",
                        Map.of(
                                "task", each.container(),
                                "startedAt", each.startedAt.toString(),
                                "ended", each.end != null));
            }
        }
        final Task task =
                new Task(
                        name != null
                                ? name.toString()
                                : tasks.isEmpty() ? first : first + "-" + (tasks.size() + 1),
                        asked);
        tasks.put(task.name, task);
        return reply(task.container(), 0, null, "CREATE");
    }

    private Map<String, Object> again(
            final Task task, final Map<String, Object> asked, final boolean own) {
        for (final String part : PARTS) {
            if (asked.get(part) != null && !asked.get(part).equals(task.made.get(part))) {
                throw refusal("RightsChanged", Map.of());
            }
        }
        if (asked.get("place") != null) {
            if (own && task.pullRequest == null) {
                task.pullRequest = pullRequest.get();
            } else if (own
                    ? !Objects.equals(task.pullRequest, pullRequest.get())
                    : task.pullRequest != null) {
                // It works at its pull request for good, and nowhere else.
                throw refusal("RightsChanged", Map.of());
            }
        }
        final boolean otherKind =
                KIND.stream()
                        .anyMatch(
                                kind ->
                                        Boolean.TRUE.equals(asked.get(kind))
                                                != Boolean.TRUE.equals(task.made.get(kind)));
        if (asked.get("parameters") != null
                || asked.get("given") != null
                || otherKind
                || KEPT.stream()
                        .anyMatch(
                                kept ->
                                        asked.get(kept) != null
                                                && !asked.get(kept).equals(task.made.get(kept)))) {
            return reply(task.container(), 64, "task_kept_as_made", null);
        }
        if (task.end == null) {
            return reply(task.container(), 65, "task_running", "RUNNING");
        }
        if (!task.up && task.certificateEnded) {
            return reply(task.container(), 65, "certification_refused", null);
        }
        final String action = task.up ? "RERUN" : "RESUME";
        task.up = true;
        if ("AGENT".equals(asked.get("mode")) && asked.get("prompt") != null) {
            // Only a new attended task takes a prompt as its first turn.
            return reply(
                    task.container(),
                    64,
                    "wrong_use",
                    action.equals("RERUN") ? "RUNNING" : "RESUME");
        }
        task.endedAt = null;
        task.end = null;
        return reply(task.container(), 0, null, action);
    }

    /**
     * The agent's run of a task ended done.
     *
     * @param name the task's name
     * @param answer the agent's answer
     */
    public synchronized void ends(final String name, final String answer) {
        final Task task = task(name);
        task.endedAt = Instant.now();
        task.end = "done";
        task.answer = answer;
        task.runs++;
    }

    /**
     * A task's work landed on a branch, which keeps the last commit alone.
     *
     * @param name the task's name
     * @param branch the branch
     * @param commit the commit
     */
    public synchronized void lands(final String name, final String branch, final String commit) {
        task(name).landed.put(branch, commit);
    }

    /**
     * A task whose run ended is stopped, and its certificate runs out.
     *
     * @param name the task's name
     */
    public synchronized void stopsAndItsCertificateEnds(final String name) {
        final Task task = task(name);
        task.up = false;
        task.certificateEnded = true;
    }

    /**
     * How many runs of a task ended or go on.
     *
     * @param name the task's name
     * @return the count
     */
    public synchronized int runs(final String name) {
        final Task task = task(name);
        return task.runs + (task.end == null ? 1 : 0);
    }

    /**
     * The rows of {@code List}, each under the key of its task's first start.
     *
     * @return the rows
     */
    public synchronized List<Map<String, Object>> rows() {
        final List<Map<String, Object>> rows = new ArrayList<>();
        for (final Task task : tasks.values()) {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", task.container());
            row.put("project", task.project());
            row.put("task", task.name);
            row.put("callerKey", task.made.get("callerKey"));
            row.put("running", task.up);
            rows.add(row);
        }
        return rows;
    }

    /**
     * Answers {@code Records}: each task that works or ended since the instant asked.
     *
     * @param asked the project and the instant
     * @return the answer
     */
    public synchronized Map<String, Object> records(final Map<String, Object> asked) {
        final Instant since = Instant.parse(String.valueOf(asked.get("since")));
        return Map.of(
                "records",
                tasks.values().stream()
                        .filter(task -> task.project().equals(asked.get("project")))
                        .filter(task -> task.endedAt == null || !task.endedAt.isBefore(since))
                        .map(StandingTasks::record)
                        .toList());
    }

    private static Map<String, Object> record(final Task task) {
        final Map<String, Object> record = new LinkedHashMap<>();
        record.put("task", task.container());
        record.put("name", task.name);
        record.put("project", task.project());
        record.put("repository", task.made.get("repository"));
        record.put("agent", task.made.get("agent"));
        record.put("model", task.made.get("model"));
        record.put("modelFrom", "start");
        record.put("effort", task.made.get("effort"));
        record.put("callerKey", task.made.get("callerKey"));
        record.put("startedAt", task.startedAt.toString());
        record.put("endedAt", task.endedAt == null ? null : task.endedAt.toString());
        record.put("end", task.end);
        record.put("runs", task.runs);
        final Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("requests", 0);
        for (final String kind :
                List.of("input", "cacheRead", "cacheWrite", "output", "reasoning")) {
            totals.put(kind, Map.of("missing", 0));
        }
        record.put("totals", totals);
        record.put("toolCallsAsked", "ASKED");
        record.put("toolCalls", List.of());
        record.put("workspace", "own");
        PARTS.forEach(part -> record.put(part, task.made.get(part)));
        record.put(
                "place",
                task.pullRequest == null
                        ? Map.of("gatePush", Map.of("name", task.name))
                        : Map.of("pullRequest", task.pullRequest));
        if (task.endedAt != null) {
            record.put(
                    "agentEnded",
                    Map.of(
                            "at",
                            task.endedAt.toString(),
                            "finished",
                            true,
                            "unpushed",
                            0,
                            "answer",
                            task.answer,
                            "error",
                            ""));
        }
        record.put(
                "landed",
                task.landed.entrySet().stream()
                        .map(
                                each ->
                                        Map.of(
                                                "branch",
                                                each.getKey(),
                                                "ref",
                                                "refs/porelo/landed/"
                                                        + task.name
                                                        + "/"
                                                        + each.getKey(),
                                                "remote",
                                                "origin/landed/" + task.name + "/" + each.getKey(),
                                                "commit",
                                                each.getValue()))
                        .toList());
        return record;
    }

    private Task task(final String name) {
        return Objects.requireNonNull(tasks.get(name), "no task " + name);
    }

    private static Map<String, Object> reply(
            final String container,
            final int exitCode,
            final @Nullable String reason,
            final @Nullable String action) {
        final Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("container", container);
        reply.put("exitCode", exitCode);
        if (reason != null) {
            reply.put("reason", reason);
        }
        if (action != null) {
            reply.put("action", action);
        }
        return reply;
    }

    private static PoreloCalls.Refusal refusal(
            final String error, final Map<String, Object> parameters) {
        return new PoreloCalls.Refusal(
                "Start", error, parameters, new IllegalStateException("echo marker"));
    }
}
