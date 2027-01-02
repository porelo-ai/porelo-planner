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
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.deputy.DeputyWrites;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanAssistants;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.deputy.PlanTaskUsage;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Looks after the deputies and the assistants of every project's plans, off the request threads:
 * again and again for each project followed, and soon after a change of its plans or tasks. One
 * look runs at a time per project, and one asked for while it runs is made once more after it.
 */
final class PlanDeputyService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PlanDeputyService.class);

    /** How often a followed project's deputies and assistants are looked after. */
    static final Duration EVERY = Duration.ofSeconds(30);

    /**
     * A project's deputies and assistants with the work part they were made for; a project opened
     * anew has its own.
     */
    private record Kept(WorkRun work, PlanDeputies deputies, PlanAssistants assistants) {}

    private final WorkProjects projects;

    private final Supplier<PlanDeputies.Porelo> porelo;

    private final Supplier<Set<String>> followed;

    private final Consumer<String> changed;

    private final Runnable shown;

    private final Function<String, PlacedOffers.@Nullable Decision> placed;

    private final LiveDeputy live;

    private final Duration keyWait;

    private final Clock clock;

    private final Map<String, Kept> kept = new HashMap<>();

    /**
     * The looks at a kind of standing task, one at a time in each project. Each kind has its own,
     * so a deputy never waits for Porelo's answer about an assistant.
     */
    private final class Looks {
        private final String kind;
        private final Consumer<String> look;

        /** Each project's state: absent while idle, false while one runs, true when one more. */
        private final Map<String, Boolean> running = new ConcurrentHashMap<>();

        Looks(final String kind, final Consumer<String> look) {
            this.kind = kind;
            this.look = look;
        }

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
                    look.accept(project);
                } catch (final RuntimeException failed) {
                    LOG.warn(
                            "The {} of project {} were not looked after: {}",
                            kind,
                            LogText.of(project),
                            LogText.of(failed.toString()));
                }
            } while (running.computeIfPresent(project, (name, again) -> again ? false : null)
                    != null);
        }
    }

    private final Looks deputyLooks = new Looks("deputies", this::lookAfterDeputies);

    private final Looks assistantLooks = new Looks("assistants", this::lookAfterAssistants);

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
     * @param shown told that a plan's deputy stands otherwise, which no event of a plan says; must
     *     not wait
     * @param placed what a project's plans decided at the last pass, which names those at their
     *     usage bound; null before one
     * @param live judges whether a deputy lives
     * @param keyWait how long after its release a plan's first keys are waited for before a deputy
     *     or an assistant says that none is left, as long as an offer waits before it asks
     * @param clock the time source
     */
    PlanDeputyService(
            final WorkProjects projects,
            final Supplier<PlanDeputies.Porelo> porelo,
            final Supplier<Set<String>> followed,
            final Consumer<String> changed,
            final Runnable shown,
            final Function<String, PlacedOffers.@Nullable Decision> placed,
            final LiveDeputy live,
            final Duration keyWait,
            final Clock clock) {
        this.projects = projects;
        this.porelo = porelo;
        this.followed = followed;
        this.changed = changed;
        this.shown = shown;
        this.placed = placed;
        this.live = live;
        this.keyWait = keyWait;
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
     * Asks a look at one project's deputies and one at its assistants, off the caller's thread.
     *
     * @param project the project's checked name
     */
    void soon(final String project) {
        deputyLooks.soon(project);
        assistantLooks.soon(project);
    }

    /**
     * Has the deputies and the starts of a project looked at now, as a person switched a deputy;
     * off the caller's thread.
     *
     * @param project the project's checked name
     */
    void switched(final String project) {
        soon(project);
        changed.accept(project);
    }

    /**
     * Looks after one project's deputies and assistants on the caller's thread, the deputies first,
     * as both draw from one stock.
     *
     * @param project the project's checked name
     */
    void look(final String project) {
        lookAfterDeputies(project);
        lookAfterAssistants(project);
    }

    private void lookAfterDeputies(final String project) {
        final @Nullable Kept its = kept(project);
        if (its != null) {
            Traces.passing("planner.deputies", its.deputies()::look).run();
        }
    }

    private void lookAfterAssistants(final String project) {
        final @Nullable Kept its = kept(project);
        if (its != null) {
            Traces.passing("planner.assistants", its.assistants()::look).run();
        }
    }

    /**
     * Which of a project's plans keep a key for their deputy.
     *
     * @param project the project's checked name
     * @return the project's deputies, none where the planner writes no plan
     */
    PlanStarts.Deputies of(final String project) {
        final @Nullable Kept its = kept(project);
        return its == null ? PlanStarts.Deputies.NONE : its.deputies();
    }

    /**
     * How a plan's deputy stands now.
     *
     * @param project the project's checked name
     * @param plan the plan's id
     * @param running whether the plan runs
     * @return its state
     */
    DeputyState state(final String project, final String plan, final boolean running) {
        final @Nullable Kept its = kept(project);
        return its == null ? DeputyState.OFF : its.deputies().state(plan, running);
    }

    /**
     * Notes that a task called the planner, which is the life of a plan's deputy.
     *
     * @param project the project the task works in
     * @param key the key Porelo lists the calling task under
     */
    void called(final String project, final String key) {
        final @Nullable Kept its = kept(project);
        if (its != null) {
            its.deputies().called(key);
        }
    }

    /**
     * Notes that a plan's assistant called the planner, which is its life.
     *
     * @param project the project the assistant works in
     * @param key the key it was started under
     */
    void assistantCalled(final String project, final String key) {
        final @Nullable Kept its = kept(project);
        if (its != null) {
            its.assistants().called(key);
        }
    }

    private @Nullable Kept kept(final String project) {
        final WorkRun work = projects.work(project);
        final @Nullable DeputyWrites writes = work.deputies();
        if (writes == null) {
            return null;
        }
        synchronized (kept) {
            final @Nullable Kept before = kept.get(project);
            if (before != null && before.work() == work) {
                return before;
            }
            final Kept made = made(project, work, writes);
            kept.put(project, made);
            return made;
        }
    }

    private Kept made(final String project, final WorkRun work, final DeputyWrites writes) {
        final PlanDeputies.Project plans =
                new PlanDeputies.Project(
                        project,
                        () -> standing(work),
                        plan -> name(work, plan),
                        () -> work.rules().current(),
                        () -> ReleaseRepositories.ownRepository(projects.store(project).board()),
                        () ->
                                projects.store(project)
                                        .board()
                                        .faults()
                                        .contains(StoreException.VaultLocked.FAULT),
                        plan -> keysToCome(work, plan),
                        writes);
        final Consumer<String> told =
                line -> LOG.warn("In project {} {}", LogText.of(project), whole(line));
        final PlanDeputies deputies =
                new PlanDeputies(
                        plans,
                        porelo.get(),
                        (plan, model) -> usage(project, plan, model),
                        live,
                        clock,
                        () -> changed.accept(project),
                        shown,
                        told);
        final PlanAssistants assistants =
                new PlanAssistants(plans, porelo.get(), needs(project, work), live, clock, told);
        return new Kept(work, deputies, assistants);
    }

    /** How the usage of a plan stands, as the last pass over the project's offers read it. */
    private PlanTaskUsage.Standing usage(
            final String project, final String plan, final String model) {
        final PlacedOffers.@Nullable Decision last = placed.apply(project);
        if (last == null || !last.measured().contains(plan)) {
            return PlanTaskUsage.Standing.UNMEASURED;
        }
        final @Nullable PlanUsage over = last.overBound().get(plan);
        return over != null && over.keeps(model)
                ? PlanTaskUsage.Standing.REACHED
                : PlanTaskUsage.Standing.UNDER;
    }

    /** What the plans of a project need before their assistants do. */
    private PlanAssistants.Plans needs(final String project, final WorkRun work) {
        return new PlanAssistants.Plans() {
            @Override
            public PlanTaskUsage.Standing usage(final String plan, final String model) {
                return PlanDeputyService.this.usage(project, plan, model);
            }

            @Override
            public ReleaseRepositories wanted(final String plan) {
                return beforeAssistant(work, plan);
            }
        };
    }

    /** The keys the plan's open work and its deputy still draw; not known before each order. */
    private ReleaseRepositories beforeAssistant(final WorkRun work, final String id) {
        final @Nullable Plans plans =
                work.allPlans().stream()
                        .filter(each -> each.id().equals(id))
                        .findFirst()
                        .orElse(null);
        final @Nullable Plan plan = plans == null ? null : plans.plan();
        // A story not ordered yet is named by no run, so what it wants is not known.
        return plans == null || plan == null || !plans.unordered().isEmpty()
                ? ReleaseRepositories.UNKNOWN
                : work.view(
                        (board, snapshot) ->
                                DeputyKeys.beforeAssistant(
                                        plan,
                                        snapshot,
                                        WorkRun.withNoStoryRuns(board, snapshot),
                                        work.rules().current(),
                                        clock.instant()));
    }

    /**
     * A line about a deputy or an assistant made fit for the log and kept whole: it may end in
     * Porelo's words, which the refusal bounds, and their reason stands at the end.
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

    /** The plan's name, or its id where it has none or cannot be read. */
    private static String name(final WorkRun work, final String id) {
        for (final Plans plans : work.allPlans()) {
            if (plans.id().equals(id)) {
                try {
                    final @Nullable Plan plan = plans.forStarts();
                    if (plan != null && plan.name() != null && !plan.name().isBlank()) {
                        return plan.name();
                    }
                } catch (final RuntimeException unread) {
                    return id;
                }
            }
        }
        return id;
    }

    /** Whether the first keys of a plan may still be certified; not of one that cannot be read. */
    private boolean keysToCome(final WorkRun work, final String id) {
        for (final Plans plans : work.allPlans()) {
            if (plans.id().equals(id)) {
                try {
                    final @Nullable Plan plan = plans.forStarts();
                    return plan != null
                            && DeputyKeys.firstToCome(
                                    plan, work.snapshot(), keyWait, clock.instant());
                } catch (final RuntimeException unread) {
                    return false;
                }
            }
        }
        return false;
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
