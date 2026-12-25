package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.ScrubbedText;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens each project the rule plans, on its own virtual thread, and follows it with no window, so
 * its board is read and polled before any window asks for it. A project whose open fails is tried
 * again after a pause until it opens or is dropped; the kind of the failure is the project's state
 * meanwhile. Once stopped it opens no project.
 */
final class PlannedProjects implements ProjectRule.Plans {

    private static final Logger LOG = LoggerFactory.getLogger(PlannedProjects.class);

    /** How long a stop waits for the opens under way, before the factor {@code machines}. */
    static final Duration STOP_WAIT = Duration.ofSeconds(5);

    /** Where a planned project stands. */
    enum State {
        /** Its open is under way or tried again. */
        OPENING,
        /** Its store is open and followed. */
        OPEN,
        /** Its open waits for the person's vault. */
        VAULT_LOCKED,
        /** Its repository cannot be read as a project's, and is tried again. */
        UNREADABLE
    }

    /** One planned project; its identity says whether a thread's project is still wanted. */
    private static final class Planned {
        private final String repository;
        private volatile State state = State.OPENING;
        private volatile @Nullable Thread thread;

        Planned(final String repository) {
            this.repository = repository;
        }
    }

    private final Projects projects;

    private final ChangesRegistry changes;

    private final Duration pause;

    private final Duration stopWait;

    private final Map<String, Planned> planned = new ConcurrentHashMap<>();

    /** The threads started, guarded by this object. */
    private final List<Thread> threads = new ArrayList<>();

    private volatile boolean stopped;

    /**
     * Makes the opening.
     *
     * @param projects the registry the planned projects are given to
     * @param changes follows each project opened
     * @param pause the pause before a project whose open failed is tried again
     * @param stopWait how long a stop waits in all for the opens under way
     */
    PlannedProjects(
            final Projects projects,
            final ChangesRegistry changes,
            final Duration pause,
            final Duration stopWait) {
        this.projects = projects;
        this.changes = changes;
        this.pause = pause;
        this.stopWait = stopWait;
        projects.onOpened(this::worked);
    }

    @Override
    public synchronized void plan(
            final String name, final String repository, final boolean hostedHere) {
        if (stopped) {
            return;
        }
        projects.hostedHere(name, hostedHere);
        final Planned entry = new Planned(repository);
        planned.put(name, entry);
        final Thread thread =
                Thread.ofVirtual()
                        .name("planned-project")
                        .unstarted(Traces.passing("planner.open", () -> opened(name, entry)));
        entry.thread = thread;
        threads.add(thread);
        thread.start();
    }

    @Override
    public void hosted(final String name, final boolean hostedHere) {
        projects.hostedHere(name, hostedHere);
    }

    @Override
    public void drop(final String name) {
        final Planned entry = planned.remove(name);
        if (entry == null) {
            return;
        }
        final Thread thread = entry.thread;
        if (thread != null) {
            thread.interrupt();
        }
        try {
            projects.remove(
                    name,
                    open -> {
                        changes.unkeep(name);
                        return open;
                    });
        } catch (final WorkRefusal e) {
            LOG.warn("Project {} is dropped, but its record did not close", LogText.of(name));
        }
    }

    /**
     * Where a planned project stands.
     *
     * @param name the project's name
     * @return its state, or empty when it is not planned
     */
    Optional<State> state(final String name) {
        return Optional.ofNullable(planned.get(name)).map(p -> p.state);
    }

    /**
     * @return how many opening threads are still held, for the tests of what an ended one leaves
     */
    synchronized int threadsHeld() {
        return threads.size();
    }

    /**
     * Ends the opening before the registry and the work record close: no project is opened from now
     * on, a pause ends at once, and an open under way is waited for, for the stop's wait in all;
     * one that outlasts it makes its project unknown again when it ends.
     */
    void stop() {
        final List<Thread> running;
        synchronized (this) {
            stopped = true;
            running = List.copyOf(threads);
        }
        running.forEach(Thread::interrupt);
        final long deadline = System.nanoTime() + stopWait.toNanos();
        for (final Thread thread : running) {
            final long left = deadline - System.nanoTime();
            if (left <= 0) {
                return;
            }
            try {
                thread.join(Duration.ofNanos(left));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Opens one planned project, trying again while it is still planned. */
    private void opened(final String name, final Planned entry) {
        try {
            tryOpening(name, entry);
        } finally {
            synchronized (this) {
                threads.remove(Thread.currentThread());
            }
        }
    }

    private void tryOpening(final String name, final Planned entry) {
        String said = "";
        while (!stopped && planned.get(name) == entry) {
            try {
                // Not wanted once dropped, which retires what was opened.
                if (projects.openKept(
                        name,
                        entry.repository,
                        null,
                        () -> !stopped && planned.get(name) == entry,
                        () -> stillWanted(name, entry))) {
                    entry.state = State.OPEN;
                    LOG.info("Project {} is opened and followed", LogText.of(name));
                }
                return;
            } catch (final StoreException.VaultLocked e) {
                entry.state = State.VAULT_LOCKED;
                said = told(name, e, said);
            } catch (final StoreException.Unreachable
                    | StoreException.Busy
                    | StoreException.Loading
                    | WorkRefusal e) {
                entry.state = State.OPENING;
                said = told(name, e, said);
            } catch (final RuntimeException e) {
                if (e instanceof IllegalStateException && (stopped || planned.get(name) != entry)) {
                    // The planner stops or the project was dropped while its open was under way.
                    return;
                }
                entry.state = State.UNREADABLE;
                said = told(name, e, said);
            }
            if (stopped || planned.get(name) != entry) {
                // The open may have taken the interrupt, which then ends no pause.
                return;
            }
            try {
                Thread.sleep(pause);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Said once per kind of failure, so a vault locked for hours fills no log. */
    private String told(final String name, final RuntimeException e, final String said) {
        final String kind = e.getClass().getSimpleName();
        if (!kind.equals(said)) {
            LOG.info(
                    "Project {} is not opened yet ({} {}); it is tried again every {} s",
                    LogText.of(name),
                    kind,
                    LogText.of(ScrubbedText.of(String.valueOf(e.getMessage()))),
                    pause.toSeconds());
        }
        return kind;
    }

    /** Leaves no project open that the planner's stop or a drop came upon meanwhile. */
    private void stillWanted(final String name, final Planned entry) {
        if (stopped || planned.get(name) != entry) {
            throw new IllegalStateException("The project is no longer wanted");
        }
    }

    /**
     * Follows a planned project whose work was just opened while something of the planner goes on
     * in it, so that goes on with no window; any other is read and polled only while a window shows
     * it.
     */
    private void worked(final String name) {
        if (stopped || !planned.containsKey(name) || !working(projects.work(name))) {
            return;
        }
        changes.keep(name);
        if (stopped || !planned.containsKey(name)) {
            // Dropped meanwhile.
            changes.unkeep(name);
        }
    }

    /**
     * Whether something goes on: a run neither stopped nor halted, a deputy or an assistant that
     * still stands and is stopped or replaced, or a plan that runs or cannot be read, which needs
     * its deputy.
     */
    static boolean working(final WorkRun work) {
        final Snapshot snapshot = work.snapshot();
        return snapshot.runs().values().stream().anyMatch(run -> !run.stopped() && !run.halted())
                || snapshot.planTasks().stream().anyMatch(each -> each.getValue().current() != null)
                || !PlanDeputyService.standing(work).isEmpty();
    }
}
