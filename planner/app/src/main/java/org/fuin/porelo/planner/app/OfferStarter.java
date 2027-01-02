package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.fuin.porelo.planner.core.PlanSplits;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.MemoryLooks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.PlanGroups;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.StartPlaces;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskNames;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts the offers of each project's runs through Porelo's Start, once each, with the offer's id
 * as the caller key. A pass runs on its own thread for each project; changes that come meanwhile
 * are one more pass, and an offer Porelo holds or has no key for is asked again after a pause.
 */
final class OfferStarter implements AutoCloseable, OfferHandover {

    private static final Logger LOG = LoggerFactory.getLogger(OfferStarter.class);

    /** How long an offer Porelo holds back waits before it is asked again. */
    static final Duration RETRY = Duration.ofSeconds(5);

    /** How often the stock of a pressed start that waits for its key is looked at meanwhile. */
    static final Duration KEY_LOOK = Duration.ofMillis(500);

    /** How long that is done; after it, nobody may be certifying the key. */
    static final Duration KEY_LOOKS = Duration.ofMinutes(1);

    /** Why the start of an assistant that has no story to work on any more is given up. */
    private static final String LEFT =
            "its story left the pre-analysis, or a newer start works on it.";

    /** How long an order's answer waits for the first pass over its offers. */
    private static final Duration FIRST_PASS = Duration.ofSeconds(60);

    private final WorkProjects projects;

    private final WorkService service;

    private final PoreloStarts starts;

    private final TaskLookup lookup;

    /** Finds the task of an assistant's start, one Porelo still makes too. */
    private volatile TaskLookup talks;

    private final StockEnds stockEnds;

    private final StartsHolds holds;

    private final String machine;

    private final Function<String, StartPlaces> places;

    private volatile Function<String, PlanStarts.Deputies> deputies =
            project -> PlanStarts.Deputies.NONE;

    /** Told of a project whose plans' usage stands otherwise than at the pass before. */
    private volatile Consumer<String> measured = project -> {};

    private volatile Consumer<String> assistantsMoved = project -> {};

    private volatile Consumer<String> settling = project -> {};

    private final Map<String, OfferStarts> rules = new HashMap<>();

    /** How each project's running plan decides its starts, beside its rule. */
    private final Map<String, PlanStarts> placings = new HashMap<>();

    private final Set<String> running = new HashSet<>();

    /** The plans, by project and id, whose failed read is told and still lasts. */
    private final Set<List<String>> unreadPlans =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The ids of the runs each project's last pass saw, to find those that left the record. */
    private final Map<String, Set<String>> seen = new HashMap<>();

    /** The plans the runs of each project named in this life of the planner. */
    private final Map<String, Set<String>> seenPlans = new HashMap<>();

    private final Set<String> again = new HashSet<>();

    /** The projects with a pass that starts offers under way right now, not one that waits. */
    private final Set<String> inPass = new HashSet<>();

    /** Until when a project's record is waited for that does not name a task just started. */
    private final Map<String, Instant> unrecorded = new HashMap<>();

    /** Orders' answers waiting for the pass that runs now, by project. */
    private final Map<String, List<CompletableFuture<Void>>> flying = new HashMap<>();

    /** The ids of the offers the person ordered by pressing for them, kept as long as we run. */
    private final Set<String> pressed = new HashSet<>();

    /** The offers, by project and id, whose refusal the record took from here. */
    private final Set<List<String>> refusalKept =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The offers of the person's assistants, which no run holds, by project and id, until they are
     * settled.
     */
    private final Map<String, Map<String, Offered>> boardAssistants = new HashMap<>();

    /** Orders' answers that wait for the next pass of a project to end. */
    private final Map<String, List<CompletableFuture<Void>>> waiters = new HashMap<>();

    private final Duration keyWait;

    /** The offers of each project's runs that its last pass looked at, by the project's name. */
    private final Map<String, List<String>> runOffers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The pressed offers that wait for a certified key, by project. */
    private final Map<String, Map<String, KeyLooks>> keyless = new HashMap<>();

    /** The projects whose keys are looked for right now. */
    private final Set<String> looking = new HashSet<>();

    private volatile Duration keyLook = KEY_LOOK;

    private volatile Duration keyLooks = KEY_LOOKS;

    private volatile MemoryLooks memory = MemoryLooks.NONE;

    private volatile SignInAsks signIns = SignInAsks.NONE;

    private final Duration firstPass;

    private final Duration retry;

    private boolean closed;

    private final BooleanSupplier recordsRead;

    /** Porelo's task records, which what each running plan used is summed from. */
    private final PlanListService.Records records;

