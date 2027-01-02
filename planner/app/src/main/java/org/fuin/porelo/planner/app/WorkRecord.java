package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.fuin.porelo.contracts.planner.ReadingReply;
import org.fuin.porelo.contracts.planner.TaskEventReply;
import org.fuin.porelo.planner.core.BoardHolds;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.core.work.MovesRead;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.files.FilePlanStore;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.files.Seconds;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Owns the private, bounded work record and refuses writers from another planner process. */
public final class WorkRecord implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WorkRecord.class);

    /** A wait for the writer lock longer than this is logged, so a slow read can be explained. */
    private static final long TOLD_WAIT = TimeUnit.SECONDS.toNanos(2);

    /** The most bytes an answer holds, which its readers take at most. */
    static final int MOST_ANSWER = 16 * 1024 * 1024;

    /** The most bytes the record's file holds. */
    static final int MOST_RECORD = 256 * 1024 * 1024;

    /** The room kept free for the end of one open task, at its largest. */
    private static final int END_RESERVE = 2 * 1024 * 1024;

    /**
     * The most open tasks room is kept free for: a plan may have hundreds, whose ends are never all
     * of the largest size, and none of them is refused its order for that.
     */
    private static final long MOST_RESERVED = 100;

    /** The work record's JSON, held strict, which the executable's own check also writes. */
    static final JsonMapper JSON = StateJson.MAPPER;

    private final Map<String, String> environment;

    /** A state directory given instead of the account's, as all the planner's state; or empty. */
    private final String base;

    private final PrivateFiles files;
    private final boolean memory;
    private final DurableFile.Replace replace;
    private final LocalPaths paths;
    private final Duration drain;
    private final ProjectFiles trackerFiles;

    /** When the planner's stop must have closed every record, on the system's clock; or null. */
    private volatile @Nullable Long endsAt;

    /** The monotonic clock the calls are timed by, in nanoseconds. */
    private final LongSupplier nanos;

    /**
     * Told the project whose plan's event was written, once the write stands and outside the
     * record's locks; it must not wait.
     */
    private volatile java.util.function.Consumer<String> planWritten = project -> {};

    /** Each project's record entry; changed only under the project's gate. */
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /** One gate per project, so its opens and forgets come one at a time and never another's. */
    private final Map<String, Object> gates = new ConcurrentHashMap<>();

    /**
     * How long closing a record waits for its save in flight, and a stop of the planner for every
     * save being written; the factor {@code services} shortens it and never lengthens it. With the
     * records' own part it ends 10 s before systemd's fixed wait of 90 s for the planner, so the
     * planner says which save it leaves begun and closes its files before it would be killed.
     */
    static final Duration DRAIN = Duration.ofSeconds(75);

    /**
     * The part of {@link #DRAIN} a close's record has beside it, whatever the queue used: 5 s of
     * 75, since the ending of the queue's last save still has to be recorded. The records of a stop
     * share one such part, so 75 s and 5 s stay inside systemd's 90.
     */
    private static final int RECORDS_PART = 15;

    private static Duration drain(final LimitFactors limits) {
        final Duration scaled = limits.services(DRAIN);
        return scaled.compareTo(DRAIN) < 0 ? scaled : DRAIN;
    }

    /** Keeps mock records in memory and resolves real state paths only when a project is used. */
    public WorkRecord(final Map<String, String> environment, final boolean memory) {
        this(environment, memory, PrivateFiles.ofSystem());
    }

    /** Keeps records with the given platform's private files. */
    WorkRecord(
            final Map<String, String> environment, final boolean memory, final PrivateFiles files) {
        this(environment, memory, files, LimitFactors.DEFAULT);
    }

    /**
     * Keeps records with the given platform's private files, a close waiting as long as the factor
     * {@code services} of the planner's factors says.
     */
    WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final LimitFactors limits) {
        this(environment, memory, files, WorkRecord::moved, limits);
    }

    /**
     * Keeps records in the state directory given instead of the account's, as the planner's host id
     * and its other state are kept, with the given private files and factors.
     *
     * @param environment the planner's environment
     * @param memory whether records are kept in memory alone
     * @param files the platform's private files
     * @param limits the planner's factors
     * @param base a state directory given instead of the account's; empty for none
     */
    WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final LimitFactors limits,
            final String base) {
        this(environment, memory, files, WorkRecord::moved, drain(limits), System::nanoTime, base);
    }

    /** Keeps records with the platform's private files, a close waiting at most {@code drain}. */
    WorkRecord(final Map<String, String> environment, final boolean memory, final Duration drain) {
        this(environment, memory, PrivateFiles.ofSystem(), WorkRecord::moved, drain);
    }

    private static void moved(final Path written, final Path target) throws IOException {
        Files.move(
                written,
                target,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    /** Keeps records with the given private files, replacing a record as told. */
    WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final DurableFile.Replace replace) {
        this(environment, memory, files, replace, LimitFactors.DEFAULT);
    }

    /** Keeps records with the given private files and factors, replacing a record as told. */
    WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final DurableFile.Replace replace,
            final LimitFactors limits) {
        this(environment, memory, files, replace, drain(limits));
    }

    /** Keeps records with the given private files, a close waiting at most drain. */
    WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final DurableFile.Replace replace,
            final Duration drain) {
        this(environment, memory, files, replace, drain, System::nanoTime, "");
    }

    /** Keeps records with the platform's private files, their calls timed by the clock given. */
    WorkRecord(final Map<String, String> environment, final LongSupplier nanos) {
        this(environment, false, PrivateFiles.ofSystem(), WorkRecord::moved, DRAIN, nanos, "");
    }

    private WorkRecord(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final DurableFile.Replace replace,
            final Duration drain,
            final LongSupplier nanos,
            final String base) {
        this.nanos = nanos;
        this.base = base;
        this.drain = drain;
        this.environment = Map.copyOf(environment);
        this.memory = memory;
        this.files = files;
        this.replace = replace;
        this.paths = LocalPaths.of(environment);
        this.trackerFiles = new ProjectFiles(environment, memory, files, drain, base);
    }

    /**
     * Tells {@code listener} the project whose plan's event was written, a change of a plan alone
     * included, once the write stands and outside the record's locks: after a caller of {@code
     * locked} let go of the record, or at once after a write made without it.
     *
     * @param listener told the project's name; must not wait
     */
    public void onPlanWritten(final java.util.function.Consumer<String> listener) {
        planWritten = listener;
    }

    /**
     * Puts a whole record in place of a given project's record in memory, as the mock mode's tests
     * ask for one.
     *
     * @param project the project, given before
     * @param record the record it holds from now on
     * @return false when the project is not planned
     * @throws IllegalStateException for durable records, which only the planner's flow writes
     */
    public boolean plant(final String project, final Snapshot record) {
        if (!memory) {
            throw new IllegalStateException("A durable work record is written only by its flow");
        }
        synchronized (gate(project)) {
            final Entry entry = entries.get(project);
            if (entry == null || entry.closing) {
                return false;
            }
            entry.start(record);
            return true;
        }
    }

    /** The versioned on-disk envelope binds runs to their planning source. */
    public record Document(
            int version,
            String project,
            String repository,
            @Nullable String branch,
            long generation,
            Map<String, Run> runs,
            Map<String, HandedResults.Handed> results,
            Map<String, List<PlanStore.Line>> planEvents,
            Map<String, Marking> markings,
            MovesRead moves,
            Map<String, IssueBuild> builds,
            Map<String, RefusedStarts> refusedStarts,
            Map<String, DeputyItem> deputy,
            Map<String, PlanDeputy> deputies,
            Map<String, PlanDeputy> assistants,
            Map<String, ReportedTask> reported,
            Map<String, StorySplit> splits,
            Map<String, org.fuin.porelo.planner.core.work.BoardStart> boardAssistants) {}

    /** The folder of the plans, one folder each, beside the work record. */
    private static final String PLANS = "plans";

    /**
     * Opens a project's one writer, clearing a record from a different repository or branch; a
     * durable record takes its file guard here and is refused while another planner holds it. An
     * entry being closed is never answered: its save is waited for as {@link #forget} waits. Only
     * the project's own gate is held, so a slow save of one project holds up no other.
     */
    public WorkRun.Record open(
            final String project, final String repository, final @Nullable String branch) {
        Ids.name(project);
        synchronized (gate(project)) {
            final Entry existing = entries.get(project);
            if (existing != null
                    && !existing.closing
                    && existing.repository.equals(repository)
                    && java.util.Objects.equals(existing.branch, branch)) {
                return existing;
            }
            if (existing != null) {
                existing.drain(drainBound());
                entries.remove(project, existing);
            }
            final Entry entry = new Entry(project, repository, branch);
            if (!memory) {
                // The file guard is taken here and held until the record closes, so a second
                // planner on the same state directory is refused before it answers anything.
                entry.file.acquire();
                entry.load();
            }
            entries.put(project, entry);
            return entry;
        }
    }

    /**
     * Reads the calibration of an open project under its record's lock.
     *
     * @param project the project
     * @return its retained measurement
     */
    org.fuin.porelo.planner.core.plan.Calibration calibration(final String project) {
        final Entry entry = entries.get(project);
        if (entry == null) {
            throw new PlanStore.Unavailable("The project's results are not open");
        }
        entry.mutex.lock();
        try {
            if (entry.closed) {
                throw entry.closedRefusal();
            }
            final PlanResultCodec codec = new PlanResultCodec();
            return org.fuin.porelo.planner.core.plan.Calibration.from(
                    entry.results().results().stream().map(codec::result).toList());
        } finally {
            entry.mutex.unlock();
        }
    }

    /**
     * Closes a project's writer: refuses its new saves, waits a bounded time for the save in flight
     * to end and be recorded, and only then lets go of its file guard; mock reset also removes
     * every in-memory run. Only the project's own gate is held while it waits.
     *
     * @param project the project
     * @throws WorkRefusal {@code WorkRecordUnavailable} naming the project when its save did not
     *     end in time; the entry then stays, refusing new saves, and the next open or forget waits
     *     for it again
     */
    public void forget(final String project) {
        forget(project, drain);
    }

    /**
     * Closes a project's writer as {@link #forget(String)} does, waiting no longer than the time
     * given, what the project's queue left of the one time its close has, or than the small part
     * the record has of its own beside it.
     *
     * @param project the project
     * @param within the most time to wait
     * @throws WorkRefusal as {@link #forget(String)} throws it
     */
    void forget(final String project, final Duration within) {
        synchronized (gate(project)) {
            final Entry entry = entries.get(project);
            if (entry != null) {
                final Duration most = drainBound();
                final Duration left = within.compareTo(most) < 0 ? within : most;
                final Duration least = leastOfRecord();
                entry.drain(left.compareTo(least) < 0 ? least : left);
                entries.remove(project, entry);
            }
        }
    }

    /**
     * Reads a project's record whether or not the project is open: one open already stays as it is,
     * any other is opened for the read alone and closed after it.
     *
     * @param project the project
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     * @param reads what is read of it, waiting for no writer
     * @param <T> what it answers
     * @return the answer
     * @throws RuntimeException when the record cannot be read
     */
    <T> T read(
            final String project,
            final String repository,
            final @Nullable String branch,
            final java.util.function.Function<WorkRun.Record, T> reads) {
        synchronized (gate(project)) {
            final Entry existing = entries.get(project);
            if (existing != null) {
                return reads.apply(existing);
            }
            final WorkRun.Record opened = open(project, repository, branch);
            try {
                return reads.apply(opened);
            } finally {
                forget(project);
            }
        }
    }

    /** Where the tracker keeps the saves of the same projects, for a registry made from this. */
    ProjectFiles files() {
        return trackerFiles;
    }

    /** Whether a caller holds the writer lock of an open project's record. */
    boolean held(final String project) {
        final Entry entry = entries.get(project);
        return entry != null && entry.writers.held();
    }

    /** Whether a call waits for a save in flight of an open project's record to end. */
    boolean awaitsSave(final String project) {
        final Entry entry = entries.get(project);
        if (entry == null) {
            return false;
        }
        entry.mutex.lock();
        try {
            return entry.mutex.hasWaiters(entry.marksEnded);
        } finally {
            entry.mutex.unlock();
        }
    }

    /** Whether a thread waits for the writer lock of an open project's record. */
    boolean awaited(final String project, final Thread thread) {
        final Entry entry = entries.get(project);
        return entry != null && entry.writers.awaitedBy(thread);
    }

    /**
     * Begins the planner's stop: from now on all closes share the time given, whatever else of the
     * stop runs before them. A second call changes nothing.
     *
     * @param within the time for every close in all
     */
    synchronized void ending(final Duration within) {
        if (endsAt == null) {
            endsAt = System.nanoTime() + within.toNanos();
        }
    }

    /**
     * How long a close waits for a save in flight: in a stop, at most what is left of its time.
     *
     * @return the bound
     */
    Duration drainBound() {
        final @Nullable Long end = endsAt;
        if (end == null) {
            return drain;
        }
        final Duration left = Duration.ofNanos(Math.max(0, end - System.nanoTime()));
        return left.compareTo(drain) < 0 ? left : drain;
    }

    /** What a close leaves its record at least: in a stop, what is left of the records' part. */
    private Duration leastOfRecord() {
        final Duration part = drain.dividedBy(RECORDS_PART);
        final @Nullable Long end = endsAt;
        if (end == null) {
            return part;
        }
        final Duration left =
                Duration.ofNanos(Math.max(0, end + part.toNanos() - System.nanoTime()));
        return left.compareTo(part) < 0 ? left : part;
    }

    /** Closes this service's own records, each as {@link #forget} does; one left is logged. */
    @Override
    public void close() {
        for (final String project : List.copyOf(entries.keySet())) {
            try {
                forget(project);
            } catch (final WorkRefusal refused) {
                LOG.warn(
                        "The work record of project {} is left to the planner's end: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(refused.getMessage())));
            }
        }
        trackerFiles.close();
    }

    private Object gate(final String project) {
        return gates.computeIfAbsent(project, any -> new Object());
    }

    /** Refuses the record with the reason in words, every local path relative to its base. */
    WorkRefusal unavailable(final String project, final String why) {
        final String reason = paths.relative(why);
        LOG.warn(
                "The work record of project {} is unavailable: {}",
                LogText.of(project),
                LogText.of(reason));
        return WorkRefusal.recordUnavailable(project, reason);
    }

    /** Refuses the record for a failed step, with the check's or the system's own words. */
    WorkRefusal unavailable(final String project, final String step, final Exception failed) {
        final String words = failed.getMessage();
        return unavailable(
                project,
                step
                        + ": "
                        + (words == null || words.isBlank()
                                ? failed.getClass().getSimpleName()
                                : words));
    }

    /**
     * A save's mark on a record, between the step that marks and the step that records its outcome;
     * made only by its own record and ended at most once.
     */
    public static final class Mark implements WorkRun.Mark {
        private final Object owner;
        private final String id;

        /** Whether the mark still stands; read and changed only under its record's mutex. */
        private boolean open = true;

        private Mark(final Object owner, final String id) {
            this.owner = owner;
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }
    }

    /**
     * One project's record. Two locks guard it, always taken in this order: {@code writers} keeps a
     * caller of {@link #locked} alone across its whole work, and {@code mutex} is held only while
     * the record in memory changes and its file is written and synced. The short steps ({@link
     * #mark}, {@link #outcome}, {@link #abandon}) take the mutex alone, so they are answered while
     * a caller of {@code locked} works.
     */
    final class Entry implements WorkRun.Record, WorkRun.Session {
        private final String project;
        private final String repository;
        private final @Nullable String branch;
        private final RecordLock writers = new RecordLock();
        private final ReentrantLock mutex = new ReentrantLock();

        /** Signalled under the mutex whenever a mark ends, for a close waiting on the marks. */
        private final java.util.concurrent.locks.Condition marksEnded = mutex.newCondition();

        /** The marks of the saves in flight, by their ids; guarded by the mutex. */
        private final Map<String, Mark> marks = new java.util.HashMap<>();

        /**
         * The generation the caller holding {@code writers} last saw written, set when it enters
         * and on each of its writes; a write after a step changed the record is refused. Guarded by
         * {@code writers}.
         */
        private @Nullable Snapshot expected;

        private final RecordFile file;
        private final RecordCodec codec;
        private final PlanResultCodec resultCodec = new PlanResultCodec();
        private org.fuin.porelo.planner.store.@Nullable PlanResults results;

        /**
         * The journal of each plan by its id, each in its own folder {@code plans/<id>} of a
         * durable record, in memory for a record in memory; its events are numbered and committed
         * under the mutex.
         */
        private final Map<String, PlanJournal> journals = new java.util.LinkedHashMap<>();

        /** Whether the record's last write failed, so that it may or may not stand; mutex. */
        private boolean unsure;

        /**
         * The generation last written, a save's pending mark included: read from the disk once, at
         * open, and replaced only once a write is in place and synced, so it never runs ahead of
         * the disk.
         */
        private volatile Snapshot stored = new Snapshot(0, Map.of());

        /**
         * The last generation read or written with no save in flight, answered to readers from
         * memory: no other writer reaches the record while this entry holds its lock file.
         */
        private volatile @Nullable Snapshot settled;

        /** Set once the record's file guard is let go: nothing is answered any more. */
        private volatile boolean closed;

        /** Set when closing begins: new saves are refused, readers still answered. */
        private volatile boolean closing;

        /** Set when a plan's event was written and not yet told; told outside both locks. */
        private final java.util.concurrent.atomic.AtomicBoolean planToTell =
                new java.util.concurrent.atomic.AtomicBoolean();

        private Entry(
                final String project, final String repository, final @Nullable String branch) {
            this.project = project;
            this.repository = repository;
            this.branch = branch;
            this.file = new RecordFile(WorkRecord.this, project, environment, base, files, replace);
            this.codec = new RecordCodec(WorkRecord.this, project, repository, branch);
        }

        /**
         * Keeps the caller alone among the callers of this method across its whole work; the record
         * itself is locked only while its {@link #write} changes it.
         */
        @Override
        public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
            return locked(action, null);
        }

        /**
         * Runs the action only when the writer lock is free this instant, and never waits for it. A
         * closed or closing record refuses as {@link #locked} does.
         */
        @Override
        public <T extends @Nullable Object> boolean tryLocked(final WorkRun.Action<T> action) {
            final boolean[] declined = {false};
            locked(action, declined);
            return !declined[0];
        }

        /**
         * Takes the writer lock and runs the action; with {@code declined} given it does not wait
         * for the lock but sets the flag and runs nothing when another call holds it.
         */
        @SuppressWarnings("NullAway") // a declined try answers nothing the caller reads
        private <T extends @Nullable Object> T locked(
                final WorkRun.Action<T> action, final boolean @Nullable [] declined) {
            final long started = nanos.getAsLong();
            final String caller =
                    StackWalker.getInstance()
                            .walk(
                                    frames ->
                                            frames.skip(1)
                                                    .map(StackWalker.StackFrame::getMethodName)
                                                    // Whoever asked for the lock, not its own door.
                                                    .filter(
                                                            name ->
                                                                    !name.equals("locked")
                                                                            && !name.equals(
                                                                                    "tryLocked"))
                                                    .findFirst()
                                                    .orElse("unknown"));
            final CallTimes times = CallTimes.open(caller, nanos);
            // The call's writes ask Porelo's helper once for what is not held across calls.
            final CallHold hold = CallHold.open(nanos);
            boolean counted = false;
            boolean stood = false;
            try {
                // A call within a save takes the lock it holds; any other is refused once closing
                // begins, and the close ends every wait, so none waits for a save that closing gave
                // up on.
                final boolean within = writers.heldByMe();
                // An interrupted call is refused by the wait, also where the lock is free.
                final boolean free =
                        (within || declined != null || !Thread.currentThread().isInterrupted())
                                && writers.takeNow();
                stood =
                        !free
                                && declined == null
                                && !closing
                                && !closed
                                && !Thread.currentThread().isInterrupted();
                if (!free && (declined != null || !enter())) {
                    if (declined != null && !closing && !closed) {
                        declined[0] = true;
                        counted = true;
                        return null;
                    }
                    toldWait(caller, started, false);
                    throw closedRefusal();
                }
                boolean taken = false;
                try {
                    if (closed || !within && closing) {
                        throw closedRefusal();
                    }
                    taken = true;
                    toldWait(caller, started, true);
                    final long waited = nanos.getAsLong() - started;
                    if (stood) {
                        CallTimes.waited("the work record", waited);
                    }
                    counted = true;
                    // After a long wait the call takes its own copies anew from what is held across
                    // calls, which may be no fresher than its bound.
                    CallHold.waited(waited);
                    if (!within) {
                        expected = stored;
                    }
                    return action.apply(this);
                } finally {
                    if (!taken) {
                        // A wait that ends refused is the one a person most needs explained.
                        toldWait(caller, started, false);
                    }
                    if (!within) {
                        expected = null;
                    }
                    writers.release();
                    if (!within) {
                        tellPlan();
                    }
                }
            } finally {
                if (stood && !counted) {
                    // A wait that ended refused, closed or interrupted was a wait all the same.
                    CallTimes.waited("the work record", nanos.getAsLong() - started);
                }
                if (hold != null) {
                    hold.close();
                }
                told(times);
            }
        }

        /** Waits for the writer lock, or answers false once the record is closing. */
        private boolean enter() {
            try {
                return writers.take();
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable(
                        project, "The wait for the work record of " + project + " was stopped.");
            }
        }

        private WorkRefusal closedRefusal() {
            return unavailable(project, "The work record of " + project + " was closed.");
        }

        /**
         * Refuses new saves, waits at most {@code bound} in all for the caller of {@link #locked}
         * and every mark in flight to end and be recorded, and only then lets go of the file guard;
         * the locks are taken in their one order, {@code writers} then {@code mutex}.
         */
        private void drain(final Duration bound) {
            closing = true;
            writers.close();
            final long deadline = System.nanoTime() + bound.toNanos();
            try {
                if (!writers.takeToClose(bound.toNanos())) {
                    throw notEnded(bound);
                }
                try {
                    if (!mutex.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        throw notEnded(bound);
                    }
                    try {
                        while (!marks.isEmpty()) {
                            final long left = deadline - System.nanoTime();
                            if (left <= 0) {
                                throw notEnded(bound);
                            }
                            marksEnded.awaitNanos(left);
                        }
                        release();
                    } finally {
                        mutex.unlock();
                    }
                } finally {
                    writers.release();
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable(project, "The wait for a save of " + project + " was stopped.");
            }
        }

        private WorkRefusal notEnded(final Duration bound) {
            return unavailable(
                    project,
                    "A save of "
                            + project
                            + " did not end within "
                            + Seconds.of(bound)
                            + " s; the project was not given anew.");
        }

        /**
         * Marks a save in flight: applies {@code change} to the record as it now stands, under the
         * mutex alone, and writes and syncs the result as the next generation.
         *
         * @param id the save's own id, not blank and not the id of another mark in flight
         * @param change what the mark changes; it reads only the record it is given, touches only
         *     its own run or result, and refuses with {@code RunChanged} when that run changed
         *     since the save judged it
         * @return the mark, for its outcome
         */
        @Override
        public Mark mark(final String id, final java.util.function.UnaryOperator<Snapshot> change) {
            if (id.isBlank()) {
                throw new IllegalArgumentException("A mark needs an id");
            }
            mutex.lock();
            try {
                if (closing || closed) {
                    throw closedRefusal();
                }
                if (marks.containsKey(id)) {
                    throw new IllegalArgumentException("A mark with this id is in flight");
                }
                writeNext(change);
                final Mark mark = new Mark(this, id);
                marks.put(id, mark);
                return mark;
            } finally {
                mutex.unlock();
                tellPlanUnlocked();
            }
        }

        /**
         * Records a save's outcome: applies {@code change} to the record as it now stands, under
         * the mutex alone, writes and syncs the result as the next generation, and ends the mark. A
         * mark already ended changes nothing; a write that fails leaves the mark standing and the
         * record as it was, for the repair at the next open.
         *
         * @param mark the save's mark
         * @param change what the outcome changes, as for {@link #mark}
         * @return the record as it now stands
         */
        @Override
        public Snapshot outcome(
                final WorkRun.Mark given, final java.util.function.UnaryOperator<Snapshot> change) {
            final Mark mark = ownMark(given);
            mutex.lock();
            try {
                if (!mark.open) {
                    return stored;
                }
                writeNext(change);
                end(mark);
                return stored;
            } finally {
                mutex.unlock();
                tellPlanUnlocked();
            }
        }

        /**
         * Ends a mark with nothing written, for a save refused before it reached the store; its
         * pending mark stays in the record for the repair at the next open. A mark already ended
         * changes nothing.
         *
         * @param mark the save's mark
         */
        @Override
        public void abandon(final WorkRun.Mark given) {
            final Mark mark = ownMark(given);
            mutex.lock();
            try {
                if (mark.open) {
                    end(mark);
                }
            } finally {
                mutex.unlock();
            }
        }

        private Mark ownMark(final WorkRun.Mark given) {
            if (!(given instanceof Mark mark) || mark.owner != this) {
                throw new IllegalArgumentException("The mark is another record's");
            }
            return mark;
        }

        /**
         * Waits, at most the record's bound for a close, until no mark of that id stands; answered
         * at once when none does.
         */
        @Override
        public boolean awaitEnded(final String id) {
            final long deadline = System.nanoTime() + drain.toNanos();
            final long started = nanos.getAsLong();
            boolean stood = false;
            mutex.lock();
            try {
                while (marks.containsKey(id)) {
                    stood = true;
                    final long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return false;
                    }
                    marksEnded.awaitNanos(left);
                }
                return true;
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable(project, "The wait for a save of " + project + " was stopped.");
            } finally {
                mutex.unlock();
                if (stood) {
                    // The wait for a save in flight is a lock's, ended or not.
                    CallTimes.waited("a save in flight", nanos.getAsLong() - started);
                }
            }
        }

        /** Ends an open mark; under the mutex. */
        private void end(final Mark mark) {
            mark.open = false;
            marks.remove(mark.id);
            marksEnded.signalAll();
        }

        /** Writes the next generation of the record as it stands, changed; under the mutex. */
        private void writeNext(final java.util.function.UnaryOperator<Snapshot> change) {
            final Snapshot now = stored;
            final Snapshot changed = change.apply(now);
            final Snapshot next =
                    withEvents(
                            changed.withGeneration(Math.addExact(now.generation(), 1)),
                            events(now, now, changed.planEvents()));
            preflight(next);
            store(next);
        }

        /** Says where a call that wrote or reached the tracker spent its time, once it ended. */
        private void told(final @Nullable CallTimes times) {
            if (times == null) {
                return;
            }
            final String line = times.end();
            if (line != null) {
                LOG.info("Work record call {} of project {}", line, LogText.of(project));
            }
        }

        private void toldWait(final String caller, final long started, final boolean taken) {
            final long waited = nanos.getAsLong() - started;
            if (waited > TOLD_WAIT) {
                LOG.info(
                        "Work record call {} of project {} waited {} ms for the writer lock and {}",
                        caller,
                        LogText.of(project),
                        TimeUnit.NANOSECONDS.toMillis(waited),
                        taken ? "took it" : "was refused");
            }
        }

        /**
         * Answers the last settled generation from memory, without the lock, the disk or a check of
         * the directories; a save's own pending mark is never answered, so a reader does not take
         * the save in flight for its end.
         */
        @Override
        public Snapshot latest() {
            if (closed) {
                throw unavailable(project, "The work record of " + project + " was closed.");
            }
            if (memory) {
                return stored;
            }
            final Snapshot held = settled;
            return held != null ? held : stored;
        }

        /**
         * Answers the last written generation from memory as {@link #latest} does, with the marks
         * of the saves in flight, for a caller that must not pass one of them.
         */
        @Override
        public Snapshot standing() {
            if (closed) {
                throw unavailable(project, "The work record of " + project + " was closed.");
            }
            return stored;
        }

        /**
         * Reads the record from the disk, once, when it opens; a record of another repository or
         * branch is held as empty and replaced on the disk by the first write. A record that cannot
         * be read lets the file guard go again, so the project can be opened once it is mended.
         */
        private void load() {
            try {
                dropSinglePlan();
                final Document doc = readDocument();
                final Map<String, List<PlanStore.Line>> pending =
                        doc == null ? Map.of() : doc.planEvents();
                // Each plan's journal is opened once, with the events the record holds pending
                // for it; pending events of a record about to be cleared for another source are
                // appended first, so a change of the source loses none.
                final java.util.Set<String> ids = new java.util.TreeSet<>(listedPlans());
                ids.addAll(pending.keySet());
                final Map<String, List<PlanStore.Line>> left = new java.util.LinkedHashMap<>();
                mutex.lock();
                try {
                    for (final String id : ids) {
                        final List<PlanStore.Line> lines = pending.getOrDefault(id, List.of());
                        final PlanJournal opened = journal(id, lines);
                        final List<PlanStore.Line> waiting = opened.stillPending(lines);
                        if (!waiting.isEmpty()) {
                            left.put(id, waiting);
                        }
                    }
                } finally {
                    mutex.unlock();
                }
                final Snapshot read =
                        doc == null || !matches(doc)
                                ? new Snapshot(0, Map.of())
                                : RecordCodec.snapshot(doc);
                stored = read.withPlanEvents(left);
                settle(stored);
            } catch (final RuntimeException | Error failed) {
                try {
                    release();
                } catch (final RuntimeException released) {
                    failed.addSuppressed(released);
                }
                throw failed;
            }
        }

        /**
         * The ids of the plans kept in the folder {@code plans}; an entry that names no plan is
         * refused as the record being unavailable, never passed over.
         */
        private List<String> listedPlans() {
            // A project that never had a plan has no folder of them, and costs no check of one.
            if (!Files.exists(
                    file.opened().resolve(PLANS), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return List.of();
            }
            final Path directory = planDirectory(List.of(PLANS));
            final List<String> ids = new java.util.ArrayList<>();
            try (var listed = Files.newDirectoryStream(directory)) {
                for (final Path path : listed) {
                    final String name = path.getFileName().toString();
                    if (!PlanIds.valid(name)
                            || !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw unavailable(
                                project,
                                "The plans folder of "
                                        + project
                                        + " holds an entry that is no plan's folder: "
                                        + LogText.of(name));
                    }
                    ids.add(name);
                }
            } catch (final IOException failed) {
                throw unavailable(project, "The plans cannot be listed", failed);
            }
            return ids;
        }

        /** Holds a whole record in memory, taking both locks in their order. */
        private void start(final Snapshot record) {
            if (!writers.takeNow()) {
                throw closedRefusal();
            }
            try {
                mutex.lock();
                try {
                    stored = record;
                    settle(record);
                } finally {
                    mutex.unlock();
                }
            } finally {
                writers.release();
            }
        }

        /** Answers the generation held in memory, read from the disk once, at open. */
        @Override
        public Snapshot read() {
            return stored;
        }

        /**
         * Keeps a generation for readers: every run as written, but a run whose save's pending mark
         * stands in it as it was last settled, so one save in flight holds back no other run.
         */
        private Snapshot settle(final Snapshot snapshot) {
            final Snapshot held = settled;
            final Map<String, Run> runs = new java.util.LinkedHashMap<>();
            snapshot.runs()
                    .forEach(
                            (story, run) -> {
                                final Run before = held == null ? null : held.runs().get(story);
                                if (run.pending() == null) {
                                    runs.put(story, run);
                                } else if (before != null) {
                                    runs.put(story, before);
                                }
                            });
            settled = snapshot.withRuns(snapshot.generation(), runs);
            return snapshot;
        }

        /**
         * The stored record, or null for none. A run of no plan is kept under either installation:
         * a Start on a story enters no plan.
         */
        private @Nullable Document readDocument() {
            final byte[] bytes = file.recorded();
            if (bytes == null) {
                return null;
            }
            return codec.document(codec.tree(bytes));
        }

        /**
         * Deletes the one plan a project kept before each plan had a folder of its own, its file
         * and its log's segments beside the work record: nothing is kept compatible with it, and
         * none of its runs names a plan to give it to.
         */
        private void dropSinglePlan() {
            boolean dropped = false;
            try (var listed = Files.newDirectoryStream(file.opened())) {
                for (final Path path : listed) {
                    final String name = path.getFileName().toString();
                    if (name.equals("plan.json") || name.matches("events-[0-9]+\\.jsonl")) {
                        files.requireOwnFile(path, true);
                        Files.delete(path);
                        dropped = true;
                    }
                }
                if (dropped) {
                    forceDirectory(file.opened());
                    LOG.info(
                            "The single plan of project {} was dropped for plans kept one folder"
                                    + " each",
                            LogText.of(project));
                }
            } catch (final IOException | IllegalStateException failed) {
                throw unavailable(project, "The single plan cannot be dropped", failed);
            }
        }

        /**
         * A folder below the record's, {@code plans} or a plan's own in it, made or checked as the
         * account's alone in one walk.
         */
        private Path planDirectory(final List<String> steps) {
            try {
                return files.directories(file.opened(), true, PrivateFiles.Kind.STATE, steps);
            } catch (final IllegalStateException refused) {
                throw unavailable(project, "The plans folder is not the planner's own", refused);
            }
        }

        /** Forces a directory's entries to the disk. */
        private void forceDirectory(final Path directory) throws IOException {
            try (var channel =
                    java.nio.channels.FileChannel.open(
                            directory,
                            java.nio.file.StandardOpenOption.READ,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        }

        private boolean matches(final Document doc) {
            return repository.equals(doc.repository())
                    && java.util.Objects.equals(branch, doc.branch());
        }

        /**
         * Reserves enough capacity for every outstanding end, so cancellation cannot fill the
         * record.
         */
        @Override
        public void preflight(final Snapshot snapshot) {
            final byte[] bytes = codec.bytes(snapshot);
            final long outstanding =
                    snapshot.runs().values().stream()
                            .flatMap(r -> r.offers().stream())
                            .filter(
                                    o ->
                                            o.status().equals("OFFERED")
                                                    || o.status().equals("STARTED"))
                            .count();
            // A stop or refusal can add attention to every issue without releasing another task.
            final long attentionReserve =
                    65536L
                            + snapshot.runs().values().stream()
                                            .mapToLong(run -> run.issues().size())
                                            .sum()
                                    * 64;
            final long endReserve = Math.min(outstanding, MOST_RESERVED) * END_RESERVE;
            if (bytes.length + attentionReserve + endReserve > MOST_RECORD) {
                throw WorkRefusal.recordUnavailable(project, "The work record is full.");
            }
            try {
                for (final Run run : snapshot.runs().values()) {
                    final var offers =
                            run.offers().stream()
                                    .filter(o -> o.status().equals("OFFERED"))
                                    .map(o -> new Offered(o.id(), o.arguments()))
                                    .toList();
                    // A person's issue answers within the same reserve, so the bound needs no
                    // board.
                    final var answer =
                            new TaskEventReply(
                                    "",
                                    WorkAnswers.knownWork(run, issue -> false),
                                    // Measures alone, with no board to read the keys from.
                                    WorkAnswers.starts(
                                            offers,
                                            run.places(),
                                            snapshot.builds(),
                                            RepositoryKeys.SAME));
                    // Revision changes and cancellation must fit beside the work answer.
                    if (AnswerJson.write(answer)
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                            .length
                                    + END_RESERVE
                            > MOST_ANSWER) {
                        throw WorkRefusal.recordUnavailable(project, "The work record is full.");
                    }
                }
            } catch (final JacksonException failed) {
                throw unavailable(project, "The work record cannot be written as JSON.");
            } catch (final IllegalStateException unservable) {
                // An offer no start order can be made of must not be saved as if it could start.
                throw unavailable(
                        project,
                        "The work record holds an offer that cannot be started: "
                                + unservable.getMessage());
            }
        }

        /** Checks the complete reading envelope, including the store's current issue fields. */
        @Override
        public void preflightIssue(final Snapshot snapshot, final Board board, final String issue) {
            preflight(snapshot);
            BoardHolds.unlessFree(board, issue, "", "");
            final var found = board.issue(issue).orElseThrow();
            try {
                for (final Run run : snapshot.runs().values()) {
                    if (!run.issues().containsKey(issue)) {
                        continue;
                    }
                    final var offers =
                            run.offers().stream()
                                    .filter(o -> o.status().equals("OFFERED"))
                                    .map(o -> new Offered(o.id(), o.arguments()))
                                    .toList();
                    final var answer =
                            new ReadingReply(
                                    BoardViews.issue(
                                            found,
                                            org.fuin.porelo.planner.core.MinutesLeft.of(board)),
                                    // Every start it may serve, a bound of what it answers.
                                    WorkAnswers.knownWork(
                                            run, each -> WorkAnswers.manual(board, each)),
                                    board.revision().value(),
                                    WorkAnswers.starts(
                                            offers,
                                            run.places(),
                                            snapshot.builds(),
                                            RepositoryKeys.of(board)));
                    if (AnswerJson.write(answer)
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                            .length
                                    + 65536
                            > MOST_ANSWER) {
                        throw WorkRefusal.recordUnavailable(project, "The work record is full.");
                    }
                }
            } catch (final JacksonException failed) {
                throw unavailable(project, "The work record cannot be written as JSON.");
            } catch (final IllegalStateException unservable) {
                // An offer no start order can be made of must not be saved as if it could start.
                throw unavailable(
                        project,
                        "The work record holds an offer that cannot be started: "
                                + unservable.getMessage());
            }
        }

        /**
         * Flushes a new private sibling, atomically replaces the record and syncs its directory,
         * under the mutex. When a step changed the record since this caller of {@link #locked}
         * entered or last wrote, the caller's own changes are laid onto the record as it now
         * stands; refused with {@code RunChanged} only when the step changed a story's run, or an
         * offer's result, that the caller's write changes too.
         */
        @Override
        public void write(final Snapshot snapshot) {
            final boolean writer = writers.heldByMe();
            mutex.lock();
            try {
                final Snapshot seen = expected;
                final Snapshot now = stored;
                final Snapshot written =
                        writer && seen != null && seen != now
                                ? laid(seen, now, snapshot)
                                : snapshot;
                store(
                        withEvents(
                                written, events(writer ? seen : null, now, snapshot.planEvents())));
                if (writer) {
                    // The caller builds its next write from this one, so what it saw is this one,
                    // not the merged record, and the next write is laid onto the record again.
                    expected = snapshot;
                }
            } finally {
                mutex.unlock();
                tellPlanUnlocked();
            }
        }

        /** The snapshot itself when its events stay, so a writer still knows its own write. */
        private static Snapshot withEvents(
                final Snapshot snapshot, final Map<String, List<PlanStore.Line>> events) {
            return snapshot.planEvents().equals(events)
                    ? snapshot
                    : snapshot.withPlanEvents(events);
        }

        /**
         * The plan's events a write carries: those pending in the record as it now stands, and the
         * caller's new ones; a new one the caller already carried in its last write is not new.
         */
        private Map<String, List<PlanStore.Line>> events(
                final @Nullable Snapshot seen,
                final Snapshot now,
                final Map<String, List<PlanStore.Line>> carried) {
            final Map<String, List<PlanStore.Line>> events =
                    new java.util.LinkedHashMap<>(now.planEvents());
            carried.forEach(
                    (id, lines) -> {
                        final List<PlanStore.Line> merged =
                                new java.util.ArrayList<>(events.getOrDefault(id, List.of()));
                        final List<PlanStore.Line> before =
                                new java.util.ArrayList<>(
                                        seen == null
                                                ? List.of()
                                                : seen.planEvents().getOrDefault(id, List.of()));
                        for (final PlanStore.Line line : lines) {
                            if (!line.unnumbered() || !before.remove(line)) {
                                merged.add(line);
                            }
                        }
                        if (!merged.isEmpty()) {
                            events.put(id, merged);
                        }
                    });
            return events;
        }

        /** The caller's changes since {@code seen} laid onto the record as it now stands. */
        private Snapshot laid(final Snapshot seen, final Snapshot now, final Snapshot written) {
            return new Snapshot(
                    Math.max(written.generation(), Math.addExact(now.generation(), 1)),
                    laid(seen.runs(), now.runs(), written.runs(), true),
                    laid(seen.results(), now.results(), written.results(), false),
                    written.planEvents(),
                    laid(seen.markings(), now.markings(), written.markings(), false),
                    MovesRead.merged(now.moves(), seen.moves(), written.moves()),
                    laid(seen.builds(), now.builds(), written.builds(), false),
                    laid(seen.refusedStarts(), now.refusedStarts(), written.refusedStarts(), false),
                    laid(seen.deputy(), now.deputy(), written.deputy(), false),
                    laidPlanTasks(seen.deputies(), now.deputies(), written.deputies()),
                    laidPlanTasks(seen.assistants(), now.assistants(), written.assistants()),
                    laid(seen.reported(), now.reported(), written.reported(), false),
                    laid(seen.splits(), now.splits(), written.splits(), false),
                    laid(
                            seen.boardAssistants(),
                            now.boardAssistants(),
                            written.boardAssistants(),
                            false));
        }

        /**
         * One kind of standing tasks with the caller's changes laid on; none of their acts is lost.
         */
        private static Map<String, PlanDeputy> laidPlanTasks(
                final Map<String, PlanDeputy> seen,
                final Map<String, PlanDeputy> now,
                final Map<String, PlanDeputy> written) {
            final Map<String, PlanDeputy> laid = new java.util.LinkedHashMap<>(now);
            written.forEach(
                    (plan, mine) ->
                            laid.put(
                                    plan,
                                    mine.laidOn(
                                            seen.getOrDefault(plan, PlanDeputy.NONE),
                                            now.getOrDefault(plan, PlanDeputy.NONE))));
            return org.fuin.porelo.planner.core.deputy.DeputyRecord.bounded(laid);
        }

        /**
         * One part of the record with the caller's changes laid on: an entry the caller left as it
         * saw it, or wrote as it now stands, keeps what stands now.
         */
        private <V> Map<String, V> laid(
                final Map<String, V> seen,
                final Map<String, V> now,
                final Map<String, V> written,
                final boolean runs) {
            final Map<String, V> laid = new java.util.LinkedHashMap<>(now);
            final java.util.TreeSet<String> keys = new java.util.TreeSet<>(seen.keySet());
            keys.addAll(written.keySet());
            for (final String key : keys) {
                final V mine = written.get(key);
                if (java.util.Objects.equals(mine, seen.get(key))
                        || java.util.Objects.equals(mine, now.get(key))) {
                    continue;
                }
                if (!java.util.Objects.equals(seen.get(key), now.get(key))) {
                    throw WorkRefusal.runChanged(
                            runs ? key : project,
                            "The work record changed while this change was judged.");
                }
                if (mine == null) {
                    laid.remove(key);
                } else {
                    laid.put(key, mine);
                }
            }
            return laid;
        }

        /**
         * Tells the listener once of the plans' events written since it was last told; outside both
         * locks, so the listener never holds up the record.
         */
        private void tellPlan() {
            if (planToTell.getAndSet(false)) {
                try {
                    planWritten.accept(project);
                } catch (final RuntimeException e) {
                    LOG.warn(
                            "A plan's change of project {} was not told: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(e.getMessage())));
                }
            }
        }

        /**
         * Tells the listener after a step that let go of the mutex, unless this thread still holds
         * {@code writers}, whose release tells it.
         */
        private void tellPlanUnlocked() {
            if (!writers.heldByMe()) {
                tellPlan();
            }
        }

        /** Writes the record and holds it; under the mutex. */
        private void store(final Snapshot given) {
            final Map<String, List<PlanStore.Line>> before = stored.planEvents();
            final Map<String, List<PlanStore.Line>> numbered = new java.util.LinkedHashMap<>();
            given.planEvents()
                    .forEach((id, lines) -> numbered.put(id, journalOf(id).number(lines)));
            final Snapshot snapshot = withEvents(given, numbered);
            final byte[] bytes = codec.bytes(snapshot);
            if (!memory) {
                try {
                    file.write(bytes);
                } catch (final RuntimeException | Error failed) {
                    // The record may stand on the disk with its events or not: no revision is
                    // given away until a write is known to stand.
                    unsure = true;
                    throw failed;
                }
                unsure = false;
            }
            // Only a generation in place and synced is held, so a failed write leaves memory at
            // the last one on the disk.
            stored = snapshot;
            // A plan's new event stands: told once the locks are let go.
            if (!given.planEvents().isEmpty() && !given.planEvents().equals(before)) {
                planToTell.set(true);
            }
            final Map<String, List<PlanStore.Line>> pending = new java.util.LinkedHashMap<>();
            snapshot.planEvents()
                    .forEach(
                            (id, lines) -> {
                                final PlanJournal plan = journalOf(id);
                                try {
                                    plan.committed(lines);
                                } catch (final PlanStore.Unavailable held) {
                                    if (!PlanStore.Unavailable.toldAtOpening(held)) {
                                        LOG.warn(
                                                "The events of plan {} of project {} wait in the work record: {}",
                                                LogText.of(id),
                                                LogText.of(project),
                                                LogText.of(String.valueOf(held.getMessage())));
                                    }
                                }
                                final List<PlanStore.Line> left = plan.stillPending(lines);
                                if (!left.isEmpty()) {
                                    pending.put(id, left);
                                }
                            });
            stored = withEvents(snapshot, pending);
            if (!memory) {
                settle(stored);
            }
        }

        /**
         * The journal of one plan; refused only once the record is closed, so a save that closing
         * waits for still writes its plan's events. A plan the record keeps no journal of reads as
         * an empty one that is neither kept nor given a folder: only a write that stands, or a
         * change of the plan alone the record takes, makes a plan's folder.
         */
        @Override
        public PlanJournal plan(final String id) {
            if (!PlanIds.valid(id)) {
                throw new IllegalArgumentException("A plan's id is 1 to 64 of a-z, 0-9 and -.");
            }
            mutex.lock();
            try {
                if (closed) {
                    throw closedRefusal();
                }
                final PlanJournal kept = journals.get(id);
                if (kept != null) {
                    return kept;
                }
            } finally {
                mutex.unlock();
            }
            final PlanJournal none =
                    new PlanJournal(
                            new org.fuin.porelo.planner.core.plan.MemoryPlanStore(),
                            new PlanFileCodec(),
                            PlanStore.Retention.DEFAULT,
                            java.time.Clock.systemUTC());
            none.open(List.of());
            return none;
        }

        /**
         * The project's results, opened on first use; under the mutex. A damaged file refuses each
         * use of it, a start, a draft's picture and an ending's result, never the record itself.
         */
        private org.fuin.porelo.planner.store.PlanResults results() {
            final org.fuin.porelo.planner.store.PlanResults kept = results;
            if (kept != null) {
                return kept;
            }
            final org.fuin.porelo.planner.store.PlanResults made =
                    memory
                            ? new org.fuin.porelo.planner.core.plan.MemoryPlanResults(
                                    resultCodec::key)
                            : new org.fuin.porelo.planner.store.files.FilePlanResults(
                                    file.opened(), files, resultCodec::key);
            results = made;
            return made;
        }

        /** The journal of one plan, opened and kept on its first use; under the mutex. */
        private PlanJournal journalOf(final String id) {
            final PlanJournal kept = journals.get(id);
            return kept != null ? kept : journal(id, List.of());
        }

        /**
         * Opens a plan's journal with the events the record holds pending for it and keeps it;
         * under the mutex. A journal whose files are damaged is kept all the same, refusing until
         * it is opened again, which is told.
         */
        private PlanJournal journal(final String id, final List<PlanStore.Line> pending) {
            final PlanStore store;
            if (memory) {
                store = new org.fuin.porelo.planner.core.plan.MemoryPlanStore();
            } else {
                // One check of the folders, once per plan and start, never per operation.
                final Path directory = planDirectory(List.of(PLANS, id));
                final Path parent = file.opened().resolve(PLANS);
                try {
                    // The new folder's entries stand before any event of it can leave the record.
                    forceDirectory(directory);
                    forceDirectory(parent);
                    forceDirectory(file.opened());
                } catch (final IOException failed) {
                    throw unavailable(project, "The plan's folder cannot be synced", failed);
                }
                store = new FilePlanStore(directory, files);
            }
            final PlanJournal opened =
                    new PlanJournal(
                            store,
                            new PlanFileCodec(),
                            PlanStore.Retention.DEFAULT,
                            java.time.Clock.systemUTC(),
                            resultCodec.journal(this::results));
            try {
                opened.open(pending);
            } catch (final PlanStore.Unavailable damaged) {
                LOG.warn(
                        "The plan {} of project {} is unavailable: {}",
                        LogText.of(id),
                        LogText.of(project),
                        LogText.of(String.valueOf(damaged.getMessage())));
            }
            journals.put(id, opened);
            return opened;
        }

        @Override
        public java.util.Set<String> planIds() {
            mutex.lock();
            try {
                return java.util.Set.copyOf(journals.keySet());
            } finally {
                mutex.unlock();
            }
        }

        /** Refuses a change of a plan that cannot stand now; under the mutex. */
        private void requirePlanWritable(final String id) {
            if (!PlanIds.valid(id)) {
                throw new IllegalArgumentException("A plan's id is 1 to 64 of a-z, 0-9 and -.");
            }
            if (closing || closed) {
                throw closedRefusal();
            }
            if (unsure) {
                throw new PlanStore.Unavailable(
                        "The work record's last write is not known to stand; the plan waits"
                                + " for its next write");
            }
        }

        /** Replaces what is kept beside a plan under the mutex, so no event of it is lost. */
        @Override
        public void rewritePlan(
                final String id, final java.util.function.UnaryOperator<byte[]> change) {
            mutex.lock();
            try {
                requirePlanWritable(id);
                // Never opened here: a plan the record does not know gets no folder by this.
                final PlanJournal plan = journals.get(id);
                if (plan == null) {
                    throw new PlanStore.Unavailable("The plan has no file yet.");
                }
                plan.rewrite(change);
            } finally {
                mutex.unlock();
            }
        }

        /** Commits a change of the plan alone under the mutex, so no write shares its revision. */
        @Override
        public List<PlanStore.Line> commitPlanLines(
                final String id, final java.util.function.LongFunction<List<String>> lines) {
            mutex.lock();
            try {
                requirePlanWritable(id);
                final PlanJournal plan = journalOf(id);
                final List<PlanStore.Line> pending =
                        stored.planEvents().getOrDefault(id, List.of());
                final List<PlanStore.Line> committed = plan.commit(lines, pending);
                final Map<String, List<PlanStore.Line>> left =
                        new java.util.LinkedHashMap<>(stored.planEvents());
                final List<PlanStore.Line> waiting = plan.stillPending(pending);
                if (waiting.isEmpty()) {
                    left.remove(id);
                } else {
                    left.put(id, waiting);
                }
                stored = withEvents(stored, left);
                if (!memory) {
                    settle(stored);
                }
                if (!committed.isEmpty()) {
                    planToTell.set(true);
                }
                return committed;
            } finally {
                mutex.unlock();
                tellPlanUnlocked();
            }
        }

        /** Commits a change of the plan and one of the record by one write under the mutex. */
        @Override
        public void commitPlanLines(
                final String id,
                final java.util.function.LongFunction<List<String>> lines,
                final java.util.function.UnaryOperator<Snapshot> change) {
            mutex.lock();
            try {
                requirePlanWritable(id);
                final PlanJournal plan = journalOf(id);
                // A plan that cannot be read refuses here, before anything is written.
                long last = plan.last();
                final List<PlanStore.Line> events =
                        new java.util.ArrayList<>(
                                plan.number(stored.planEvents().getOrDefault(id, List.of())));
                for (final PlanStore.Line line : events) {
                    last = Math.max(last, line.revision());
                }
                // Numbered here already, as the write numbers only those of revision 0.
                for (final String line : lines.apply(last + 1)) {
                    events.add(new PlanStore.Line(++last, line));
                }
                writeNext(
                        now -> {
                            final Map<String, List<PlanStore.Line>> carried =
                                    new java.util.LinkedHashMap<>(now.planEvents());
                            carried.put(id, events);
                            return change.apply(now).withPlanEvents(carried);
                        });
            } finally {
                mutex.unlock();
                tellPlanUnlocked();
            }
        }

        /** Lets go of the file guard; called with no save that can still run. */
        private void release() {
            closing = true;
            closed = true;
            file.release();
        }
    }
}
