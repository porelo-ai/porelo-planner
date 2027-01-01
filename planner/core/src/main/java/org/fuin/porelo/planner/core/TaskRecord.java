package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.planner.core.work.Ended;
import org.jspecify.annotations.Nullable;

/**
 * What the velocity reads of Porelo's own record of one task: when it ran, how it ended, the issues
 * it was started for and the issue each of its calls was made for.
 *
 * @param task Porelo's id of the task, its container's name
 * @param name the task's own name, the one its branch and its readers' landed work carry; empty for
 *     a record written before Porelo kept it, whose task identity is gone
 * @param project the project the task belongs to
 * @param repository the repository it ran in, or null when it ran in none
 * @param issues the issues it was started for, each once, in Porelo's order; none when it was
 *     started for none
 * @param startedAt when it started
 * @param endedAt when it ended, or null while it runs
 * @param end how it ended, or null while it runs
 * @param calls its calls, in Porelo's order
 * @param workspace the kind of its last run's workspace as Porelo recorded it, or null when Porelo
 *     recorded none
 * @param place where its last run worked, or null when Porelo recorded none
 * @param held how many review items at that place are held back from its run, or null when Porelo
 *     recorded no count
 * @param callerKey the key its start was given by whoever started it, or null when it was given
 *     none; the planner's keys are its offers
 * @param closing what its end left to tell and where its work landed, or null when the record holds
 *     none
 * @param afterRestart what became of it after a restart of the host took it down, or null for a
 *     task no restart took
 * @param afterRestartWhy why it is waiting or cannot come back, in Porelo's words, or null
 * @param tokens the tokens it used, with how many of its requests went without a count, or null
 *     where they are not known
 * @param model the model it was started with, or null where its agent chose its own
 * @param runs which run of it the record stands at and what all its runs spent, or null where
 *     Porelo recorded no count of runs
 * @param protection the runtime its last run has and the protections it lacks, in Porelo's words
 */
