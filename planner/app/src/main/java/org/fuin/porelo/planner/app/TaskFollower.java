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
import org.fuin.porelo.planner.core.NeverLands;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.PlaceReviews;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskFollow;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRuns;
import org.fuin.porelo.planner.core.UnpushedWork;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.wire.LimitFactors;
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

    /** How often Porelo is asked again for a stopped task's result or a push it does not answer. */
    static final int MOST_NO_ANSWERS = 5;

    /** Porelo's reason for a place where the gate knows of no push. */
    private static final String NO_PUSH = "NoSuchPush";

    private final WorkProjects projects;

    private final int mostNoAnswers;

    /** How often each stopped task's result was asked for in vain, by offer. */
    private final Map<String, Integer> noAnswers = new HashMap<>();

    /** The ended tasks, by offer, of which it was said that the gate gives no answer. */
    private final Set<String> noGateAnswers = new HashSet<>();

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

    /** Takes what each ended run took, whoever started it. */
    private volatile java.util.function.Consumer<String> accounts = project -> {};

    /** Told of a project once no further pass over it is due, before its thread ends. */
    private volatile java.util.function.Consumer<String> ending = project -> {};

    /** What the gate knows of a task's push, or null where no gate is asked. */
    private volatile @Nullable PlaceReviews gate;

    /** What a task still holds that never reached its gate, or null where nobody is asked. */
    private volatile @Nullable UnpushedWork leftovers;

    /**
     * A follower of the planner's own tasks.
     *
     * @param projects the projects the planner plans
     * @param service takes each event as a task's report is taken
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     */
    TaskFollower(
            final WorkProjects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking) {
        this(projects, service, look, taking, RETRY, LimitFactors.DEFAULT);
    }

    /**
     * A follower whose limits follow the factors.
     *
     * @param projects the projects the planner plans
     * @param service takes each event
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     * @param limits the factors of the limits
     */
    TaskFollower(
            final WorkProjects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking,
            final LimitFactors limits) {
        this(projects, service, look, taking, RETRY, limits);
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
            final WorkProjects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking,
            final java.time.Duration retry) {
        this(projects, service, look, taking, retry, LimitFactors.DEFAULT);
    }

    /**
     * A follower with its own pause and limits.
     *
     * @param projects the projects the planner plans
     * @param service takes each event
     * @param look reads the tasks of a project
     * @param taking takes a stage task's result before its end is taken
     * @param retry how long a read or an event that did not go through waits before it is tried
     *     again
     * @param limits the factors of the limits
     */
    TaskFollower(
            final WorkProjects projects,
            final WorkService service,
            final PoreloTaskLook look,
            final ResultTaking taking,
            final java.time.Duration retry,
            final LimitFactors limits) {
        this.mostNoAnswers = limits.tries(MOST_NO_ANSWERS);
        this.projects = projects;
        this.service = service;
        this.look = look;
        this.taking = taking;
        this.retry = retry;
        this.machine = MachineName.get();
    }

    /**
     * Has each pass over a project also add what its ended runs took.
     *
     * @param each takes the project's name; what it throws is said and tried again
     */
    void accounting(final java.util.function.Consumer<String> each) {
        accounts = each;
    }

    /**
     * Lets a test act at the moment a project's passes end, which no change meets on purpose.
     *
     * @param each takes the project's name
     */
    void ending(final java.util.function.Consumer<String> each) {
        ending = each;
    }

    /**
     * Has the gate asked what became of a task's own push, also before a building task's end is
     * taken, whether it pushed at all.
     *
     * @param reviews answers what stands at a task's own push
     */
    void gate(final PlaceReviews reviews) {
        gate = reviews;
    }

    /**
     * Has Porelo asked what a task still holds, before work it had left unpushed counts as landed.
     *
     * @param held answers what a task holds
     */
    void leftovers(final UnpushedWork held) {
        leftovers = held;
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
                // A pass that waits after something did not go through goes on at once.
                again.add(project);
                notifyAll();
                return;
            }
        }
        Thread.ofVirtual().name("task-follow").start(() -> passes(project));
    }

    private void passes(final String project) {
        boolean ended = false;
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
                    waiting =
                            Traces.pass(
                                    "planner.tasks",
                                    () -> {
                                        final boolean owed = pass(project);
                                        if (projects.known(project)) {
                                            accounts.accept(project);
                                        }
                                        return owed;
                                    });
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
                    if (!more) {
                        // In the step that decides it, so no change falls between the two.
                        running.remove(project);
                        ended = true;
                    } else if (!changed) {
                        try {
                            wait(retry.toMillis() * Math.max(1, 1L << (waited - 1)));
                            // The pass that follows sees what woke it.
                            again.remove(project);
                        } catch (final InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
                if (!more) {
                    ending.accept(project);
                }
            }
        } finally {
            // After a regular end the project may already be another thread's.
            if (!ended) {
                synchronized (this) {
                    running.remove(project);
                }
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
        final Snapshot waitingOn = projects.work(project).snapshot();
        final Instant since = since(waitingOn);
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
        final List<TaskRecord> records = ((TaskFollow.Seen) seen).records();
        // A rework in a task that stands has no record of its own: the task's names its first
        // start.
        final Snapshot now = projects.work(project).snapshot();
        settle(project, waitingOn, TaskRuns.last(now, records), since);
        for (final TaskRecord record : TaskRuns.last(now, records)) {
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
                final TaskRuns.Landed before =
                        TaskRuns.landedBefore(projects.work(project).snapshot(), record);
                if (before != null) {
                    event(
                            project,
                            record.name(),
                            new Report(
                                    before.offer(),
                                    Event.LANDED,
                                    record.task(),
                                    machine,
                                    null,
                                    before.landings()));
                }
                final Report late = lateLanding(now, record);
                if (late != null) {
                    final Ended arrived = java.util.Objects.requireNonNull(late.ended());
                    if (whole(project, record, arrived.landed())) {
                        service.landedAfterAll(project, record.name(), late);
                    } else {
                        // What is still missing may land without another change of the task.
                        waiting = true;
                    }
                    continue;
                }
                TaskRecord told = withPush(project, now, record);
                if (told == null) {
                    // Whether it pushed is not known yet: its start is taken, and its end, told
                    // without what the agent answered, waits for a later pass.
                    waiting = true;
                    told = record.withClosing(new TaskRecord.Closing(null, List.of()));
                }
                follow.take(
                        new TaskFollow.Seen(List.of(told)),
                        event -> event(project, event.task(), event.report()));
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

    /**
     * Settles each ended offer waiting to land whose work never will, once, in the run's record, so
     * no later read of Porelo's records, a restart's included, reaches back for it.
     */
    private void settle(
            final String project,
            final Snapshot snapshot,
            final List<TaskRecord> records,
            final Instant readSince) {
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (!landingWaits(offer)) {
                    continue;
                }
                final TaskRecord later =
                        records.stream()
                                .filter(
                                        r ->
                                                r.name().equals(offer.task())
                                                        && !offer.id().equals(r.callerKey()))
                                .findFirst()
                                .orElse(null);
                if (later != null && !landed(snapshot, later.callerKey())) {
                    // A later run of its task says nothing of what this one left to land.
                    continue;
                }
                final TaskRecord record =
                        records.stream()
                                .filter(r -> offer.id().equals(r.callerKey()))
                                .findFirst()
                                .orElse(null);
                final Instant start = instant(offer.since() != null ? offer.since() : run.since());
                final String why =
                        later != null
                                ? "A later run of its task landed its work."
                                : start == null
                                        ? null
                                        : NeverLands.why(
                                                record, offer.binding().role(), readSince, start);
                if (why != null && service.neverLands(project, offer.id(), why)) {
                    LOG.info(
                            "The work of offer {} of project {} will not land: {}",
                            LogText.of(offer.id()),
                            LogText.of(project),
                            LogText.of(why));
                }
            }
        }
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
     * Takes the result of a stage's task that ended or was stopped before its end is taken; true
     * when it has its outcome or no result is awaited.
     */
    private boolean resultTaken(final String project, final TaskRecord record) {
        final String key = record.callerKey();
        if (key == null || !ownKey(key) || record.end() == null) {
            return true;
        }
        final WorkRun work = projects.work(project);
        final Snapshot snapshot = work.snapshot();
        final Offer offer = offer(snapshot, key);
        if (offer == null || !WorkRun.awaitsResult(snapshot, offer)) {
            return true;
        }
        final boolean stopped =
                record.end() == TaskRecord.End.STOPPED || record.end() == TaskRecord.End.REMOVED;
        final String mark = project + ' ' + key;
        // Only a stopped task may never answer: a task that finished is asked for as long as it
        // takes.
        final boolean giveUp;
        synchronized (this) {
            giveUp = stopped && noAnswers.getOrDefault(mark, 0) >= mostNoAnswers;
        }
        final ResultTaking.Outcome outcome =
                taking.take(project, record.task(), record.name(), key, giveUp);
        // Only a question Porelo left unanswered counts: a result it gave that cannot be recorded
        // yet is there, and asking again takes it.
        if (outcome == ResultTaking.Outcome.NO_ANSWER && stopped) {
            synchronized (this) {
                noAnswers.merge(mark, 1, Integer::sum);
            }
        }
        return outcome == ResultTaking.Outcome.TAKEN;
    }

    /**
     * The record with the finding that its task pushed nothing, where the gate says so. Porelo's
     * record reads the same for a push that waits at the gate and for none at all, so the gate is
     * asked before the end of a building task that left nothing behind is taken, once.
     *
     * @return the record, or null while the gate gives no answer and is asked again
     */
    private @Nullable TaskRecord withPush(
            final String project, final Snapshot snapshot, final TaskRecord record) {
        final PlaceReviews asked = gate;
        final String key = record.callerKey();
        final TaskRecord.Closing closing = record.closing();
        final Ended detail = closing == null ? null : closing.detail();
        final Offer offer = key == null ? null : offer(snapshot, key);
        if (asked == null
                || offer == null
                || closing == null
                || detail == null
                || record.end() != TaskRecord.End.DONE
                || !offer.status().equals("OFFERED") && !offer.status().equals("STARTED")
                || !offer.binding().role().pushesWork()
                || record.workspace() != null && record.workspace() != Role.Workspace.OWN
                || WorkEnds.Outcome.of(detail) != WorkEnds.Outcome.DONE
                // A task that landed work before handed that in, whatever its last run did.
                || !closing.landed().isEmpty()
                || !WorkRun.landed(snapshot, offer).isEmpty()) {
            return record;
        }
        final String mark = project + ' ' + key;
        try {
            asked.open(project, RunPlace.gate(null, record.name()), record.name());
        } catch (final PlaceReviews.Refused refused) {
            if (NO_PUSH.equals(refused.reason())) {
                LOG.info(
                        "Task {} of project {} ended and the gate knows of no push of it",
                        LogText.of(record.name()),
                        LogText.of(project));
                return record.withClosing(
                        new TaskRecord.Closing(detail.pushedNothing(), closing.landed()));
            }
            // Any other refusal says nothing of a push: the later read of the place asks for it.
        } catch (final PoreloCalls.Refusal answered) {
            LOG.debug("The gate answered no push's state: {}", LogText.of(answered.error()));
        } catch (final TaskRecords.Unanswered unanswered) {
            final boolean first;
            synchronized (this) {
                first = noGateAnswers.add(mark);
            }
            if (first) {
                LOG.warn(
                        "Whether task {} of project {} pushed its work has no answer yet, so its end"
                                + " waits: {}",
                        LogText.of(record.name()),
                        LogText.of(project),
                        LogText.of(String.valueOf(unanswered.getMessage())));
            }
            // No answer is no word that it pushed, so its end is never taken on one.
            return null;
        }
        synchronized (this) {
            noGateAnswers.remove(mark);
        }
        return record;
    }

    /**
     * Hands an event to its run. A landing the run cannot take as the task's end stands - failed,
     * blocked, answered or moved on since - is passed over here, for every case, so it is never
     * refused at each pass again.
     */
    private void event(final String project, final String task, final Report report) {
        if (report.event() == Event.LANDED
                && !WorkRun.takesLanding(projects.work(project).snapshot(), report.offer())) {
            LOG.debug(
                    "A landing of task {} of project {} moves nothing as its end stands",
                    LogText.of(task),
                    LogText.of(project));
            return;
        }
        service.taskEvent(project, task, report);
    }

    /**
     * The end as it reads now of a task that had ended with work left unpushed, with where that
     * work landed since, while an issue still asks for it; null for any other record, also where
     * the task ran on and its newest end is not done.
     */
    private @Nullable Report lateLanding(final Snapshot snapshot, final TaskRecord record) {
        final String key = record.callerKey();
        final TaskRecord.Closing closing = record.closing();
        final Ended newest = closing == null ? null : closing.detail();
        if (key == null
                || closing == null
                || newest == null
                || record.end() != TaskRecord.End.DONE
                || WorkEnds.Outcome.of(true, 0, newest.outcome()) != WorkEnds.Outcome.DONE) {
            return null;
        }
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(key) && WorkRun.asksForLeftWork(run, offer)) {
                    final Set<String> known = WorkRun.landed(snapshot, offer);
                    final List<NextStep.Landing> fresh =
                            closing.landed().stream()
                                    .filter(l -> !known.contains(l.commit()))
                                    .toList();
                    return fresh.isEmpty()
                            ? null
                            : new Report(
                                    key,
                                    Event.ENDED,
                                    record.task(),
                                    machine,
                                    new Ended(
                                            String.valueOf(record.endedAt()),
                                            true,
                                            newest.why(),
                                            newest.answer(),
                                            0,
                                            fresh,
                                            newest.outcome()));
                }
            }
        }
        return null;
    }

    /**
     * Whether a landing holds all the work its task had left: the task holds nothing any more, and
     * its last push is what landed. The task is asked first, so what it pushed by then is seen at
     * the gate; without both answers nothing counts as landed.
     */
    private boolean whole(
            final String project, final TaskRecord record, final List<NextStep.Landing> landed) {
        final PlaceReviews asked = gate;
        final UnpushedWork held = leftovers;
        if (asked == null || held == null) {
            return false;
        }
        try {
            if (!held.none(record.task())) {
                return false;
            }
            final ReviewOpen push =
                    asked.open(project, RunPlace.gate(null, record.name()), record.name());
            return push.complete()
                    && (push.decision() == ReviewOpen.Decision.APPROVED
                            || push.decision() == ReviewOpen.Decision.LANDED)
                    && landed.stream().anyMatch(l -> l.commit().equals(push.mergedCommit()));
        } catch (final TaskRecords.Unanswered unanswered) {
            LOG.debug(
                    "Whether all work of task {} of project {} landed has no answer: {}",
                    LogText.of(record.name()),
                    LogText.of(project),
                    LogText.of(String.valueOf(unanswered.getMessage())));
            return false;
        }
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
        final Snapshot snapshot = projects.work(project).snapshot();
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(key)) {
                    final Ended ended = offer.ended();
                    return new TaskFollow.Standing(
                            offer.status(),
                            ended != null && !ended.landed().isEmpty(),
                            offer.machine(),
                            WorkRun.landed(snapshot, offer));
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
                if (!waits(offer) && !leftWorkWaits(run, offer)) {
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
        return switch (offer.status()) {
            case "OFFERED", "STARTED" -> true;
            case "ENDED" -> landingWaits(offer);
            default -> false;
        };
    }

    /** Whether an ended offer's finished work has not landed. */
    private static boolean landed(final Snapshot snapshot, final @Nullable String key) {
        return snapshot.runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .filter(offer -> offer.id().equals(key))
                .map(Offer::ended)
                .anyMatch(ended -> ended != null && !ended.landed().isEmpty());
    }

    private static boolean landingWaits(final Offer offer) {
        final Ended ended = offer.ended();
        return offer.status().equals("ENDED")
                && ended != null
                && ended.finished()
                && ended.landed().isEmpty()
                && ended.neverLands() == null;
    }

    /**
     * Whether a person may still push what an ended offer's task had left, landed in part or not.
     */
    private static boolean leftWorkWaits(final Run run, final Offer offer) {
        final Ended ended = offer.ended();
        return ended != null && ended.neverLands() == null && WorkRun.asksForLeftWork(run, offer);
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
