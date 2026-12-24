package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.DeputyWrites;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Looks after the deputies of every project's plans, off the request threads: again and again for
 * each project followed, and soon after a change of its plans or tasks. One look runs at a time per
 * project, and one asked for while it runs is made once more after it.
 */
final class PlanDeputyService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PlanDeputyService.class);

    /** How often a followed project's deputies are looked after. */
    static final Duration EVERY = Duration.ofSeconds(30);

    /**
     * A project's deputies with the work part they were made for; a project opened anew has its
     * own.
     */
    private record Kept(WorkRun work, PlanDeputies deputies) {}

    private final WorkProjects projects;

    private final Supplier<PlanDeputies.Porelo> porelo;

    private final Supplier<Set<String>> followed;

    private final Consumer<String> changed;

    private final LiveDeputy live;

    private final Clock clock;

    private final Map<String, Kept> kept = new HashMap<>();

    /** Each project's state: absent while idle, false while one look runs, true when one more. */
    private final Map<String, Boolean> running = new ConcurrentHashMap<>();

    private final ExecutorService looks = Executors.newVirtualThreadPerTaskExecutor();

    private final ScheduledExecutorService ticks =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("plan-deputies").factory());

    /**
     * Idle until it is started or told of a change.
     *
     * @param projects the projects the planner plans
     * @param porelo makes Porelo as the deputies of one project need it
     * @param followed names the projects that go on, with a window or without one
     * @param changed told a project of which a plan's deputy lives now or no longer; must not wait
     * @param live judges whether a deputy lives
     * @param clock the time source
     */
    PlanDeputyService(
            final WorkProjects projects,
            final Supplier<PlanDeputies.Porelo> porelo,
            final Supplier<Set<String>> followed,
            final Consumer<String> changed,
            final LiveDeputy live,
            final Clock clock) {
        this.projects = projects;
        this.porelo = porelo;
        this.followed = followed;
        this.changed = changed;
        this.live = live;
        this.clock = clock;
    }

    /** Begins to look after the followed projects, the first time at once. */
    void start() {
        ticks.scheduleWithFixedDelay(this::tick, 0, EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void tick() {
        try {
            followed.get().forEach(this::soon);
        } catch (final RuntimeException failed) {
            LOG.warn(
                    "The followed projects could not be listed: {}", LogText.of(failed.toString()));
        }
    }

    /**
     * Asks a look at one project's deputies, off the caller's thread.
     *
     * @param project the project's checked name
     */
    void soon(final String project) {
        if (running.compute(project, (name, state) -> state != null)) {
            return;
        }
        try {
            looks.execute(() -> loop(project));
        } catch (final RejectedExecutionException closed) {
            running.remove(project);
        }
    }

    private void loop(final String project) {
        do {
            try {
                final @Nullable PlanDeputies deputies = deputies(project);
                if (deputies != null) {
                    Traces.passing("planner.deputies", deputies::look).run();
                }
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "The deputies of project {} were not looked after: {}",
                        LogText.of(project),
                        LogText.of(failed.toString()));
            }
        } while (running.computeIfPresent(project, (name, again) -> again ? false : null) != null);
    }

    /**
     * What the deputies of a project's plans keep back.
     *
     * @param project the project's checked name
     * @return the project's deputies, none where the planner writes no plan
     */
    PlanStarts.Deputies of(final String project) {
        final @Nullable PlanDeputies deputies = deputies(project);
        return deputies == null ? PlanStarts.Deputies.NONE : deputies;
    }

    /**
     * Notes that a task called the planner, which is the life of a plan's deputy.
     *
     * @param project the project the task works in
     * @param key the key Porelo lists the calling task under
     */
    void called(final String project, final String key) {
        final @Nullable PlanDeputies deputies = deputies(project);
        if (deputies != null) {
            deputies.called(key);
        }
    }

    private @Nullable PlanDeputies deputies(final String project) {
        final WorkRun work = projects.work(project);
        final @Nullable DeputyWrites writes = work.deputies();
        if (writes == null) {
            return null;
        }
        synchronized (kept) {
            final @Nullable Kept before = kept.get(project);
            if (before != null && before.work() == work) {
                return before.deputies();
            }
            final PlanDeputies made = made(project, work, writes);
            kept.put(project, new Kept(work, made));
            return made;
        }
    }

    private PlanDeputies made(final String project, final WorkRun work, final DeputyWrites writes) {
        return new PlanDeputies(
                new PlanDeputies.Project(
                        project,
                        () -> standing(work),
                        () -> work.rules().current(),
                        () -> ReleaseRepositories.ownRepository(projects.store(project).board()),
                        () ->
                                projects.store(project)
                                        .board()
                                        .faults()
                                        .contains(StoreException.VaultLocked.FAULT),
                        writes),
                porelo.get(),
                live,
                clock,
                () -> changed.accept(project),
                line -> LOG.warn("In project {} {}", LogText.of(project), whole(line)));
    }

    /**
     * A line about a deputy made fit for the log and kept whole: it may end in Porelo's words,
     * which the refusal bounds, and their reason stands at the end.
     */
    private static String whole(final String line) {
        final int[] points = line.codePoints().toArray();
        final StringBuilder whole = new StringBuilder(line.length());
        for (int from = 0; from < points.length; from += LogText.MOST) {
            whole.append(
                    LogText.of(
                            new String(
                                    points, from, Math.min(LogText.MOST, points.length - from))));
        }
        return whole.toString();
    }

    /** How each plan of the project stands; one that is over or was never released is not named. */
    static Map<String, PlanDeputies.Standing> standing(final WorkRun work) {
        final Map<String, PlanDeputies.Standing> standing = new HashMap<>();
        for (final Plans plans : work.allPlans()) {
            final @Nullable Plan plan;
            try {
                plan = plans.forStarts();
            } catch (final RuntimeException unread) {
                standing.put(plans.id(), PlanDeputies.Standing.UNREAD);
                continue;
            }
            if (plan != null && plan.running()) {
                standing.put(plans.id(), PlanDeputies.Standing.RUNNING);
            }
        }
        return standing;
    }

    @Override
    public void close() {
        ticks.shutdownNow();
        looks.shutdownNow();
    }
}