public record TaskRecord(
        String task,
        String name,
        String project,
        @Nullable String repository,
        List<String> issues,
        Instant startedAt,
        @Nullable Instant endedAt,
        @Nullable End end,
        List<Call> calls,
        Role.@Nullable Workspace workspace,
        @Nullable RunPlace place,
        @Nullable Integer held,
        @Nullable String callerKey,
        @Nullable Closing closing,
        @Nullable AfterRestart afterRestart,
        @Nullable String afterRestartWhy,
        @Nullable TaskTokens tokens,
        @Nullable String model,
        @Nullable Runs runs,
        TaskProtection protection) {

    /**
     * How often a task ran, which one record sums.
     *
     * @param count the runs up to the one the record's end is of, 1 or more
     * @param newTokens the input without the cache, cache writes and output of all its runs, or
     *     null while a request went without its count
     */
    public record Runs(int count, @Nullable Long newTokens) {

        /** Refuses less than one run and fewer than no tokens. */
        public Runs {
            if (count < 1 || newTokens != null && newTokens < 0) {
                throw new IllegalArgumentException(
                        "A task ran once or more and spent no less than nothing");
            }
        }
    }

    /** What became of a task after a restart of the host took it down, as Porelo names it. */
    public enum AfterRestart {
        /** Interrupted, waiting for the person's Go on. */
        HELD,
        /** Go on was given and it waits for something Porelo names. */
        WAITING,
        /** Brought back by Go on; the same task goes on. */
        BACK,
        /** It cannot come back by itself; the person's own start is the way. */
        NOT_BACK,
        /** A task a person drove, which waits for the person to open it. */
        PERSON,
        /** A state a later Porelo names; the task is taken as interrupted, never as ended. */
        UNKNOWN;

        /**
         * The state Porelo's word names; a word this planner does not know is {@link #UNKNOWN}.
         *
         * @param word Porelo's afterRestart
         * @return the state
         */
        public static AfterRestart of(final String word) {
            for (final AfterRestart state : values()) {
                if (state != UNKNOWN && state.name().equals(word)) {
                    return state;
                }
            }
            return UNKNOWN;
        }
    }

    /**
     * A record whose tokens are not known.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     * @param workspace the kind of its last run's workspace, or null
     * @param place where its last run worked, or null
     * @param held its held items, or null
     * @param callerKey the key its start was given, or null
     * @param closing the end's detail and landings, or null
     * @param afterRestart what became of it after a restart, or null
     * @param afterRestartWhy why it is waiting or cannot come back, or null
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls,
            final Role.@Nullable Workspace workspace,
            final @Nullable RunPlace place,
            final @Nullable Integer held,
            final @Nullable String callerKey,
            final @Nullable Closing closing,
            final @Nullable AfterRestart afterRestart,
            final @Nullable String afterRestartWhy) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                null,
                null,
                null,
                TaskProtection.UNKNOWN);
    }

    /**
     * A record with no restart noted.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     * @param workspace the kind of its last run's workspace, or null
     * @param place where its last run worked, or null
     * @param held its held items, or null
     * @param callerKey the key its start was given, or null
     * @param closing the end's detail and landings, or null
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls,
            final Role.@Nullable Workspace workspace,
            final @Nullable RunPlace place,
            final @Nullable Integer held,
            final @Nullable String callerKey,
            final @Nullable Closing closing) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                null,
                null,
                null,
                null,
                null,
                TaskProtection.UNKNOWN);
    }

    /**
     * What a run's end left to tell and where its work landed, as Porelo keeps them in the record.
     *
     * @param detail the agent's end as Porelo records it, or null while the record holds none
     * @param landed where the task's work landed, empty while it waits at the gate
     */
    public record Closing(@Nullable Ended detail, List<NextStep.Landing> landed) {

        /** Keeps the landings. */
        public Closing {
            landed = List.copyOf(landed);
        }
    }

    /** The most characters of a caller's key, as Porelo keeps it. */
    public static final int MOST_CALLER_KEY = 200;

    /**
     * A record whose start was given no caller's key.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                null,
                null,
                null,
                null);
    }

    /**
     * A record with no closing.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     * @param workspace the kind of its last run's workspace, or null
     * @param place where its last run worked, or null
     * @param held its held items, or null
     * @param callerKey the key its start was given, or null
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls,
            final Role.@Nullable Workspace workspace,
            final @Nullable RunPlace place,
            final @Nullable Integer held,
            final @Nullable String callerKey) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                null);
    }

    /**
     * The same record with what its end left to tell.
     *
     * @param closing the end's detail and landings
     * @return the record carrying them
     */
    public TaskRecord withClosing(final Closing closing) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                tokens,
                model,
                runs,
                protection);
    }

    /**
     * The same record with what a restart of the host made of it.
     *
     * @param state what became of it, or null for none
     * @param why Porelo's words for a task that waits or cannot come back, or null
     * @return the record carrying them
     */
    public TaskRecord withRestart(final @Nullable AfterRestart state, final @Nullable String why) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                state,
                why,
                tokens,
                model,
                runs,
                protection);
    }

    /**
     * The same record with the tokens its task used.
     *
     * @param used the tokens, or null where they are not known
     * @return the record carrying them
     */
    public TaskRecord withTokens(final @Nullable TaskTokens used) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                used,
                model,
                runs,
                protection);
    }

    /**
     * The same record with the model its task was started with.
     *
     * @param startedWith the model, or null where its agent chose its own
     * @return the record carrying it
     */
    public TaskRecord withModel(final @Nullable String startedWith) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                tokens,
                startedWith,
                runs,
                protection);
    }

    /**
     * The same record with its runs counted.
     *
     * @param counted the count and what they spent, or null where Porelo recorded none
     * @return the record carrying them
     */
    public TaskRecord withRuns(final @Nullable Runs counted) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                tokens,
                model,
                counted,
                protection);
    }

    /**
     * The same record with what Porelo says of its task's protection.
     *
     * @param said the runtime and the protections it lacks
     * @return the record carrying them
     */
    public TaskRecord withProtection(final TaskProtection said) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                callerKey,
                closing,
                afterRestart,
                afterRestartWhy,
                tokens,
                model,
                runs,
                said);
    }

    /**
     * The same record under another start's key.
     *
     * @param key the key
     * @return the record carrying it
     */
    public TaskRecord withCallerKey(final String key) {
        return new TaskRecord(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                key,
                closing,
                afterRestart,
                afterRestartWhy,
                tokens,
                model,
                runs,
                protection);
    }

    /** How a task ended, as Porelo records it. */
    public enum End {
        /** The agent finished. */
        DONE,
        /** The run failed. */
        FAILED,
        /** Someone stopped it. */
        STOPPED,
        /** It was removed. */
        REMOVED
    }

    /**
     * Refuses a blank task, project or issue, an issue named twice, an end before the start and an
     * end time without how it ended or the other way round.
     */
    public TaskRecord {
        Objects.requireNonNull(startedAt, "startedAt");
        if (task.isBlank()) {
            throw new IllegalArgumentException("A task record names no task");
        }
        if (project.isBlank()) {
            throw new IllegalArgumentException("Task " + task + " names no project");
        }
        issues = List.copyOf(issues);
        if (issues.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Task " + task + " names a blank issue");
        }
        if (issues.stream().distinct().count() != issues.size()) {
            throw new IllegalArgumentException("Task " + task + " names an issue twice");
        }
        if ((endedAt == null) != (end == null)) {
            throw new IllegalArgumentException(
                    "Task "
                            + task
                            + " gives an end time without how it ended, or the other way round");
        }
        if (endedAt != null && endedAt.isBefore(startedAt)) {
            throw new IllegalArgumentException("Task " + task + " ends before it starts");
        }
        calls = List.copyOf(calls);
        if (callerKey != null
                && (callerKey.length() > MOST_CALLER_KEY
                        || callerKey.codePoints().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException(
                    "Task "
                            + task
                            + " carries a caller's key longer than "
                            + MOST_CALLER_KEY
                            + " characters or with a control character");
        }
        if (held != null && held < 0) {
            throw new IllegalArgumentException("Task " + task + " holds fewer than no items");
        }
    }

    /**
     * A record whose start was given no caller's key.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     * @param workspace the kind of its last run's workspace, or null
     * @param place where its last run worked, or null
     * @param held its held items, or null
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls,
            final Role.@Nullable Workspace workspace,
            final @Nullable RunPlace place,
            final @Nullable Integer held) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                workspace,
                place,
                held,
                null);
    }

    /**
     * A record without a run's role, place or held items, as Porelo kept it before it recorded
     * them.
     *
     * @param task Porelo's id of the task, its container's name
     * @param name the task's own name, the one its branch and its readers' landed work carry
     * @param project the project the task belongs to
     * @param repository the repository it ran in, or null
     * @param issues the issues it was started for
     * @param startedAt when it started
     * @param endedAt when it ended, or null while it runs
     * @param end how it ended, or null while it runs
     * @param calls its calls
     * @param callerKey the key its start was given, or null
     */
    public TaskRecord(
            final String task,
            final String name,
            final String project,
            final @Nullable String repository,
            final List<String> issues,
            final Instant startedAt,
            final @Nullable Instant endedAt,
            final @Nullable End end,
            final List<Call> calls,
            final @Nullable String callerKey) {
        this(
                task,
                name,
                project,
                repository,
                issues,
                startedAt,
                endedAt,
                end,
                calls,
                null,
                null,
                null,
                callerKey);
    }

    /**
     * One call a task made.
     *
     * @param issue the issue whose sub-agent made it, or null when no sub-agent of an issue did; an
     *     id no board holds simply names no issue
     * @param start when it started
     * @param end when it ended, or null when Porelo saw no end
     * @param run which run of the task made it, or null where Porelo does not say
     */
    public record Call(
            @Nullable String issue, Instant start, @Nullable Instant end, @Nullable Integer run) {

        /**
         * A call of a run Porelo does not name.
         *
         * @param issue the issue whose sub-agent made it, or null
         * @param start when it started
         * @param end when it ended, or null
         */
        public Call(
                final @Nullable String issue, final Instant start, final @Nullable Instant end) {
            this(issue, start, end, null);
        }

        /** Refuses a blank issue and an end before the start. */
        public Call {
            Objects.requireNonNull(start, "start");
            if (issue != null && issue.isBlank()) {
                throw new IllegalArgumentException("A call names a blank issue");
            }
            if (end != null && end.isBefore(start)) {
                throw new IllegalArgumentException("A call ends before it starts");
            }
        }
    }
}
