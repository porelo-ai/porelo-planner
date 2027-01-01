package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.PlaceRead;
import org.fuin.porelo.planner.core.PlaceReviews;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Started;
import org.fuin.porelo.planner.core.work.Waits;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.ScrubbedText;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads from Porelo where each issue's work waits, at the place its run keeps: on each event of a
 * project's tasks, and every minute while a window follows the project. Each read is one at a time
 * per project, off the request's thread; a read asked while one runs runs once more after it.
 */
public final class PlaceWatch implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PlaceWatch.class);

    /** How much earlier than a run's start its record is asked for, for clocks apart. */
    static final Duration SKEW = Duration.ofMinutes(5);

    /** A refusal's or reason's name, as Porelo's contract names one. */
    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("[A-Z][A-Za-z]{0,63}");

    /**
     * Porelo's refusals saying no pull request stands from a task's branch: none is open, or its
     * forge is none Porelo knows, so none could have been opened.
     */
    private static final Set<String> NO_PULL_REQUEST = Set.of("NoPullRequest", "UnknownForge");

    /** How far back a task whose start is not known is read from. */
    static final Duration UNKNOWN_START = Duration.ofDays(1);

    /** How often a followed project's places are read. */
    public static final Duration INTERVAL = Duration.ofSeconds(60);

    /** What the watch reads and writes of a project's work. */
    interface Places {

        /**
         * The issues whose work waits at a kept place.
         *
         * @return each with its place
         */
        List<Waits> waiting();

        /**
         * The tasks started for the project's runs.
         *
         * @return each task
         */
        List<Started> started();

        /**
         * Takes what was read of an issue's kept place.
         *
         * @param story the story
         * @param issue the issue
         * @param found what was read
         * @return what the read did
         */
        WorkRun.PlaceOutcome placeRead(String story, String issue, PlaceRead found);

        /**
         * Ends the unreadable place stop of each issue whose work no longer waits there.
         *
         * @return the stories whose runs changed
         */
        java.util.Set<String> placesLeft();

        /**
         * Offers the building work of each issue a run's Start held back, once nothing holds it
         * back any more.
         *
         * @return the stories whose runs offered work
         */
        java.util.Set<String> freed();

        /**
         * Gives back what each offer that ended without its task starting took on the board.
         *
         * @return the stories whose runs changed
         */
        default java.util.Set<String> giveBack() {
            return java.util.Set.of();
        }

        /**
         * The tasks whose landed work waits at a pull request whose address is not known yet.
         *
         * @return the tasks' names
         */
        default java.util.Set<String> unaddressed() {
            return java.util.Set.of();
        }

        /**
         * What landed of a task's work, as the last builds of its issues keep it.
         *
         * @param task the task's name
         * @return the landings
         */
        default Set<NextStep.Landing> landings(final String task) {
            return Set.of();
        }

        /**
         * Keeps the address of the pull request that holds a task's work.
         *
         * @param task the task's name
         * @param address the pull request's address
         */
        default void addressed(final String task, final String address) {}

        /**
         * A project's work as the watch reads it.
         *
         * @param work the work
         * @return its places
         */
        static Places of(final WorkRun work) {
            return new Places() {
                @Override
                public List<Waits> waiting() {
                    return work.waiting();
                }

                @Override
                public List<Started> started() {
                    return work.started();
                }

                @Override
                public WorkRun.PlaceOutcome placeRead(
                        final String story, final String issue, final PlaceRead found) {
                    return work.placeRead(story, issue, found);
                }

                @Override
                public java.util.Set<String> placesLeft() {
                    return work.placesLeft();
                }

                @Override
                public java.util.Set<String> freed() {
                    return work.freed();
                }

                @Override
                public java.util.Set<String> giveBack() {
                    return work.giveBack();
                }

                @Override
                public java.util.Set<String> unaddressed() {
                    return work.unaddressed();
                }

                @Override
                public Set<NextStep.Landing> landings(final String task) {
                    return work.snapshot().builds().values().stream()
                            .filter(build -> build.task().equals(task))
                            .flatMap(build -> build.landed().stream())
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                }

                @Override
                public void addressed(final String task, final String address) {
                    work.addressed(task, address);
                }
            };
        }
    }

    private final Function<String, Places> works;

    private final @Nullable TaskRecords records;

    private final @Nullable PlaceReviews reviews;

    private final Consumer<String> saved;

    private final TaskHelds helds;

    private final @Nullable ScheduledExecutorService scheduler;

    private final Duration interval;

    /** The tasks that stand in no run, none until they are given. */
    private volatile RunlessTasks runless = new RunlessTasks();

    /** The projects whose ended tasks that stand in no run are being read. */
    private final Set<String> lookingBack = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** When the ended tasks of a project that stand in no run are asked for again. */
    private final Map<String, Long> endedAgain = new java.util.concurrent.ConcurrentHashMap<>();

    private final Map<String, ScheduledFuture<?>> polls = new HashMap<>();

    private final Map<String, Reading> reading = new HashMap<>();

    /** The tasks, by project, whose pull request Porelo answers without an address. */
    private final Set<String> unnamed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** What had landed of each task, by project, when Porelo knew no pull request of it. */
    private final Map<String, Set<NextStep.Landing>> without =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Whether the watch was closed, after which it reads nothing more. */
    private volatile boolean closed;

    /** Whether a project's read runs, and whether one more was asked meanwhile. */
    private static final class Reading {
        private boolean running;
        private boolean again;
    }

    /**
     * A watch asking Porelo through the readers given.
     *
     * @param works each project's work
     * @param records Porelo's task records
     * @param reviews what is open at a place
     * @param saved tells a project's windows of a change
     * @param helds the held items of the tasks, which the reads fill
     * @param scheduler runs the reads; closed with the watch
     * @param interval how often a followed project is read
     */
    public PlaceWatch(
            final Function<String, Places> works,
            final @Nullable TaskRecords records,
            final @Nullable PlaceReviews reviews,
            final Consumer<String> saved,
            final TaskHelds helds,
            final @Nullable ScheduledExecutorService scheduler,
            final Duration interval) {
        this.works = works;
        this.records = records;
        this.reviews = reviews;
        this.saved = saved;
        this.helds = helds;
        this.scheduler = scheduler;
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("A watch reads after a positive interval");
        }
        this.interval = interval;
    }

    /**
     * A watch that reads nothing, as the mock mode, which reaches no Porelo, needs.
     *
     * @return the watch
     */
    public static PlaceWatch none() {
        return new PlaceWatch(
                project -> {
                    throw new IllegalStateException("No place is read");
                },
                null,
                null,
                project -> {},
                new TaskHelds(),
                null,
                INTERVAL);
    }

    /**
     * Gives the tasks that stand in no run, which are read after the places.
     *
     * @param tasks the tasks, which the reads fill
     */
    void runless(final RunlessTasks tasks) {
        this.runless = tasks;
    }

    /** Reads a project every interval, as a window follows it. */
    public synchronized void followed(final String project) {
        final ScheduledExecutorService runs = scheduler;
        if (runs == null || closed || polls.containsKey(project)) {
            return;
        }
        try {
            polls.put(
                    project,
                    runs.scheduleWithFixedDelay(
                            () -> ask(project), 0, interval.toMillis(), TimeUnit.MILLISECONDS));
        } catch (final RejectedExecutionException stopping) {
            // The planner stops; nothing is read after.
        }
    }

    /** Reads a project no longer, as no window follows it. */
    public synchronized void left(final String project) {
        final ScheduledFuture<?> poll = polls.remove(project);
        if (poll != null) {
            poll.cancel(false);
        }
    }

    /** Reads a project now, as a task of it reported an event. */
    public void reported(final String project) {
        if (scheduler != null && !closed) {
            ask(project);
        }
    }

    /**
     * Whether a project's places are read every interval.
     *
     * @param project the project's checked name
     * @return true while it is
     */
    synchronized boolean watches(final String project) {
        return polls.containsKey(project);
    }

    /**
     * @return whether no read of a project's places runs now
     */
    synchronized boolean quiet() {
        return reading.isEmpty();
    }

    /** Reads a project's places off the caller's thread, once more if a read runs now. */
    private void ask(final String project) {
        synchronized (this) {
            if (closed) {
                return;
            }
            final Reading now = reading.computeIfAbsent(project, p -> new Reading());
            if (now.running) {
                now.again = true;
                return;
            }
            now.running = true;
        }
        try {
            Thread.ofVirtual().name("place-read").start(() -> readOn(project));
        } catch (final RuntimeException e) {
            synchronized (this) {
                reading.remove(project);
            }
            throw e;
        }
    }

    private void readOn(final String project) {
        boolean ended = false;
        try {
            while (true) {
                try {
                    Traces.passing("planner.places", () -> readAll(project)).run();
                } catch (final RuntimeException e) {
                    LOG.warn(
                            "Reading where the work of project {} waits failed: {}",
                            LogText.of(project),
                            logged(e));
                }
                try {
                    Traces.passing("planner.runless", () -> readRunless(project)).run();
                } catch (final RuntimeException e) {
                    LOG.warn(
                            "Reading the tasks of project {} that stand in no run failed: {}",
                            LogText.of(project),
                            logged(e));
                }
                synchronized (this) {
                    final Reading now = Objects.requireNonNull(reading.get(project));
                    if (!now.again || closed) {
                        reading.remove(project);
                        ended = true;
                        return;
                    }
                    now.again = false;
                }
            }
        } finally {
            if (!ended) {
                // An Error ended the reads: the project's next read starts anew.
                synchronized (this) {
                    reading.remove(project);
                }
            }
        }
    }

    /**
     * Reads Porelo's records of the tasks that stand in no run: those at work now, the ended ones
     * beside, so a long look back holds up neither a place nor a task at work.
     *
     * @param project the project's checked name
     */
    void readRunless(final String project) {
        final TaskRecords recordsRead = records;
        if (recordsRead == null || scheduler == null || closed) {
            return;
        }
        final RunlessTasks tasks = runless;
        final Map<Boolean, List<RunlessTasks.Asked>> due =
                tasks.due(project).stream()
                        .collect(
                                java.util.stream.Collectors.partitioningBy(
                                        RunlessTasks.Asked::atWork));
        runless(project, recordsRead, tasks, Objects.requireNonNull(due.get(true)));
        final List<RunlessTasks.Asked> ended = Objects.requireNonNull(due.get(false));
        final Long again = endedAgain.get(project);
        if (ended.isEmpty()
                || again != null && System.nanoTime() - again < 0
                || !lookingBack.add(project)) {
            return;
        }
        Thread.ofVirtual()
                .name("place-look-back")
                .start(
                        Traces.passing(
                                "planner.runless.ended",
                                () -> {
                                    try {
                                        lookBack(project, recordsRead, tasks, ended);
                                    } finally {
                                        lookingBack.remove(project);
                                    }
                                }));
    }

    private void lookBack(
            final String project,
            final TaskRecords recordsRead,
            final RunlessTasks tasks,
            final List<RunlessTasks.Asked> ended) {
        boolean read = false;
        try {
            read = runless(project, recordsRead, tasks, ended);
        } catch (final RuntimeException e) {
            LOG.warn(
                    "Reading the ended tasks of project {} that stand in no run failed: {}",
                    LogText.of(project),
                    logged(e));
        }
        if (read) {
            endedAgain.remove(project);
        } else {
            endedAgain.put(project, System.nanoTime() + interval.multipliedBy(10).toNanos());
        }
    }

    /** Reads the records of the tasks asked for and tells the windows; false without an answer. */
    private boolean runless(
            final String project,
            final TaskRecords records,
            final RunlessTasks tasks,
            final List<RunlessTasks.Asked> asked) {
        if (asked.isEmpty()) {
            return true;
        }
        final Instant from =
                asked.stream().map(RunlessTasks.Asked::after).min(Instant::compareTo).orElseThrow();
        try {
            if (tasks.read(project, records.since(project, from), asked) && !closed) {
                saved.accept(project);
            }
            return true;
        } catch (final TaskRecords.Unanswered e) {
            LOG.info(
                    "Porelo gave project {} no answer of its tasks that stand in no run: {}",
                    LogText.of(project),
                    logged(e));
            return false;
        }
    }

    /** A failure's message for the log, with no local path or secret it may name. */
    private static String logged(final Throwable failure) {
        return LogText.of(ScrubbedText.of(String.valueOf(failure.getMessage())));
    }

    /**
     * Reads every place of a project where an issue's work waits, now, on this thread: Porelo's
     * record of the task bound there, then what is open there. A read one issue cannot take leaves
     * the others read. The same read of the records gives the held items of each task started for
     * the project's runs that is still at work or whose count was never read, whether or not a
     * place waits. After them, even with no place waiting, the building work of each issue a Start
     * held back whose blockers are done is offered, so a blocker that reached review in this read
     * frees its issue in the same one. Before all, what each offer that ended unstarted took on the
     * board is given back.
     *
     * @param project the project's checked name
     * @return each issue's outcome, by story and issue
     */
    Map<String, WorkRun.PlaceOutcome> readAll(final String project) {
        if (scheduler == null || closed) {
            return Map.of();
        }
        final long began = System.nanoTime();
        final Places work = works.apply(project);
        // A stop for a place that could not be read ends once nothing waits there, even when
        // nothing of the project waits any more.
        boolean left;
        try {
            left = !work.placesLeft().isEmpty();
        } catch (final RuntimeException e) {
            // The places are read all the same; a save that failed may have changed the run.
            left = true;
            LOG.warn(
                    "Ending the stops of project {} whose places were left failed: {}",
                    LogText.of(project),
                    logged(e));
        }
        // What an offer took that ended unstarted goes back first, at every read, so a give-back
        // the store refused before writing is tried again at the next.
        left |= givenBack(project, work);
        addressed(project, work);
        final List<Waits> waiting = work.waiting();
        final List<Started> counted =
                work.started().stream().filter(t -> helds.due(project, t)).toList();
        final long waitingNanos = System.nanoTime() - began;
        final Map<String, WorkRun.PlaceOutcome> outcomes = new LinkedHashMap<>();
        final TaskRecords recordsRead = records;
        final PlaceReviews reviewsRead = reviews;
        List<TaskRecord> found = List.of();
        String unread = null;
        boolean changed = left;
        if (recordsRead != null
                && reviewsRead != null
                && (!waiting.isEmpty() || !counted.isEmpty())) {
            // One read serves both, from the earliest start of either; a task's start not known
            // is taken as a day ago, never as the epoch, so it does not widen every read.
            final Instant from =
                    earliest(
                            Stream.concat(
                                            waiting.stream()
                                                    .map(w -> earliest(w.since(), Instant.EPOCH)),
                                            counted.stream()
                                                    .map(
                                                            t ->
                                                                    earliest(
                                                                            t.since(),
                                                                            Instant.now()
                                                                                    .minus(
                                                                                            UNKNOWN_START))))
                                    .toList());
            try {
                found = recordsRead.since(project, from.minus(SKEW));
                changed |= helds.read(project, found, counted);
            } catch (final TaskRecords.Unanswered e) {
                if (waiting.isEmpty()) {
                    LOG.info(
                            "Porelo gave project {} no answer of its tasks' held items: {}",
                            LogText.of(project),
                            logged(e));
                } else {
                    unread = said(project, null, null, e);
                }
            }
        }
        if (waiting.isEmpty()) {
            if (freed(project, work) || changed) {
                saved.accept(project);
            }
            measured(project, 0, waitingNanos, began);
            return outcomes;
        }
        for (final Waits waits : waiting) {
            final String key = waits.story() + "/" + waits.issue();
            try {
                final WorkRun.PlaceOutcome outcome =
                        read(project, work, waits, found, unread, reviewsRead);
                outcomes.put(key, outcome);
                changed |=
                        outcome != WorkRun.PlaceOutcome.UNCHANGED
                                && outcome != WorkRun.PlaceOutcome.WAITING;
            } catch (final WorkRefusal | IllegalArgumentException moved) {
                // The run changed since its places were listed; the next read sees it.
                LOG.debug(
                        "Issue {} of project {} was not read: {}",
                        LogText.of(waits.issue()),
                        LogText.of(project),
                        logged(moved));
            } catch (final RuntimeException e) {
                // A save that failed may have halted the run or left it as it stood: the
                // windows read it again either way.
                changed = true;
                LOG.warn(
                        "Reading where issue {} of project {} waits failed: {}",
                        LogText.of(waits.issue()),
                        LogText.of(project),
                        logged(e));
            }
        }
        changed |= freed(project, work);
        if (changed) {
            saved.accept(project);
        }
        measured(project, waiting.size(), waitingNanos, began);
        return outcomes;
    }

    /**
     * Gives back what the project's offers that ended unstarted took on the board; a failure is
     * logged and leaves the windows told of a change, since a save that failed may have changed a
     * run.
     *
     * @return whether a run may have changed
     */
    private static boolean givenBack(final String project, final Places work) {
        try {
            return !work.giveBack().isEmpty();
        } catch (final RuntimeException e) {
            LOG.warn(
                    "Giving back what the offers of project {} took failed: {}",
                    LogText.of(project),
                    logged(e));
            return true;
        }
    }

    /**
     * Learns the address of each open pull request that holds an issue's last build, by which it is
     * found once it is merged or closed. Porelo that names none, or knows no such forge, is not
     * asked again for that task, and one that knows no pull request of it only after another
     * landing of the task; any other failure is logged and tried at the next read. What is known of
     * a task goes once none of its issues waits for an address.
     */
    private void addressed(final String project, final Places work) {
        final PlaceReviews asked = reviews;
        if (asked == null) {
            return;
        }
        try {
            final Set<String> tasks = work.unaddressed();
            final java.util.function.Predicate<String> done =
                    key ->
                            key.startsWith(project + "/")
                                    && !tasks.contains(key.substring(project.length() + 1));
            unnamed.removeIf(done);
            without.keySet().removeIf(done);
            for (final String task : tasks) {
                final String key = project + "/" + task;
                final Set<NextStep.Landing> landed = work.landings(task);
                if (unnamed.contains(key) || landed.equals(without.get(key))) {
                    continue;
                }
                try {
                    final ReviewOpen answer = asked.open(project, RunPlace.own(), task);
                    final String address = answer.pullRequest();
                    if (address != null) {
                        work.addressed(task, address);
                    } else if (answer.complete()) {
                        unnamed.add(key);
                    }
                } catch (final TaskRecords.Unanswered none) {
                    final String refusal =
                            none instanceof PlaceReviews.Refused refused ? refused.refusal() : "";
                    if (refusal.equals("UnknownForge")) {
                        unnamed.add(key);
                    } else if (refusal.equals("NoPullRequest")) {
                        without.put(key, landed);
                    }
                    LOG.debug(
                            "Porelo named no pull request of task {} of project {}: {}",
                            LogText.of(task),
                            LogText.of(project),
                            logged(none));
                }
            }
        } catch (final RuntimeException e) {
            LOG.warn(
                    "Keeping where the work of project {} is open failed: {}",
                    LogText.of(project),
                    logged(e));
        }
    }

    /**
     * Offers the freed issues of a project's runs; a failure is logged and leaves the windows told
     * of a change, since a save that failed may have changed a run.
     *
     * @return whether a run may have changed
     */
    private static boolean freed(final String project, final Places work) {
        try {
            return !work.freed().isEmpty();
        } catch (final RuntimeException e) {
            LOG.warn(
                    "Offering the freed issues of project {} failed: {}",
                    LogText.of(project),
                    logged(e));
            return true;
        }
    }

    /**
     * Logs what one read of a project's places took, so the cost of the minute's board reads is
     * seen in a real run: the issues waiting, the time listing them, the time of the whole read.
     */
    private static void measured(
            final String project, final int waiting, final long waitingNanos, final long began) {
        if (LOG.isDebugEnabled()) {
            LOG.debug(
                    "Read of the places of project {}: {} issues waiting, listing took {} ms, the"
                            + " read {} ms",
                    LogText.of(project),
                    waiting,
                    TimeUnit.NANOSECONDS.toMillis(waitingNanos),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began));
        }
    }

    private static WorkRun.PlaceOutcome read(
            final String project,
            final Places work,
            final Waits waits,
            final List<TaskRecord> found,
            final @Nullable String unread,
            final @Nullable PlaceReviews reviews) {
        final var place = waits.place();
        if (unread != null || reviews == null) {
            return work.placeRead(
                    waits.story(),
                    waits.issue(),
                    new PlaceRead.Unread(
                            place.place(),
                            place.task(),
                            unread == null ? "Porelo cannot be asked" : unread));
        }
        final String container = waits.container();
        final TaskRecord record =
                found.stream()
                        .filter(r -> container != null && r.task().equals(container))
                        .reduce((left, right) -> right)
                        .orElse(null);
        if (record != null) {
            final WorkRun.PlaceOutcome recorded =
                    work.placeRead(waits.story(), waits.issue(), new PlaceRead.Recorded(record));
            if (recorded != WorkRun.PlaceOutcome.UNCHANGED) {
                return recorded;
            }
        }
        PlaceRead read;
        try {
            final ReviewOpen answer = reviews.open(project, place.place(), place.task());
            read = new PlaceRead.Opened(place.place(), place.task(), answer);
            if (forwarded(place, answer)) {
                read = ownRead(project, waits.issue(), place, answer, reviews);
            }
        } catch (final TaskRecords.Unanswered e) {
            read =
                    new PlaceRead.Unread(
                            place.place(),
                            place.task(),
                            said(project, waits.issue(), place.place(), e));
        }
        return work.placeRead(waits.story(), waits.issue(), read);
    }

    /** Whether a task's own gate push was forwarded, so its work may go on at its pull request. */
    private static boolean forwarded(final IssuePlace place, final ReviewOpen answer) {
        return !place.foreign()
                && place.place().gatePush() != null
                && answer.decision() == ReviewOpen.Decision.APPROVED
                && answer.mergedCommit() != null
                && answer.complete();
    }

    /**
     * What is open at the task's own pull request once its gate push was forwarded: nothing yet
     * where the push went to the task's branch and Porelo finds no pull request from it, so the
     * work waits there until one opens; the gate's answer alone where it went elsewhere or the
     * forge is none Porelo knows; and no answer at all where it cannot say, so the forwarding is
     * never taken for the work's end.
     */
    private static PlaceRead ownRead(
            final String project,
            final String issue,
            final IssuePlace place,
            final ReviewOpen atGate,
            final PlaceReviews reviews) {
        try {
            return new PlaceRead.Forwarded(
                    place.place(),
                    place.task(),
                    atGate,
                    reviews.open(project, RunPlace.own(), place.task()));
        } catch (final PlaceReviews.Refused refused) {
            if ("NoPullRequest".equals(refused.refusal())
                    && ("porelo/" + place.task()).equals(atGate.mergedHead())) {
                // Forwarded to the task's branch with its pull request not opened yet.
                LOG.info(
                        "Porelo found no pull request yet where issue {} of project {} waits at"
                                + " {}, so its work waits for one: {}",
                        LogText.of(issue),
                        LogText.of(project),
                        LogText.of(RunPlace.own()),
                        logged(refused));
                return new PlaceRead.Forwarded(place.place(), place.task(), atGate, null);
            }
            if (NO_PULL_REQUEST.contains(refused.refusal())) {
                LOG.info(
                        "Porelo found no pull request where issue {} of project {} waits at {},"
                                + " so the gate's answer stands: {}",
                        LogText.of(issue),
                        LogText.of(project),
                        LogText.of(RunPlace.own()),
                        logged(refused));
                return new PlaceRead.Opened(place.place(), place.task(), atGate);
            }
            return new PlaceRead.Unread(
                    place.place(), place.task(), said(project, issue, RunPlace.own(), refused));
        } catch (final TaskRecords.Unanswered e) {
            return new PlaceRead.Unread(
                    place.place(), place.task(), said(project, issue, RunPlace.own(), e));
        }
    }

    /**
     * Why Porelo gave no answer, in fixed words: a typed refusal by its names, anything else in
     * words of its own, its detail only in the log, scrubbed of any local path. The log names the
     * issue and the place asked for, when the answer was asked for one.
     */
    private static String said(
            final String project,
            final @Nullable String issue,
            final @Nullable RunPlace place,
            final TaskRecords.Unanswered unanswered) {
        if (issue == null) {
            LOG.info(
                    "Porelo gave project {} no answer of where work waits: {}",
                    LogText.of(project),
                    logged(unanswered));
        } else {
            LOG.info(
                    "Porelo gave project {} no answer of what is open where issue {} waits at {}:"
                            + " {}",
                    LogText.of(project),
                    LogText.of(issue),
                    LogText.of(place),
                    logged(unanswered));
        }
        if (unanswered instanceof PlaceReviews.Refused refused
                && NAME.matcher(refused.refusal()).matches()
                && (refused.reason() == null || NAME.matcher(refused.reason()).matches())) {
            return "Porelo refused the place: "
                    + refused.refusal()
                    + (refused.reason() == null ? "" : " (" + refused.reason() + ")");
        }
        return "Porelo gave no answer that can be trusted";
    }

    /** The earliest of the starts given, the epoch for none. */
    private static Instant earliest(final List<Instant> starts) {
        Instant earliest = null;
        for (final Instant since : starts) {
            if (earliest == null || since.isBefore(earliest)) {
                earliest = since;
            }
        }
        return earliest == null ? Instant.EPOCH : earliest;
    }

    /** A start as given, or the instant taken for it when it is not known. */
    private static Instant earliest(final @Nullable String at, final Instant unknown) {
        if (at == null) {
            return unknown;
        }
        try {
            return Instant.parse(at);
        } catch (final DateTimeParseException unreadable) {
            return unknown;
        }
    }

    @Override
    public void close() {
        final ScheduledExecutorService runs = scheduler;
        synchronized (this) {
            closed = true;
            polls.values().forEach(poll -> poll.cancel(false));
            polls.clear();
        }
        if (runs != null) {
            runs.shutdownNow();
        }
    }
}
