package org.fuin.porelo.planner.app;

import java.net.InetAddress;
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

    /** How long a result Porelo did not answer waits before it is asked again. */
    private static final java.time.Duration RETRY = java.time.Duration.ofSeconds(5);

    private final Projects projects;

    private final WorkService service;

    private final PoreloTaskLook look;

    private final ResultTaking taking;

    private final String machine;

    private final Map<String, TaskFollow> follows = new HashMap<>();

    /** The projects whose pass runs, and of those the ones a change came to meanwhile. */
    private final Set<String> running = new HashSet<>();

    private final Set<String> again = new HashSet<>();

    private boolean closed;

    /**
     * A follower of the planner's own tasks.
     *
     * @param projects the projects the planner plans
     * @param service takes each event as the window's report was taken
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     */
    TaskFollower(
            final Projects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking) {
        this.projects = projects;
        this.service = service;
        this.look = look;
        this.taking = taking;
        this.machine = machineName();
    }

    private static String machineName() {
        try {
            final String name = InetAddress.getLocalHost().getHostName();
            return name.isBlank() ? "localhost" : name;
        } catch (final java.io.IOException unknown) {
            return "localhost";
        }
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
        boolean more = true;
        while (more) {
            boolean waiting = false;
            try {
                waiting = pass(project);
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "The tasks of project {} were not followed: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            synchronized (this) {
                more = !closed && (again.remove(project) || waiting);
                if (!more) {
                    running.remove(project);
                }
            }
            if (more && waiting) {
                try {
                    Thread.sleep(RETRY);
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * One pass over a project's tasks.
     *
     * @return whether a result Porelo did not answer is asked again after a pause
     */
    private boolean pass(final String project) {
        if (!projects.known(project)) {
            return false;
        }
        final Instant since = since(projects.work(project).snapshot());
        if (since == null) {
            // No offer waits on a task, so nothing of Porelo's is read.
            return false;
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
            return false;
        }
        boolean waiting = false;
        for (final TaskRecord record : ((TaskFollow.Seen) seen).records()) {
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
                // One task's refusal never keeps the others from being followed; it is shown again
                // by the next pass.
                LOG.warn(
                        "An event of task {} in project {} was not taken: {}",
                        LogText.of(record.task()),
                        LogText.of(project),
                        LogText.of(String.valueOf(refused.getMessage())));
            }
        }
        return waiting;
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
        return taking.take(project, record.task(), key) == ResultTaking.Outcome.TAKEN;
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
                final Instant began = instant(offer.since() == null ? run.since() : offer.since());
                if (began != null && (earliest == null || began.isBefore(earliest))) {
                    earliest = began;
                }
            }
        }
        return earliest;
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

    @Override
    public synchronized void close() {
        closed = true;
    }
}
