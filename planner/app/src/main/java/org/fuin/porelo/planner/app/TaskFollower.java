package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.app.porelo.PoreloTaskLook;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.TaskFollow;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hands the planner's own tasks' starts, ends, stops and landings, as Porelo's records show them,
 * to the runs of a project. A pass runs on its own thread for each project, so no read of Porelo
 * delays the stream that named the change, and changes that come meanwhile are one more pass.
 */
final class TaskFollower implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TaskFollower.class);

    /** How long a read or an event that did not go through waits before it is tried again. */
    private static final java.time.Duration RETRY = java.time.Duration.ofSeconds(5);

    /** The pause doubles while nothing goes through, up to this many times the first. */
    private static final int MOST_DOUBLED = 8;

    private final Projects projects;

    private final WorkService service;

    private final PoreloTaskLook look;

    private final ResultTaking taking;

    private final String machine;

    private final java.time.Duration retry;

    private final Map<String, TaskFollow> follows = new HashMap<>();

    /** The projects whose pass runs, and of those the ones a change came to meanwhile. */
    private final Set<String> running = new HashSet<>();

    private final Set<String> again = new HashSet<>();

    /** The projects with a pass under way right now, not one that waits to try again. */
    private final Set<String> inPass = new HashSet<>();

    /** The containers whose missing name was said, once each. */
    private final Set<String> nameless = new HashSet<>();

    private boolean closed;

    /**
     * A follower of the planner's own tasks.
     *
     * @param projects the projects the planner plans
     * @param service takes each event as a task's report is taken
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     */
    TaskFollower(
            final Projects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking) {
        this(projects, service, look, taking, RETRY);
    }

    /**
     * A follower with its own pause.
     *
     * @param projects the projects the planner plans
     * @param service takes each event
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     * @param retry how long a read or an event that did not go through waits before it is tried
     *     again
     */
    TaskFollower(
            final Projects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking,
            final java.time.Duration retry) {
        this.projects = projects;
        this.service = service;
        this.look = look;
        this.taking = taking;
        this.retry = retry;
        this.machine = MachineName.get();
    }

    /**
     * Takes a change of a project's tasks, or a first look at it on a new connection.
     *
     * @param project the project's name
     */
    void changed(final String project) {
        synchronized (this) {
            if (closed) {
                return;
            }
            if (!running.add(project)) {
                again.add(project);
                return;
            }
        }
        Thread.ofVirtual().name("task-follow").start(() -> passes(project));
    }

    private void passes(final String project) {
        try {
            boolean more = true;
            int waited = 0;
            while (more) {
                // A pass that fails is asked again after the pause, never taken as done.
                boolean waiting = true;
                synchronized (this) {
                    inPass.add(project);
                }
                try {
                    waiting = pass(project);
                } catch (final RuntimeException failed) {
                    LOG.warn(
                            "The tasks of project {} were not followed: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(failed.getMessage())));
                } finally {
                    synchronized (this) {
                        inPass.remove(project);
                    }
                }
                waited = waiting ? Math.min(waited + 1, MOST_DOUBLED) : 0;
                synchronized (this) {
                    final boolean changed = again.remove(project);
                    more = !closed && (changed || waiting);
                    if (more && !changed) {
                        try {
                            wait(retry.toMillis() * Math.max(1, 1L << (waited - 1)));
                        } catch (final InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        } finally {
            synchronized (this) {
                running.remove(project);
            }
        }
    }

    /**
     * One pass over a project's tasks.
     *
     * @return whether something did not go through, a result Porelo did not answer, a look that
     *     could not be read, an event that was refused, or a stop still owed: it is tried again
     *     after a pause
     */
    private boolean pass(final String project) {
        if (!projects.known(project)) {
            return false;
        }
        // A stop the person pressed and Porelo did not answer is asked again here.
        boolean waiting = service.stopsOwed(project);
        final Instant since = since(projects.work(project).snapshot());
        if (since == null) {
            // No offer waits on a task, so nothing of Porelo's is read.
            return waiting;
        }
        final TaskFollow.Look seen = look.look(project, since);
        final TaskFollow follow;
        synchronized (this) {
            follow =
                    follows.computeIfAbsent(
                            project,
                            name ->
                                    new TaskFollow(
                                            TaskFollower::ownKey,
                                            key -> standing(name, key),
                                            machine,
                                            java.time.Clock.systemUTC()));
        }
        if (seen instanceof TaskFollow.Unreadable unread) {
            LOG.warn(
                    "The tasks of project {} could not be read, so nothing is taken: {}",
                    LogText.of(project),
                    LogText.of(unread.why()));
            return true;
        }
        for (final TaskRecord record : ((TaskFollow.Seen) seen).records()) {
            if (record.name().isEmpty()) {
                // No task name to bind an offer to or to hand a result in under: nothing of it is
                // taken, and nothing is retried.
                saidNameless(project, record);
                continue;
            }
            try {
                if (!resultTaken(project, record)) {
                    // The end is taken once its result is, never before.
                    waiting = true;
                    continue;
                }
                follow.take(
                        new TaskFollow.Seen(List.of(record)),
                        event -> service.taskEvent(project, event.task(), event.report()));
            } catch (final RuntimeException refused) {
                // One task's refusal never keeps the others from being followed; the next pass
                // shows it again, after the pause.
                waiting = true;
                LOG.warn(
                        "An event of task {} in project {} was not taken: {}",
                        LogText.of(record.task()),
                        LogText.of(project),
                        LogText.of(String.valueOf(refused.getMessage())));
            }
        }
        return waiting;
    }

    private void saidNameless(final String project, final TaskRecord record) {
        final boolean first;
        synchronized (this) {
            first = nameless.add(project + ' ' + record.task());
        }
        if (first) {
            LOG.warn(
                    "Container {} of project {} has lost the task's own name, so its offer waits and"
                            + " nothing of it is taken",
                    LogText.of(record.task()),
                    LogText.of(project));
        }
    }

    /**
     * Takes the result of a stage's task that ended before its end is taken; true when it has its
     * outcome or no result is awaited.
     */
    private boolean resultTaken(final String project, final TaskRecord record) {
        final String key = record.callerKey();
        if (key == null
                || !ownKey(key)
                || record.end() != TaskRecord.End.DONE && record.end() != TaskRecord.End.FAILED) {
            return true;
        }
        final WorkRun work = projects.work(project);
        final Snapshot snapshot = work.snapshot();
        final Offer offer = offer(snapshot, key);
        if (offer == null || !WorkRun.awaitsResult(snapshot, offer)) {
            return true;
        }
        return taking.take(project, record.task(), record.name(), key)
                == ResultTaking.Outcome.TAKEN;
    }

    private static @Nullable Offer offer(final Snapshot snapshot, final String key) {
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(key)) {
                    return offer;
                }
            }
        }
        return null;
    }

    private static boolean ownKey(final String key) {
        try {
            return UUID.fromString(key).toString().equals(key);
        } catch (final IllegalArgumentException other) {
            return false;
        }
    }

    private TaskFollow.@Nullable Standing standing(final String project, final String key) {
        for (final Run run : projects.work(project).snapshot().runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(key)) {
                    final Ended ended = offer.ended();
                    return new TaskFollow.Standing(
                            offer.status(),
                            ended != null && !ended.landed().isEmpty(),
                            offer.machine());
                }
            }
        }
        return null;
    }

    /** The earliest time an offer waiting on a task began, or null when none waits. */
    private static @Nullable Instant since(final Snapshot snapshot) {
        Instant earliest = null;
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (!waits(offer)) {
                    continue;
                }
                // A task that started is read from before its start, whatever was saved or failed
                // since: its end may be older than the planner's note of the start.
                final Instant began =
                        instant(
                                offer.status().equals("OFFERED") && offer.since() != null
                                        ? offer.since()
                                        : run.since());
                if (began != null && (earliest == null || began.isBefore(earliest))) {
                    earliest = began;
                }
            }
        }
        return earliest == null ? null : earliest.minus(PlaceWatch.SKEW);
    }

    /** Whether an offer waits on its task: not started yet, at work, or ended and not landed. */
    private static boolean waits(final Offer offer) {
        final Ended ended = offer.ended();
        return switch (offer.status()) {
            case "OFFERED", "STARTED" -> true;
            case "ENDED" -> ended != null && ended.finished() && ended.landed().isEmpty();
            default -> false;
        };
    }

    private static @Nullable Instant instant(final String text) {
        try {
            return Instant.parse(text);
        } catch (final DateTimeParseException unread) {
            return null;
        }
    }

    /**
     * @return whether no pass over a project's tasks runs now, one that waits to try again excluded
     */
    synchronized boolean idle() {
        return inPass.isEmpty();
    }

    @Override
    public synchronized void close() {
        closed = true;
    }
}