    /**
     * A starter of the planner's offers.
     *
     * @param projects the projects the planner plans
     * @param service takes the report of a refused start
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param stockEnds ends the stocks of runs that are over
     * @param holds what Porelo says keeps the starts back
     * @param keyWait how long an offer waits for a certified key before its issues ask the person,
     *     one polling period
     * @param recordsRead whether the planner has had porelod's first answer to its read of the
     *     account's task records; a running plan starts nothing before
     * @param records Porelo's task records, read once at each pass over a project whose plans run
     * @param places makes what decides where a project's offers start, by the project's name
     */
    OfferStarter(
            final WorkProjects projects,
            final WorkService service,
            final PoreloStarts starts,
            final TaskLookup lookup,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final Duration keyWait,
            final BooleanSupplier recordsRead,
            final PlanListService.Records records,
            final Function<String, StartPlaces> places) {
        this(
                projects,
                service,
                starts,
                lookup,
                stockEnds,
                holds,
                keyWait,
                FIRST_PASS,
                RETRY,
                recordsRead,
                records,
                places);
    }

    /**
     * A starter with its own waits.
     *
     * @param projects the projects the planner plans
     * @param service takes the report of a refused start
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param stockEnds ends the stocks of runs that are over
     * @param holds what Porelo says keeps the starts back
     * @param keyWait how long an offer waits for a certified key before its issues ask the person
     * @param firstPass how long an order's answer waits for the first pass over its offers
     * @param retry how long an offer Porelo holds back waits before it is asked again
     */
    OfferStarter(
            final WorkProjects projects,
            final WorkService service,
            final PoreloStarts starts,
            final TaskLookup lookup,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final Duration keyWait,
            final Duration firstPass,
            final Duration retry) {
        // A starter given no read of the records takes them as read and as none, as one beside no
        // porelod.
        this(
                projects,
                service,
                starts,
                lookup,
                stockEnds,
                holds,
                keyWait,
                firstPass,
                retry,
                () -> true,
                (project, since) -> List.of());
    }

    /**
     * A starter with its own waits and its own read of the task records.
     *
     * @param projects the projects the planner plans
     * @param service takes the report of a refused start
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param stockEnds ends the stocks of runs that are over
     * @param holds what Porelo says keeps the starts back
     * @param keyWait how long an offer waits for a certified key before its issues ask the person
     * @param firstPass how long an order's answer waits for the first pass over its offers
     * @param retry how long an offer Porelo holds back waits before it is asked again
     * @param recordsRead whether the planner has had porelod's first answer to its read of the
     *     account's task records; a running plan starts nothing before
     * @param records Porelo's task records, read once at each pass over a project whose plans run
     */
    OfferStarter(
            final WorkProjects projects,
            final WorkService service,
            final PoreloStarts starts,
            final TaskLookup lookup,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final Duration keyWait,
            final Duration firstPass,
            final Duration retry,
            final BooleanSupplier recordsRead,
            final PlanListService.Records records) {
        this(
                projects,
                service,
                starts,
                lookup,
                stockEnds,
                holds,
                keyWait,
                firstPass,
                retry,
                recordsRead,
                records,
                project -> StartPlaces.NONE);
    }

    /**
     * A starter that decides before each Start whether an issue's work goes on in the task that
     * built it last.
     *
     * @param projects the projects the planner plans
     * @param service takes the report of a refused start
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param stockEnds ends the stocks of runs that are over
     * @param holds what Porelo says keeps the starts back
     * @param keyWait how long an offer waits for a certified key before its issues ask the person
     * @param firstPass how long an order's answer waits for the first pass over its offers
     * @param retry how long an offer Porelo holds back waits before it is asked again
     * @param recordsRead whether the planner has had porelod's first answer to its read of the
     *     account's task records; a running plan starts nothing before
     * @param records Porelo's task records, read once at each pass over a project whose plans run
     * @param places makes what decides where a project's offers start, by the project's name
     */
    OfferStarter(
            final WorkProjects projects,
            final WorkService service,
            final PoreloStarts starts,
            final TaskLookup lookup,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final Duration keyWait,
            final Duration firstPass,
            final Duration retry,
            final BooleanSupplier recordsRead,
            final PlanListService.Records records,
            final Function<String, StartPlaces> places) {
        this.places = places;
        this.recordsRead = recordsRead;
        this.records = records;
        this.holds = holds;
        this.keyWait = keyWait;
        this.firstPass = firstPass;
        this.retry = retry;
        this.projects = projects;
        this.service = service;
        this.starts = starts;
        this.lookup = lookup;
        this.talks = lookup;
        this.stockEnds = stockEnds;
        this.machine = MachineName.get();
    }

    /**
     * Gives what says whether memory is still short for a start refused for it, before the first
     * pass; without it each such start is tried again.
     *
     * @param looks what says it
     */
    void memory(final MemoryLooks looks) {
        memory = looks;
    }

    /**
     * Gives how often and how long the stock of a pressed start that waits for its key is looked
     * at, before the first pass.
     *
     * @param every the time between two looks
     * @param most how long after the start found no key
     */
    void keyLooks(final Duration every, final Duration most) {
        keyLook = every;
        keyLooks = most;
    }

    /**
     * Gives what finds the task of an assistant's start this planner does not know, before the
     * first pass; without it a start Porelo still works on is taken for given up.
     *
     * @param by the lookup, which tells a task Porelo is still making
     */
    void talks(final TaskLookup by) {
        talks = by;
    }

    /**
     * Gives what says how the agents are signed in and how often a start that waits for a sign-in
     * is tried, before the first pass; without it each such start is tried at every pass.
     *
     * @param asks what says it
     */
    void signIns(final SignInAsks asks) {
        signIns = asks;
    }

    /**
     * Gives what keeps a plan back until its deputy lives, before the first pass.
     *
     * @param by the deputies of a project's plans, by the project's name
     */
    void deputies(final Function<String, PlanStarts.Deputies> by) {
        deputies = by;
    }

    /**
     * Gives what waits for the plans' usage, before the first pass.
     *
     * @param told takes the name of a project of which another plan was measured, or a plan came to
     *     a bound of its own or under it; must not wait
     */
    void measured(final Consumer<String> told) {
        measured = told;
    }

    /**
     * Tells when the start of an assistant went on or ended, since the board shows it on the story
     * whose pre-analysis it is.
     *
     * @param told takes the project's name
     */
    void assistantsMoved(final Consumer<String> told) {
        assistantsMoved = told;
    }

    /**
     * Gives what looks at the stories whose assistants ended or were refused.
     *
     * @param look takes the name of a project whose tasks, board or assistants' starts changed;
     *     must not wait
     */
    void settling(final Consumer<String> look) {
        settling = look;
    }

    /**
     * Takes a change of a project's runs or tasks, or a first look at it on a new connection.
     *
     * @param project the project's name
     */
    @Override
    public void changed(final String project) {
        request(project, null);
        settling.accept(project);
    }

    @Override
    public Map<String, StartResult> order(final String project, final List<Offered> offers) {
        synchronized (this) {
            offers.stream()
                    .filter(offer -> !offer.task().mode().equals("UNATTENDED"))
                    .forEach(offer -> pressed.add(offer.offer()));
        }
        // What an earlier pass found of an offer nobody had pressed yet is no answer to the press.
        offers.stream()
                .filter(offer -> !offer.task().mode().equals("UNATTENDED"))
                .forEach(offer -> rule(project).forget(project, offer.offer()));
        awaitPass(project);
        final Map<String, StartResult> answer = new LinkedHashMap<>();
        offers.forEach(offer -> answer.put(offer.offer(), result(project, offer.offer())));
        return answer;
    }

    @Override
    public StartResult assistant(final String project, final Offered offer) {
        synchronized (this) {
            pressed.add(offer.offer());
            boardAssistants
                    .computeIfAbsent(project, name -> new HashMap<>())
                    .put(offer.offer(), offer);
        }
        rule(project).forget(project, offer.offer());
        awaitPass(project);
        return result(project, offer.offer());
    }

    @Override
    public StartResult assistantStart(final String project, final String offer) {
        final boolean held;
        synchronized (this) {
            held = boardAssistants.getOrDefault(project, Map.of()).containsKey(offer);
        }
        // Read after it, since a pass that ends the start writes its result first.
        final StartResult result = result(project, offer);
        if (held || !(result instanceof StartResult.Starting)) {
            return result;
        }
        // Nobody asks Porelo for it any more, as after a restart, so only its task can tell.
        return switch (talks.byCallerKey(project, offer)) {
            case TaskLookup.Found.Task task ->
                    task.state() == TaskLookup.State.STARTING
                            ? result
                            : new StartResult.Started(task.container(), machine);
            case TaskLookup.Found.NotFound none ->
                    new StartResult.Refused(
                            new StartRefusal(
                                    OfferStarts.NOT_STARTED,
                                    Map.of(),
                                    "The planner gave this start up, or was started anew, before"
                                            + " Porelo began it. Start the assistant again."));
            case TaskLookup.Found.NotReadable unknown -> result;
        };
    }

    @Override
    public boolean assistantRefused(final String project, final String offer) {
        return result(project, offer) instanceof StartResult.Refused;
    }

    private StartResult result(final String project, final String offer) {
        return rule(project).result(project, offer);
    }

    /** Asks for a pass that begins now and waits for it to end, at most the first-pass bound. */
    private void awaitPass(final String project) {
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        request(project, ended);
        try {
            ended.get(firstPass.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final TimeoutException late) {
            LOG.info(
                    "The first start of project {} is still running; its offers go on.",
                    LogText.of(project));
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException failed) {
            LOG.warn("The first start of project {} failed.", LogText.of(project), failed);
        }
    }

    private void request(final String project, final @Nullable CompletableFuture<Void> waiter) {
        synchronized (this) {
            if (closed) {
                if (waiter != null) {
                    waiter.complete(null);
                }
                return;
            }
            if (waiter != null) {
                waiters.computeIfAbsent(project, name -> new ArrayList<>()).add(waiter);
            }
            if (!running.add(project)) {
                again.add(project);
                // A pass that waits to ask Porelo again starts at once.
                notifyAll();
                return;
            }
        }
        Thread.ofVirtual().name("offer-start").start(() -> passes(project));
    }

    private void passes(final String project) {
        try {
            boolean more = true;
            while (more) {
                final List<CompletableFuture<Void>> asked;
                synchronized (this) {
                    // Closed before this thread began or while it waited: a pass now would write
                    // old reasons into the plan.
                    if (closed) {
                        return;
                    }
                    asked = waiters.remove(project);
                    if (asked != null) {
                        flying.put(project, asked);
                    }
                    inPass.add(project);
                }
                // A pass that fails is asked again after the pause, never taken as done.
                boolean waiting = true;
                try {
                    waiting =
                            Traces.pass("planner.offers", () -> pass(project))
                                    == OfferStarts.Next.AGAIN;
                } catch (final RuntimeException failed) {
                    LOG.warn(
                            "The offers of project {} were not started: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(failed)));
                } finally {
                    synchronized (this) {
                        inPass.remove(project);
                        flying.remove(project);
                    }
                    if (asked != null) {
                        asked.forEach(waiter -> waiter.complete(null));
                    }
                }
                final boolean changed;
                synchronized (this) {
                    changed = again.remove(project);
                    more = !closed && (changed || waiting);
                }
                if (more && !changed) {
                    try {
                        pause(project);
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // A change that came while we waited is another pass, an unchanged wait too.
                    synchronized (this) {
                        again.remove(project);
                    }
                }
            }
        } finally {
            final List<CompletableFuture<Void>> left;
            synchronized (this) {
                running.remove(project);
                inPass.remove(project);
                left = waiters.remove(project);
            }
            if (left != null) {
                left.forEach(waiter -> waiter.complete(null));
            }
        }
    }

    /**
     * Waits until the next pass is due: after the pause, at a change, or as soon as a pressed start
     * that waits for its key has one, which the window certifies without telling the planner.
     */
    private void pause(final String project) throws InterruptedException {
        final long due = System.nanoTime() + retry.toNanos();
        while (true) {
            final Set<String> offers = keyless(project);
            synchronized (this) {
                final long left = TimeUnit.NANOSECONDS.toMillis(due - System.nanoTime());
                if (closed || again.contains(project) || left <= 0) {
                    return;
                }
                wait(offers.isEmpty() ? left : Math.max(1, Math.min(left, keyLook.toMillis())));
                if (closed || again.contains(project)) {
                    return;
                }
            }
            look(project, offers);
        }
    }

    /**
     * Looks for the keys of pressed offers on a thread of its own, since a look may wait for a slow
     * Porelo as long as a call may take, and a change must start the next pass meanwhile. A key
     * seen is such a change. One look of a project is under way at a time.
     */
    private void look(final String project, final Set<String> offers) {
        synchronized (this) {
            if (offers.isEmpty() || !looking.add(project)) {
                return;
            }
        }
        Thread.ofVirtual()
                .name("offer-key-look")
                .start(
                        () -> {
                            try {
                                offers.stream()
                                        .filter(offer -> stillLooked(project, offer))
                                        .filter(offer -> hasKey(project, offer))
                                        .findFirst()
                                        .ifPresent(offer -> keySeen(project, offer));
                            } finally {
                                synchronized (this) {
                                    looking.remove(project);
                                }
                            }
                        });
    }

    private synchronized boolean stillLooked(final String project, final String offer) {
        final @Nullable Map<String, KeyLooks> looks = keyless.get(project);
        return !closed && looks != null && looks.containsKey(offer);
    }

    private synchronized void keySeen(final String project, final String offer) {
        final @Nullable Map<String, KeyLooks> looks = keyless.get(project);
        // An offer settled during the look needs no pass, and neither does a project without one.
        if (looks != null
                && looks.computeIfPresent(offer, (id, each) -> each.over()) != null
                && running.contains(project)) {
            again.add(project);
            notifyAll();
        }
    }

    /**
     * The pressed offers of a project that wait for a certified key and whose stock is still looked
     * at: each for a while, and none any more once a key was seen, since a start that does not take
     * that key would be tried at every look.
     */
    private Set<String> keyless(final String project) {
        final List<String> asked;
        synchronized (this) {
            asked = List.copyOf(pressed);
        }
        final Set<String> waiting = new HashSet<>();
        for (final String offer : asked) {
            if (result(project, offer) instanceof StartResult.Waiting on
                    && on.on() == StartResult.WaitsOn.NO_CERTIFIED_KEY) {
                waiting.add(offer);
            }
        }
        final long now = System.nanoTime();
        synchronized (this) {
            final Map<String, KeyLooks> looks =
                    keyless.computeIfAbsent(project, name -> new HashMap<>());
            looks.keySet().retainAll(waiting);
            waiting.forEach(offer -> looks.putIfAbsent(offer, new KeyLooks(now, false)));
            waiting.removeIf(
                    offer -> {
                        final KeyLooks each = Objects.requireNonNull(looks.get(offer));
                        return each.seen() || now - each.since() >= keyLooks.toNanos();
                    });
        }
        return waiting;
    }

    private boolean hasKey(final String project, final String offer) {
        try {
            return stockEnds.left(project, StockPurposes.press(offer))
                            instanceof KeyStocks.StockLeft.Count count
                    && count.keys() > 0;
        } catch (final RuntimeException failed) {
            LOG.debug(
                    "The key of a start in project {} could not be looked for: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(failed)));
            return false;
        }
    }

    /**
     * The looks for the key of a pressed offer.
     *
     * @param since when it was first seen to wait for one, in the machine's nanoseconds
     * @param seen whether its stock held a key at a look
     */
    private record KeyLooks(long since, boolean seen) {

        KeyLooks over() {
            return new KeyLooks(since, true);
        }
    }

    /** One pass over a project's runs. */
    OfferStarts.Next pass(final String project) {
        if (!projects.known(project)) {
            return OfferStarts.Next.DONE;
        }
        final OfferStarts rule = rule(project);
        final WorkRun work = projects.work(project);
        // First, so the offers of the orders made now are started in this pass.
        final boolean ordersWait = ordersLeft(project);
        // Before the marks of releases cut off are settled, which would take a new issue's away.
        final boolean splitsWait = splitsLeft(work);
        final Snapshot snapshot = work.snapshot();
        final Set<String> present = new HashSet<>();
        snapshot.runs().values().forEach(run -> present.add(run.id()));
        final boolean first;
        synchronized (this) {
            first = !seenPlans.containsKey(project);
        }
        if (first) {
            // A plan that ended while no planner ran, or whose end Porelo did not take before the
            // last planner stopped, may have no run left that names it.
            rule.plansEnded(
                    project,
                    work.endedPlans(
                            work.allPlans().stream()
                                    .map(Plans::id)
                                    .collect(java.util.stream.Collectors.toSet())));
        }
        final Set<String> plans;
        synchronized (this) {
            // A plan whose last run a new order replaced is named by no run any more, and its end
            // still ends its stock.
            final Set<String> named = seenPlans.computeIfAbsent(project, name -> new HashSet<>());
            snapshot.runs().values().stream()
                    .map(Run::plan)
                    .filter(java.util.Objects::nonNull)
                    .forEach(named::add);
            plans = Set.copyOf(named);
        }
        final Set<String> endedPlans = work.endedPlans(plans);
        final Board board = projects.store(project).board();
        final OfferStarts.Waiting waiting =
                OfferStarts.waiting(snapshot, board, work.rules().current(), endedPlans);
        waiting.skipped()
                .forEach(
                        line ->
                                LOG.warn(
                                        "An offer of project {} cannot be started: {}",
                                        LogText.of(project),
                                        LogText.of(line)));
        final List<String> over = new ArrayList<>(waiting.ended());
        synchronized (this) {
            // A run replaced by a new order or dropped with its story is gone from the record, and
            // no offer of it can start any more.
            final Set<String> before = seen.put(project, present);
            if (before != null) {
                before.stream().filter(id -> !present.contains(id)).forEach(over::add);
            }
        }
        rule.runsEnded(project, over);
        rule.plansEnded(project, endedPlans);
        rule.offersVoid(project, waiting.voided());
        // A candidate has no refusal in the record: one written there before was taken off since.
        for (final OfferStarts.Candidate candidate : waiting.candidates()) {
            if (refusalKept.remove(List.of(project, key(candidate)))) {
                rule.again(project, key(candidate));
            }
        }
        // Taken for a start that its plan's end kept from being sent: nobody works on the issues.
        waiting.left().forEach(work::oweTake);
        final List<OfferStarts.Candidate> candidates = new ArrayList<>();
        final Map<String, Offered> assistants;
        synchronized (this) {
            waiting.candidates()
                    .forEach(
                            candidate ->
                                    candidates.add(
                                            pressed.contains(candidate.offered().offer())
                                                    ? new OfferStarts.Candidate(
                                                            candidate.offered(),
                                                            candidate.rerun(),
                                                            candidate.run(),
                                                            true,
                                                            candidate.barred(),
                                                            candidate.plan(),
                                                            candidate.goesOnIn(),
                                                            candidate.display())
                                                    : candidate));
            assistants = new LinkedHashMap<>(boardAssistants.getOrDefault(project, Map.of()));
        }
        // A start whose story left its pre-analysis, or that a newer one replaced, never begins.
        final Set<String> givenUp = new HashSet<>();
        assistants
                .keySet()
                .forEach(
                        offer -> {
                            if (PreAnalysisSettling.owns(snapshot, board, offer)
                                    == PreAnalysisSettling.Owns.NO) {
                                givenUp.add(offer);
                            }
                        });
        assistants.values().stream()
                .filter(assistant -> !givenUp.contains(assistant.offer()))
                .forEach(
                        assistant ->
                                candidates.add(
                                        new OfferStarts.Candidate(
                                                assistant,
                                                null,
                                                assistant.offer(),
                                                true,
                                                null,
                                                null,
                                                null,
                                                TaskNames.ASSISTANT)));
        final @Nullable PlanStarts plan;
        synchronized (this) {
            plan = placings.get(project);
        }
        // Read before the pass takes its locks: one read of the task records for every plan.
        if (plan != null) {
            plan.measure();
        }
        runOffers.put(project, waiting.candidates().stream().map(OfferStarter::key).toList());
        final PlacedOffers.@Nullable Decision before = rule.placed(project);
        final Map<String, StartResult> stood = results(rule, project, assistants.keySet());
        givenUp.forEach(offer -> rule.givenUp(project, offer, LEFT));
        final OfferStarts.Next next =
                rule.pass(
                        project,
                        ReleaseRepositories.ownRepository(board),
                        candidates,
                        candidate -> wanted(project, candidate),
                        named -> startsNothing(work, named));
        if (!standing(before).equals(standing(rule.placed(project)))) {
            measured.accept(project);
        }
        if (!stood.equals(results(rule, project, assistants.keySet()))) {
            assistantsMoved.accept(project);
            settling.accept(project);
        }
        // Before anything that may fail, so the planner does not start itself anew meanwhile.
        final @Nullable Instant until =
                rule.unrecordedUntil(project, each -> wanted(project, each));
        synchronized (this) {
            if (until == null) {
                unrecorded.remove(project);
            } else {
                unrecorded.put(project, until);
            }
        }
        // Written once the pass let go of its locks, so a slow or failed write holds no start.
        if (plan != null) {
            plan.write(
                    line ->
                            LOG.warn(
                                    "The plan of project {}: {}",
                                    LogText.of(project),
                                    LogText.of(line)));
        }
        // A plan that ended, whatever ended it, frees its issues not built; nothing is written
        // while no such field stands.
        projects.work(project).clearEndedMarks();
        rule.problems()
                .forEach(
                        line ->
                                LOG.warn(
                                        "An offer of project {} was not handled: {}",
                                        LogText.of(project),
                                        LogText.of(line)));
        synchronized (this) {
            assistants
                    .keySet()
                    .removeIf(
                            offer -> {
                                final StartResult result = rule.result(project, offer);
                                return result instanceof StartResult.Started
                                        || result instanceof StartResult.Refused;
                            });
            final Map<String, Offered> kept = boardAssistants.get(project);
            if (kept != null) {
                kept.keySet().removeIf(offer -> !assistants.containsKey(offer));
            }
        }
        return until == null && !ordersWait && !splitsWait ? next : OfferStarts.Next.AGAIN;
    }

    private static Map<String, StartResult> results(
            final OfferStarts rule, final String project, final Set<String> offers) {
        final Map<String, StartResult> results = new HashMap<>();
        offers.forEach(offer -> results.put(offer, rule.result(project, offer)));
        return results;
    }

    /** The bounds each measured plan reached, by its id; the sums, which grow, left out. */
    private static Map<String, List<String>> standing(
            final PlacedOffers.@Nullable Decision decision) {
        final Map<String, List<String>> standing = new HashMap<>();
        if (decision != null) {
            for (final String plan : decision.measured()) {
                final @Nullable PlanUsage over = decision.overBound().get(plan);
                standing.put(
                        plan,
                        over == null
                                ? List.of()
                                : over.reached().stream()
                                        .map(used -> String.valueOf(used.model()))
                                        .toList());
            }
        }
        return standing;
    }

    /** Goes on with the splits left; whether one is left that nothing else will tell of. */
    private static boolean splitsLeft(final WorkRun work) {
        final @Nullable PlanSplits splits = work.splits();
        return splits != null && splits.resume();
    }

    /**
     * Makes the orders a missing function kept unmade once Porelo offers it; whether some still
     * wait. A failure is told and asked again, and keeps no offer back.
     */
    private boolean ordersLeft(final String project) {
        try {
            return service.ordersLeft(project);
        } catch (final RuntimeException failed) {
            LOG.warn(
                    "The orders left of the released plans of project {} were not made: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(failed)));
            return true;
        }
    }

    /**
     * Whether the offer still waits when its turn comes: an assistant not given up, or an offer its
     * run, neither stopped nor halted, still holds offered with no refusal. The record is read
     * afresh, since a person may stop the run or replace its offers while a pass is under way.
     */
    private boolean wanted(final String project, final OfferStarts.Candidate candidate) {
        synchronized (this) {
            if (closed) {
                return false;
            }
            if (boardAssistants.getOrDefault(project, Map.of()).containsKey(key(candidate))) {
                return true;
            }
        }
        if (!projects.known(project)) {
            return false;
        }
        for (final Run run : projects.work(project).snapshot().runs().values()) {
            if (run.stopped() || run.halted()) {
                continue;
            }
            for (final Offer each : run.offers()) {
                if (each.id().equals(key(candidate))) {
                    return each.status().equals("OFFERED")
                            && each.startRefusal() == null
                            && each.refusal() == null;
                }
            }
        }
        return false;
    }

    /** Whether a plan ended or cannot be read by now, so that nothing of it is sent to Start. */
    private static boolean startsNothing(final WorkRun work, final String plan) {
        if (!work.endedPlans(Set.of(plan)).isEmpty()) {
            return true;
        }
        try {
            final @Nullable Plans plans = work.plans(plan);
            if (plans != null) {
                plans.forStarts();
            }
            return false;
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    private static String key(final OfferStarts.Candidate candidate) {
        return candidate.offered().offer();
    }

    @Override
    public PlacedOffers.@Nullable Decision placed(final String project) {
        return rule(project).placed(project);
    }

    @Override
    public List<String> signInsWanted(final String project) {
        final Set<String> agents = new java.util.LinkedHashSet<>();
        for (final String offer : runOffers.getOrDefault(project, List.of())) {
            if (result(project, offer) instanceof StartResult.Waiting waiting
                    && waiting.agent() != null) {
                agents.add(waiting.agent());
            }
        }
        return List.copyOf(agents);
    }

    private OfferStarts rule(final String project) {
        synchronized (this) {
            return rules.computeIfAbsent(
                    project,
                    name ->
                            new OfferStarts(
                                    starts,
                                    lookup,
                                    report -> refused(name, report),
                                    machine,
                                    stockEnds,
                                    holds,
                                    new OfferStarts.KeyAsk(
                                            keyWait, Clock.systemUTC(), service::asksForKey),
                                    placings.computeIfAbsent(name, this::placing),
                                    takes(name),
                                    places.apply(name),
                                    () -> projects.work(name).offeredFunctions(),
                                    offer -> memory.look(offer),
                                    signIns));
        }
    }

    /** Takes each offer's issues on the project's board through its work run, before its Start. */
    private OfferTakes takes(final String project) {
        return new OfferTakes() {
            @Override
            public Take take(final String name, final String offer) {
                final boolean assistant;
                synchronized (OfferStarter.this) {
                    assistant = boardAssistants.getOrDefault(project, Map.of()).containsKey(offer);
                }
                final WorkRun work = projects.work(project);
                if (assistant) {
                    // It stands in no run, so it takes nothing on the board; its story is read
                    // right before each Start, since it may have left since the pass began.
                    return switch (PreAnalysisSettling.owns(
                            work.snapshot(), projects.store(project).board(), offer)) {
                        case YES -> new Take.Free();
                        case NO -> new Take.Lost(LEFT);
                        case UNREAD -> new Take.Later("the board is not read");
                    };
                }
                // Given back, its issues stay free while the homeserver its chat needs is being
                // taken out, so they do not move back and forth on the board.
                if (rule(project).result(project, offer) instanceof StartResult.Waiting waiting
                        && waiting.on() == StartResult.WaitsOn.CONVERSATION_UNREACHABLE
                        && work.homeserverRemoving()
                        && claim(work, offer) == null) {
                    return new Take.Later("the homeserver is being taken out");
                }
                return work.take(offer);
            }

            @Override
            public boolean unanswered(final String name, final String offer) {
                final @Nullable Claim claim = claim(projects.work(project), offer);
                return claim != null && claim.startSent() && !claim.owedBack();
            }

            @Override
            public boolean sent(
                    final String name,
                    final String offer,
                    final java.time.@Nullable Instant releaseEnd) {
                return projects.work(project).startSent(offer, releaseEnd);
            }

            @Override
            public boolean releaseSeen(
                    final String name, final String offer, final java.time.Instant end) {
                return projects.work(project).releaseSeen(offer, end);
            }

            @Override
            public java.time.@Nullable Instant releaseEnd(final String name, final String offer) {
                return projects.work(project).releaseEnd(offer);
            }

            @Override
            public boolean unsent(final String name, final String offer) {
                return projects.work(project).startUnsent(offer);
            }

            @Override
            public void owe(final String name, final String offer) {
                projects.work(project).oweTake(offer);
            }
        };
    }

    /** The take the record holds of an offer, or null where it holds none. */
    private static @Nullable Claim claim(final WorkRun work, final String offer) {
        for (final Run run : work.snapshot().runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    return each.claim();
                }
            }
        }
        return null;
    }

    /**
     * How the project's running plan decides which offers start: its placements and the plan's
     * reasons, which are written to the plan's log by the planner after each pass.
     */
    private PlanStarts placing(final String project) {
        return new PlanStarts(
                new PlanGroups(
                        () -> {
                            final List<org.fuin.porelo.planner.core.plan.Plan> read =
                                    new ArrayList<>();
                            final Set<String> unread = new HashSet<>();
                            for (final Plans plans : projects.work(project).allPlans()) {
                                // Nothing of a plan not read starts; the other plans start on.
                                final org.fuin.porelo.planner.core.plan.@Nullable Plan plan;
                                try {
                                    plan = plans.forStarts();
                                } catch (final RuntimeException failed) {
                                    unread.add(plans.id());
                                    // Its offers are asked again every few seconds: told once.
                                    if (unreadPlans.add(List.of(project, plans.id()))) {
                                        unread(project, plans, "read for its starts", failed);
                                    }
                                    continue;
                                }
                                unreadPlans.remove(List.of(project, plans.id()));
                                if (plan != null) {
                                    read.add(plan);
                                }
                            }
                            return new PlanGroups.Standing(read, unread);
                        },
                        run -> PlanGroups.storyOf(projects.work(project).snapshot(), run),
                        run -> PlanGroups.planOf(projects.work(project).snapshot(), run)),
                () ->
                        new PlanStarts.Conditions(
                                projects.store(project)
                                        .board()
                                        .faults()
                                        .contains(StoreException.VaultLocked.FAULT),
                                // Read from the same answer as the holds of this pass.
                                holds.usage(),
                                recordsRead.getAsBoolean(),
                                projects.work(project).releases().ordersLack()),
                plans -> PlanUsages.of(project, projects.work(project), plans, records),
                standing -> {
                    for (final Plans plans : projects.work(project).allPlans()) {
                        try {
                            plans.held(standing.apply(plans.id()));
                        } catch (final RuntimeException failed) {
                            unread(project, plans, "told why it starts nothing", failed);
                        }
                    }
                },
                deputies.apply(project),
                Clock.systemUTC());
    }

    /** Tells that one plan of a project failed, the project's other plans going on. */
    private static void unread(
            final String project,
            final Plans plans,
            final String what,
            final RuntimeException failed) {
        if (PlanStore.Unavailable.toldAtOpening(failed)) {
            return;
        }
        LOG.warn(
                "The plan {} of project {} was not {}: {}",
                LogText.of(plans.id()),
                LogText.of(project),
                what,
                LogText.of(failed.getClass().getSimpleName() + ": " + failed.getMessage()));
    }

    private void refused(final String project, final Report report) {
        synchronized (this) {
            // An assistant's offer stands in no run; its refusal is the answer to its request.
            if (boardAssistants.getOrDefault(project, Map.of()).containsKey(report.offer())) {
                LOG.info("Porelo refused an assistant of project {}.", LogText.of(project));
                return;
            }
        }
        if (!inARun(project, report.offer())) {
            LOG.info(
                    "The refusal of an offer of project {} is not reported: no run holds it.",
                    LogText.of(project));
            return;
        }
        final Run run = service.reported(project, report.offer(), report).work();
        // Not each refusal is kept, and one that is not must never have its offer sent again.
        if (run.offers().stream()
                .anyMatch(
                        offer ->
                                offer.id().equals(report.offer())
                                        && offer.startRefusal() != null)) {
            refusalKept.add(List.of(project, report.offer()));
        }
    }

    private boolean inARun(final String project, final String offer) {
        return projects.work(project).snapshot().runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .anyMatch(each -> each.id().equals(offer));
    }

    /**
     * @return whether no pass that starts offers is under way, a project whose offer waits for
     *     Porelo between two passes included, and the record names each task just started, which a
     *     planner started anew could start twice otherwise
     */
    synchronized boolean idle() {
        final Instant now = Instant.now();
        return inPass.isEmpty() && unrecorded.values().stream().noneMatch(now::isBefore);
    }

    /**
     * Closes the starter when no pass that starts offers is under way, in the same step as the
     * check, so no pass can begin between the two.
     *
     * @return whether it was idle and is now closed
     */
    synchronized boolean closeIfIdle() {
        if (!idle()) {
            return false;
        }
        closed = true;
        notifyAll();
        return true;
    }

    @Override
    public void close() {
        final List<CompletableFuture<Void>> pending = new ArrayList<>();
        final List<String> names;
        synchronized (this) {
            closed = true;
            waiters.values().forEach(pending::addAll);
            waiters.clear();
            flying.values().forEach(pending::addAll);
            flying.clear();
            names = List.copyOf(rules.keySet());
            notifyAll();
        }
        pending.forEach(waiter -> waiter.complete(null));
        // A press not settled is not kept over the restart, so its keys are given back.
        for (final String project : names) {
            try {
                rule(project).endPresses(project);
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "The keys of unsettled presses of project {} were not given back: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
        }
    }
}
