package org.fuin.porelo.planner.core.porelo;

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
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Hands each offer of an ordered run that the planner starts, the unattended ones and those the
 * person pressed for, to Porelo's Start once, with the offer's id as its caller key, so a start
 * whose answer was lost, or one a crash cut off, is found again by that key and never made twice.
 */
public final class OfferStarts {

    /** The run length of a start, in minutes, which Porelo bounds the task's run by. */
    public static final int RUN_MINUTES = 240;

    /** The name of the planner's own refusal where it starts no task of an offer. */
    public static final String NOT_STARTED = "NotStartedByPlanner";

    /**
     * The name of the planner's own refusal of an offer whose Start it sent before it stopped and
     * whose task Porelo does not know: the person judges it, and its take is not owed back.
     */
    public static final String START_UNKNOWN = "StartUnknown";

    /**
     * The name of a refusal after which no Start of the offer is possible any more, as an earlier
     * try failed and used its key: the offer ends, and the person's next start has a new key.
     */
    public static final String KEY_USED = "CallerKeyUsed";

    /** Porelo's refusal of an input, one of a function it does not offer among them. */
    private static final String INVALID_INPUT = "InvalidParameter";

    /** Porelo's refusal of a start at a pull request whose head is not the task's push. */
    private static final String ANOTHERS = "NotTheTasksPush";

    /** Porelo's refusal of a start at the task's own pull request where none is open. */
    private static final String NONE_OPEN = "NoPullRequest";

    /**
     * An offer that waits to be started.
     *
     * @param offered the offer
     * @param rerun the task an author's rework runs again, or null for a new task
     * @param run the planner's id of the run the offer belongs to
     * @param pressed whether the person pressed the start of this one offer (With you, the
     *     assistant), which draws from a stock of its own
     * @param barred why the planner starts no task of the offer, or null where nothing bars it
     * @param plan the plan whose stock the offer draws a key from, or null for the stock of its run
     * @param goesOnIn the address of the open pull request it goes on in as a new task, or null
     * @param display the name a person is shown for its task, or null for none
     */
    public record Candidate(
            Offered offered,
            @Nullable String rerun,
            String run,
            boolean pressed,
            @Nullable String barred,
            @Nullable String plan,
            @Nullable String goesOnIn,
            @Nullable String display) {

        /**
         * A candidate that goes on in no pull request of another task.
         *
         * @param offered the offer
         * @param rerun the task an author's rework runs again, or null for a new task
         * @param run the planner's id of the run the offer belongs to
         * @param pressed whether the person pressed the start of this one offer
         * @param barred why the planner starts no task of the offer, or null
         * @param plan the plan whose stock the offer draws a key from, or null
         */
        public Candidate(
                final Offered offered,
                final @Nullable String rerun,
                final String run,
                final boolean pressed,
                final @Nullable String barred,
                final @Nullable String plan) {
            this(offered, rerun, run, pressed, barred, plan, null, null);
        }

        /** A candidate nothing bars. */
        public Candidate(
                final Offered offered,
                final @Nullable String rerun,
                final String run,
                final boolean pressed) {
            this(offered, rerun, run, pressed, null, null);
        }
    }

    /**
     * How an offer that finds no certified key in its stock, or none released for it, asks the
     * person.
     *
     * @param after how long the offer waits for a key before it asks, one polling period
     * @param clock tells the time the wait is measured by
     * @param asks takes each offer that waited that long, at each pass from then on
     */
    public record KeyAsk(Duration after, Clock clock, Asks asks) {}

    /** Asks the person for the key an offer waits for. */
    @FunctionalInterface
    public interface Asks {
        /**
         * Asks for one offer.
         *
         * @param project the project's name
         * @param offer the offer's id
         * @param on what it waits for now: no key left, or none released for it
         */
        void ask(String project, String offer, StartResult.WaitsOn on);
    }

    /** Whether the pass leaves something to try again. */
    public enum Next {
        /** Every candidate is started, found, refused or not the planner's to start. */
        DONE,
        /**
         * An offer waits on Porelo: no answer, a hold or a missing key; try again after a pause.
         */
        AGAIN
    }

    /**
     * What a snapshot's runs ask to be started or ended.
     *
     * @param candidates the offers of runs that go on, OFFERED and not refused
     * @param ended the ids of the runs that are stopped, which no offer can start again
     * @param skipped why an offer was left out that cannot be started, one line each
     * @param voided the ids of the offers no start can reach: those that went void, and those of an
     *     ended plan no start was sent for
     * @param left the ids of the offers among them whose issues were taken before their plan ended
     *     and are not owed back yet
     */
    public record Waiting(
            List<Candidate> candidates,
            List<String> ended,
            List<String> skipped,
            List<String> voided,
            List<String> left) {}

    /**
     * Reads which offers wait to be started and which runs are over. An offer a run made by itself
     * waits while its issue is not free on the board as it stands, as the served starts do.
     *
     * @param snapshot the work record
     * @param board the board as it stands
     * @param work the project's work rules
     * @param endedPlans the ids of the plans known to have ended, of which nothing starts any more
     * @return the offers to start, the runs that are over and the offers that went void
     */
    public static Waiting waiting(
            final org.fuin.porelo.planner.core.work.Snapshot snapshot,
            final Board board,
            final Work work,
            final Set<String> endedPlans) {
        final List<Candidate> candidates = new ArrayList<>();
        final List<String> ended = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        final List<String> voided = new ArrayList<>();
        final List<String> left = new ArrayList<>();
        final Set<String> agents = agentsOffered(board, work);
        for (final org.fuin.porelo.planner.core.work.Run run : snapshot.runs().values()) {
            if (run.stopped()) {
                ended.add(run.id());
                continue;
            }
            run.offers().stream()
                    .filter(offer -> offer.status().equals("VOID"))
                    .forEach(offer -> voided.add(offer.id()));
            // A halted run goes on where a person moves one of its issues, so its stock stays.
            if (run.halted()) {
                continue;
            }
            if (spent(run, board, work)) {
                ended.add(run.id());
                continue;
            }
            final boolean over = run.plan() != null && endedPlans.contains(run.plan());
            for (final org.fuin.porelo.planner.core.work.Offer offer : run.offers()) {
                if (StartRule.waits(run, offer, board, work)) {
                    // A Start sent before the plan ended may have made its task, so it is settled.
                    final org.fuin.porelo.planner.core.work.@Nullable Claim taken = offer.claim();
                    if (over && (taken == null || !taken.startSent())) {
                        voided.add(offer.id());
                        if (taken != null && !taken.owedBack()) {
                            left.add(offer.id());
                        }
                        continue;
                    }
                    final Offered offered = new Offered(offer.id(), offer.arguments());
                    final String agent = offer.arguments().agent();
                    try {
                        candidates.add(
                                new Candidate(
                                        offered,
                                        offered.rerun(run.places(), snapshot.builds()),
                                        run.id(),
                                        false,
                                        agents.contains(agent)
                                                ? null
                                                : "No work rule offers the agent " + agent + ".",
                                        run.plan(),
                                        null,
                                        TaskNames.offer(offer, board)));
                    } catch (final IllegalStateException unplaced) {
                        skipped.add("offer " + offer.id() + ": " + unplaced.getMessage());
                    }
                }
            }
        }
        return new Waiting(candidates, ended, skipped, voided, left);
    }

    /**
     * Whether a run that goes on has nothing left to draw a key for: no offer of it waits, works or
     * waits for its landing, no work waits at a kept place or is held back, and no issue of its
     * story, or the run's own issue of no story, stands in a state its rule starts from. What the
     * board does not show is no proof, so a story, an issue or a rule it lacks keeps the stock.
     *
     * @param run the run
     * @param board the board as it stands
     * @param work the project's work rules
     * @return whether the run is over
     */
    public static boolean spent(
            final org.fuin.porelo.planner.core.work.Run run, final Board board, final Work work) {
        if (run.pending() != null || !run.places().isEmpty() || !run.heldBack().isEmpty()) {
            return false;
        }
        for (final org.fuin.porelo.planner.core.work.Offer offer : run.offers()) {
            final String status = offer.status();
            final org.fuin.porelo.planner.core.work.Ended ended = offer.ended();
            if (status.equals("OFFERED")
                    || status.equals("STARTED")
                    || status.equals("ENDED")
                            && ended != null
                            && ended.finished()
                            && ended.landed().isEmpty()
                            && ended.neverLands() == null) {
                return false;
            }
        }
        final org.fuin.porelo.planner.core.WorkRule rule =
                org.fuin.porelo.planner.core.WorkRules.check(board.workflow(), work)
                        .rules()
                        .get(run.to());
        if (rule == null) {
            return false;
        }
        final List<String> issues;
        if (run.ofNoStory()) {
            issues = List.of(run.story());
        } else {
            final org.fuin.porelo.planner.store.Story story = board.story(run.story()).orElse(null);
            if (story == null || !story.issuesWhole()) {
                return false;
            }
            issues = story.issues();
        }
        for (final String id : issues) {
            final org.fuin.porelo.planner.store.Issue issue = board.issue(id).orElse(null);
            if (issue == null || rule.from().contains(issue.state())) {
                return false;
            }
        }
        return true;
    }

    /** Every agent a sound work rule offers for some risk. */
    private static Set<String> agentsOffered(final Board board, final Work work) {
        final Set<String> agents = new HashSet<>();
        for (final Map.Entry<String, org.fuin.porelo.planner.core.WorkRule> rule :
                org.fuin.porelo.planner.core.WorkRules.check(board.workflow(), work)
                        .rules()
                        .entrySet()) {
            for (final org.fuin.porelo.planner.store.Risk risk :
                    org.fuin.porelo.planner.store.Risk.values()) {
                agents.addAll(
                        org.fuin.porelo.planner.core.Choice.of(rule.getKey(), rule.getValue(), risk)
                                .offered()
                                .keySet());
            }
        }
        return agents;
    }

    /**
     * How the running plan decides which offers start now, read and decided in one step at each
     * pass.
     */
    @FunctionalInterface
    public interface Placing {
        /**
         * Decides which offers are handed to Start.
         *
         * @param candidates the offers nobody pressed for that wait to be started, in order
         * @param inFlight the ids of the offers whose Start was called and not answered
         * @param starts what Porelo said of the account's starts holds at this pass
         * @param missing the functions the offers of plans need that Porelo does not offer
         * @return the decision, or null where no plan runs, so every offer goes on as without one
         */
        PlacedOffers.@Nullable Decision decide(
                List<Candidate> candidates,
                Set<String> inFlight,
                StartsHolds.Held starts,
                List<String> missing);

        /**
         * Whether a group of a plan is kept by now though the pass let it go, as the plan's deputy
         * ceased to live meanwhile.
         *
         * @param plan the plan's id
         * @return whether it is
         */
        default boolean later(final String plan) {
            return false;
        }

        /**
         * @return whether each plan's stock keeps one key for its deputy, which no offer draws
         */
        default boolean keepsKey() {
            return false;
        }
    }

    /** Why the planner starts no task of an offer, and whether that is told on the offer. */
    private record Not(String detail, boolean told) {}

    /**
     * One pass in which every candidate still waits.
     *
     * @param project the project's name
     * @param candidates its offers not started, in the order the runs hold them
     * @return whether to come back
     */
    public Next pass(final String project, final List<Candidate> candidates) {
        return pass(project, candidates, each -> true);
    }

    /** How often the stock of a plan whose offers wait is read. */
    private static final Duration STOCK_LOOK = Duration.ofMinutes(1);

    private final PoreloStarts starts;
    private final TaskLookup lookup;
    private final Consumer<Report> refusals;
    private final String machine;
    private final StockEnds stockEnds;
    private final StartsHolds holds;
    private final KeyAsk keyAsk;
    private final Map<List<String>, Instant> keyless = new HashMap<>();
    private final Set<List<String>> settled = new HashSet<>();
    // Read by the call that waits for the first pass while that pass is inside Start.
    private final Map<List<String>, StartResult> results =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<List<String>, String> runOf = new HashMap<>();
    private final Map<List<String>, Report> unreported = new LinkedHashMap<>();
    private final Set<List<String>> pressing = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final List<String> problems = new ArrayList<>();
    private final @Nullable Placing placing;
    private final OfferTakes takes;
    private final StartPlaces places;
    private final OfferedFunctions functions;
    private final MemoryLooks memory;
    private final SignInWaits signIns;

    /** The offers whose pull request ended under their Start, decided anew in the same pass. */
    private final Set<List<String>> anew = new HashSet<>();

    /**
     * The Starts at a decided place that made no task while the record still says they were sent,
     * as a save of the run was on its way: that is written before anything of the offer is decided
     * or sent again.
     */
    private final Map<List<String>, Unwritten> unwritten = new HashMap<>();

    /**
     * The offers waiting for a sign-in of which the record still says their Start was sent. Unlike
     * {@link #unwritten} that holds nothing up: the wait and its give-back go on meanwhile.
     */
    private final Set<List<String>> stillSaidSent = new HashSet<>();

    // Read by the board's answer while a pass decides anew.
    private final Map<String, PlacedOffers.Decision> placed =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<List<String>, Candidate> inFlight = new HashMap<>();
    // The offers whose Start this life of the planner sent after their take.
    private final Set<List<String>> sentHere = new HashSet<>();
    // Since when a taken offer's Start waits on Porelo, and those owed back after that wait.
    private final Map<List<String>, Instant> takenWaits = new HashMap<>();
    // Since when Porelo is known to run the task of an offer, for the time the record may lag.
    private final Map<List<String>, Begun> begun = new HashMap<>();
    // The offers whose last Start found no certified key.
    private final Set<List<String>> noKey = new HashSet<>();
    // The offers whose last Start Porelo refused as not released, each with what was read of its
    // stock before it, or null where nothing was read yet.
    private final Map<List<String>, KeyStocks.@Nullable StockLeft> notReleased = new HashMap<>();
    // The offers whose last Start Porelo refused for too little memory.
    private final Set<List<String>> shortOfMemory = new HashSet<>();
    // What this pass read of each stock, by project and purpose; a start that drew from it counts
    // one key less there.
    private final Map<List<String>, KeyStocks.StockLeft> reads = new HashMap<>();
    // When the stock of a plan that is held or waits was last read, by project and purpose.
    private final Map<List<String>, Instant> looked = new HashMap<>();
    // The latest release end handed to the record, by project and run.
    private final Map<List<String>, Instant> endsKept = new HashMap<>();
    // The latest release end the record could not take yet, by project and run.
    private final Map<List<String>, Instant> endsOwed = new HashMap<>();
    // Each project's own repository, as its last pass was told it.
    private final Map<String, String> owns = new HashMap<>();
    // Not a monitor: a pass lets it go while its take writes to the store.
    private final java.util.concurrent.locks.ReentrantLock monitor =
            new java.util.concurrent.locks.ReentrantLock();

    /**
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk) {
        this(starts, lookup, refusals, machine, stockEnds, holds, keyAsk, null);
    }

    /**
     * A starter whose offers the running plan places.
     *
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     * @param placing decides from the running plan's placements which offers start now, or null
     *     where every offer starts as it waits
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk,
            final @Nullable Placing placing) {
        this(starts, lookup, refusals, machine, stockEnds, holds, keyAsk, placing, OfferTakes.NONE);
    }

    /**
     * A starter that takes each offer's issues on the board right before its Start.
     *
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     * @param placing decides from the running plan's placements which offers start now, or null
     *     where every offer starts as it waits
     * @param takes takes an offer's issues on the board and keeps its Start sent in the record
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk,
            final @Nullable Placing placing,
            final OfferTakes takes) {
        this(
                starts,
                lookup,
                refusals,
                machine,
                stockEnds,
                holds,
                keyAsk,
                placing,
                takes,
                StartPlaces.NONE);
    }

    /**
     * A starter that decides before each Start whether an issue's work goes on in the task that
     * built it last.
     *
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     * @param placing decides from the running plan's placements which offers start now, or null
     *     where every offer starts as it waits
     * @param takes takes an offer's issues on the board and keeps its Start sent in the record
     * @param places decides where an offer starts
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk,
            final @Nullable Placing placing,
            final OfferTakes takes,
            final StartPlaces places) {
        this(
                starts,
                lookup,
                refusals,
                machine,
                stockEnds,
                holds,
                keyAsk,
                placing,
                takes,
                places,
                OfferedFunctions.UNSAID);
    }

    /**
     * A starter that keeps back each offer this machine's Porelo cannot carry.
     *
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     * @param placing decides from the running plan's placements which offers start now, or null
     *     where every offer starts as it waits
     * @param takes takes an offer's issues on the board and keeps its Start sent in the record
     * @param places decides where an offer starts
     * @param functions which functions Porelo offers, asked once at each pass with offers waiting
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk,
            final @Nullable Placing placing,
            final OfferTakes takes,
            final StartPlaces places,
            final OfferedFunctions functions) {
        this(
                starts,
                lookup,
                refusals,
                machine,
                stockEnds,
                holds,
                keyAsk,
                placing,
                takes,
                places,
                functions,
                MemoryLooks.NONE,
                SignInAsks.NONE);
    }

    /**
     * A starter that asks whether memory is still short, or the agent still not signed in, before
     * it takes an offer again.
     *
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     * @param holds what Porelo says keeps the starts back, read at each pass
     * @param keyAsk how an offer that finds no certified key asks the person
     * @param placing decides from the running plan's placements which offers start now, or null
     *     where every offer starts as it waits
     * @param takes takes an offer's issues on the board and keeps its Start sent in the record
     * @param places decides where an offer starts
     * @param functions which functions Porelo offers, asked once at each pass with offers waiting
     * @param memory whether memory is still short for an offer refused for it
     * @param signIns how the agents are signed in, asked at most once a pass and only where an
     *     offer waits for one, and how often such an offer is tried
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds,
            final StartsHolds holds,
            final KeyAsk keyAsk,
            final @Nullable Placing placing,
            final OfferTakes takes,
            final StartPlaces places,
            final OfferedFunctions functions,
            final MemoryLooks memory,
            final SignInAsks signIns) {
        this.memory = memory;
        this.signIns = new SignInWaits(signIns, keyAsk.clock());
        this.functions = functions;
        this.places = places;
        this.takes = takes;
        this.placing = placing;
        this.keyAsk = keyAsk;
        this.holds = holds;
        this.stockEnds = stockEnds;
        this.starts = starts;
        this.lookup = lookup;
        this.refusals = refusals;
        this.machine = machine;
    }

    /**
     * Tells that plans ended, so the stock all runs of each drew from ends, once in each life of
     * the planner, and again where Porelo did not answer. The end of one of its runs ends nothing
     * of it.
     *
     * @param project the project's name
     * @param plans the ids of the plans that ended
     */
    public void plansEnded(final String project, final java.util.Collection<String> plans) {
        for (final String plan : plans) {
            stockEnds.ended(project, StockPurposes.plan(plan));
        }
    }

    /**
     * Tells that runs are over, so the own stock of each ends, once in each life of the planner,
     * and again where Porelo did not answer, and what was kept of their offers is dropped.
     *
     * @param project the project's name
     * @param runs the planner's ids of the runs that ended
     */
    public void runsEnded(final String project, final java.util.Collection<String> runs) {
        monitor.lock();
        try {
            for (final String run : runs) {
                stockEnds.ended(project, StockPurposes.plan(run));
                endsKept.remove(List.of(project, run));
                endsOwed.remove(List.of(project, run));
            }
            final Set<List<String>> gone = new HashSet<>();
            runOf.forEach(
                    (key, run) -> {
                        if (key.get(0).equals(project) && runs.contains(run)) {
                            gone.add(key);
                        }
                    });
            gone.forEach(
                    key -> {
                        // A press of an offer whose run is over has no work left to draw for.
                        if (pressing.contains(key)) {
                            stockEnds.ended(project, StockPurposes.press(key.get(1)));
                        }
                        runOf.remove(key);
                        settled.remove(key);
                        results.remove(key);
                        unreported.remove(key);
                        pressing.remove(key);
                        keyless.remove(key);
                        inFlight.remove(key);
                        sentHere.remove(key);
                        unwritten.remove(key);
                        stillSaidSent.remove(key);
                        takenWaits.remove(key);
                        begun.remove(key);
                        noKey.remove(key);
                        notReleased.remove(key);
                        shortOfMemory.remove(key);
                        signIns.forget(order -> order.subList(0, 2).equals(key));
                    });
        } finally {
            monitor.unlock();
        }
    }

    /**
     * What the running plan decided at the project's last pass.
     *
     * @param project the project's name
     * @return the decision, or null where no plan ran at that pass or no pass decided yet
     */
    public PlacedOffers.@Nullable Decision placed(final String project) {
        return placed.get(project);
    }

    /**
     * Tells that offers went void, so the stock of each press among them ends, once.
     *
     * @param project the project's name
     * @param offers the offers' ids
     */
    public void offersVoid(final String project, final java.util.Collection<String> offers) {
        monitor.lock();
        try {
            for (final String offer : offers) {
                final List<String> key = List.of(project, offer);
                if (pressing.remove(key)) {
                    stockEnds.ended(project, StockPurposes.press(offer));
                }
            }
        } finally {
            monitor.unlock();
        }
    }

    /**
     * Until when the planner waits for its record to name the tasks a project just started.
     *
     * @param project the project's name
     * @param wanted whether the record still offers an offer, read afresh by the caller
     * @return at most one polling period after the last of those starts, or null where the record
     *     names each of them
     */
    public @Nullable Instant unrecordedUntil(
            final String project, final Predicate<Candidate> wanted) {
        monitor.lock();
        try {
            return unrecorded(project, wanted).stream()
                    .map(each -> each.at().plus(keyAsk.after()))
                    .max(java.util.Comparator.naturalOrder())
                    .orElse(null);
        } finally {
            monitor.unlock();
        }
    }

    /** The project's offers just started that the record still offers; the others are forgotten. */
    private List<Begun> unrecorded(final String project, final Predicate<Candidate> wanted) {
        final Instant now = keyAsk.clock().instant();
        begun.entrySet()
                .removeIf(
                        each ->
                                each.getKey().get(0).equals(project)
                                        && (!now.isBefore(each.getValue().at().plus(keyAsk.after()))
                                                || !wanted.test(each.getValue().candidate())));
        return begun.entrySet().stream()
                .filter(each -> each.getKey().get(0).equals(project))
                .map(Map.Entry::getValue)
                .toList();
    }

    /** An offer whose task Porelo runs, and since when that is known. */
    private record Begun(Candidate candidate, Instant at) {}

    /**
     * Forgets what a pass found of an offer that was not settled, as the person presses for it now:
     * the planner's refusal of an offer nobody pressed is no answer to the press.
     *
     * @param project the project's name
     * @param offer the offer's id
     */
    public void forget(final String project, final String offer) {
        monitor.lock();
        try {
            final List<String> key = List.of(project, offer);
            if (!settled.contains(key)) {
                results.remove(key);
            }
        } finally {
            monitor.unlock();
        }
    }

    /**
     * Lets an offer whose start Porelo refused be sent to Start again, by the same key, as its
     * refusal was taken off the record. One whose start is not known, or that the planner itself
     * never starts, stays as it is.
     *
     * @param project the project's name
     * @param offer the offer's id
     */
    public void again(final String project, final String offer) {
        monitor.lock();
        try {
            final List<String> key = List.of(project, offer);
            if (results.get(key) instanceof StartResult.Refused refused
                    && !Set.of(START_UNKNOWN, NOT_STARTED).contains(refused.refusal().name())) {
                settled.remove(key);
                results.remove(key);
                keyless.remove(key);
                noKey.remove(key);
                notReleased.remove(key);
            }
        } finally {
            monitor.unlock();
        }
    }

    /**
     * Ends the stock of each press that is not settled, as the planner ends and forgets presses:
     * the person presses again after a restart. It never waits for a pass that is under way.
     *
     * @param project the project's name
     */
    public void endPresses(final String project) {
        for (final List<String> key : List.copyOf(pressing)) {
            if (key.get(0).equals(project)) {
                pressing.remove(key);
                stockEnds.ended(project, StockPurposes.press(key.get(1)));
            }
        }
        // The planner is ending, so no later pass would end what was just told.
        stockEnds.pass();
    }

    /**
     * Takes the lines about offers a pass could not handle, which the caller logs.
     *
     * @return the lines, emptied by the call
     */
    public List<String> problems() {
        monitor.lock();
        try {
            final List<String> taken = List.copyOf(problems);
            problems.clear();
            return taken;
        } finally {
            monitor.unlock();
        }
    }

    /**
     * One pass over the offers of a project that wait. An offer that fails is asked for again, and
     * never ends the pass for the others.
     *
     * @param project the project's name
     * @param candidates its offers not started, in the order the runs hold them
     * @param wanted whether an offer still waits when its turn comes, read afresh by the caller
     * @return whether to come back
     */
    public Next pass(
            final String project,
            final List<Candidate> candidates,
            final Predicate<Candidate> wanted) {
        return pass(project, candidates, wanted, plan -> false);
    }

    /**
     * One pass as {@link #pass(String, List, Predicate)}, in which nothing of an ended plan is sent
     * to Start any more.
     *
     * @param project the project's name
     * @param candidates its offers not started, in the order the runs hold them
     * @param wanted whether an offer still waits when its turn comes, read afresh by the caller
     * @param ended whether the plan of that id ended by now, read afresh before each Start
     * @return whether to come back
     */
    public Next pass(
            final String project,
            final List<Candidate> candidates,
            final Predicate<Candidate> wanted,
            final Predicate<String> ended) {
        return pass(project, null, candidates, wanted, ended);
    }

    /**
     * One pass as {@link #pass(String, List, Predicate, Predicate)}, which knows the project's own
     * repository: an offer that names no repository and reads no whole project starts there.
     *
     * @param project the project's name
     * @param ownRepository the project's own repository, or null where it is not known
     * @param candidates its offers not started, in the order the runs hold them
     * @param wanted whether an offer still waits when its turn comes, read afresh by the caller
     * @param ended whether the plan of that id ended by now, read afresh before each Start
     * @return whether to come back
     */
    public Next pass(
            final String project,
            final @Nullable String ownRepository,
            final List<Candidate> candidates,
            final Predicate<Candidate> wanted,
            final Predicate<String> ended) {
        monitor.lock();
        try {
            if (ownRepository == null) {
                owns.remove(project);
            } else {
                owns.put(project, ownRepository);
            }
            // Read once a pass for each stock of the project, and counted down as starts draw.
            reads.keySet().removeIf(stock -> stock.get(0).equals(project));
            signIns.pass();
            Next next = Next.DONE;
            for (final Map.Entry<List<String>, Report> again : List.copyOf(unreported.entrySet())) {
                if (again.getKey().get(0).equals(project)
                        && !report(again.getKey(), again.getValue())) {
                    next = Next.AGAIN;
                }
            }
            final StartsHolds.Held read = holds.read();
            // Asked only where something waits, and never of a Porelo that just did not answer.
            final @Nullable Set<String> offered =
                    read instanceof StartsHolds.Held.NotReadable
                                    || candidates.stream()
                                            .noneMatch(each -> waitsForStart(project, each))
                            ? null
                            : outside(functions::read);
            final Set<String> back = new HashSet<>();
            // A plan's placements count a task only once the record names it, so until then they
            // may give its place to another group of that plan. Asked before they are read.
            final List<Begun> unrecorded = unrecorded(project, wanted);
            final PlacedOffers.@Nullable Decision decision =
                    place(project, candidates, read, offered, ended);
            boolean planWide = false;
            boolean vault = false;
            if (decision != null) {
                // A group kept by the plan's own reasons alone waits as every offer does for a
                // hold.
                decision.held().stream()
                        .filter(group -> group.reasonCode() != null)
                        .forEach(group -> back.add(group.offer()));
                for (final String offer : back) {
                    // Held back, the offer was never handed to Start: it waits as ordered.
                    final List<String> key = List.of(project, offer);
                    results.remove(key);
                    keyless.remove(key);
                }
                planWide = decision.plan().startsNothing();
                vault = decision.plan().vaultLocked();
                // A held group is looked at again by itself, as a write that places it anew may
                // come before the placements it reads.
                // So is a sum not known, with no offer waiting too: the person is asked for it.
                if (planWide
                        || !decision.held().isEmpty()
                        || !decision.takenBack().isEmpty()
                        || decision.overBound().values().stream()
                                .anyMatch(usage -> !usage.known())) {
                    next = Next.AGAIN;
                }
            }
            final StartResult.WaitsOn on =
                    !read.blocksStarts() && vault
                            ? StartResult.WaitsOn.VAULT_LOCKED
                            : StartResult.WaitsOn.STARTS_HELD;
            for (final Candidate candidate : candidates) {
                final List<String> key = List.of(project, key(candidate));
                if (settled.contains(key)) {
                    continue;
                }
                if (decision != null
                        && decision.grouped().contains(key(candidate))
                        && !inFlight.containsKey(key)
                        && unrecorded.stream()
                                .anyMatch(
                                        each ->
                                                Objects.equals(
                                                        each.candidate().plan(),
                                                        candidate.plan()))) {
                    next = Next.AGAIN;
                    continue;
                }
                if (back.contains(key(candidate))) {
                    if (candidate.pressed()) {
                        // Its press's stock ends with its run or with the planner as any other's.
                        runOf.put(key, candidate.run());
                        pressing.add(key);
                    }
                    continue;
                }
                final PlanHolds.@Nullable Reasons plan =
                        decision != null && decision.grouped().contains(key(candidate))
                                ? decision.plan()
                                : null;
                // A pressed offer or one of no group waits only for what Porelo refuses anyway; a
                // usage limit keeps only the offers that start its agents.
                final boolean lookedUp =
                        decision != null && decision.lookedUp().contains(key(candidate));
                // One sent before a restart is only looked for too, once its take is read.
                final boolean onlyFound =
                        lookedUp
                                || takes.unanswered(project, key(candidate))
                                        && !sentHere.contains(key);
                // Porelo may restart alone too, while a Start of this planner is without an answer.
                final boolean searched =
                        onlyFound || read.restartAlone() && inFlight.containsKey(key);
                final String agent = candidate.offered().task().agent();
                final boolean kept =
                        plan == null
                                ? vault
                                : searched ? plan.keepsLookup(agent) : plan.startsNothing(agent);
                final boolean held = read.blocksStarts() || kept;
                try {
                    // Porelo brings its tasks back under its restart hold, so one made before is
                    // followed at once; a task not found is judged only once the hold is lifted.
                    if (searched
                            && !kept
                            && read.restartAlone()
                            && wanted.test(candidate)
                            && lookup.byCallerKey(project, key(candidate))
                                    instanceof TaskLookup.Found.Task found) {
                        runOf.put(key, candidate.run());
                        goesOn(project, candidate, found);
                        continue;
                    }
                    if (!handle(
                            project,
                            candidate,
                            offered,
                            held,
                            plan != null,
                            lookedUp,
                            onlyFound,
                            on,
                            wanted,
                            ended)) {
                        next = Next.AGAIN;
                    }
                } catch (final RuntimeException failed) {
                    problems.add("offer " + key(candidate) + ": " + failed);
                    next = Next.AGAIN;
                }
            }
            if (!(read instanceof StartsHolds.Held.NotReadable)) {
                lookAtWaiting(project, candidates, wanted);
            }
            if (decision != null) {
                placed.put(project, withWaits(project, candidates, decision));
            }
            // Here, so a press's end follows its answer at once and a failed end is tried again.
            stockEnds.pass();
            return stockEnds.pending() > 0 ? Next.AGAIN : next;
        } finally {
            monitor.unlock();
        }
    }

    /**
     * Asks the running plan which offers start now; a pressed one of a plan is asked for too, as
     * the plan's bound keeps it, though no placement does. One the planner does not start is never
     * held back. Null where no plan runs.
     */
    private PlacedOffers.@Nullable Decision place(
            final String project,
            final List<Candidate> candidates,
            final StartsHolds.Held read,
            final @Nullable Set<String> offered,
            final Predicate<String> ended) {
        final @Nullable Placing plan = placing;
        if (plan == null) {
            return null;
        }
        final List<Candidate> open = new ArrayList<>();
        for (final Candidate candidate : candidates) {
            // Only an offer the planner starts is placed; the others are settled as before.
            if ((!candidate.pressed() || candidate.plan() != null)
                    && notOurs(candidate) == null
                    && !settled.contains(List.of(project, key(candidate)))) {
                open.add(candidate);
            }
        }
        final Set<String> flying = new HashSet<>();
        inFlight.keySet()
                .forEach(
                        key -> {
                            if (key.get(0).equals(project)) {
                                flying.add(key.get(1));
                            }
                        });
        // Sent before a restart, a Start may have made its task though its plan is held now.
        for (final Candidate candidate : open) {
            if (takes.unanswered(project, key(candidate)) && over(candidate, ended)) {
                flying.add(key(candidate));
            }
        }
        List<String> missing = List.of();
        for (final Candidate candidate : open) {
            if (candidate.plan() != null) {
                missing = NeededFunctions.together(missing, missing(offered, candidate));
                // Where it starts is asked only at its turn: a rework may start anew, in the
                // plan's chat, so what its last turn found missing counts while it still is.
                if (offered != null
                        && results.get(List.of(project, key(candidate)))
                                instanceof StartResult.Waiting waiting) {
                    missing =
                            NeededFunctions.together(
                                    missing,
                                    waiting.functions().stream()
                                            .filter(each -> !offered.contains(each))
                                            .toList());
                }
            }
        }
        final PlacedOffers.@Nullable Decision decision = plan.decide(open, flying, read, missing);
        if (decision == null) {
            placed.remove(project);
        } else {
            placed.put(project, withWaits(project, candidates, decision));
        }
        return decision;
    }

    /**
     * The decision with what only a start finds and no decision knows before, for what is shown:
     * why a plan's chat keeps its new tasks and that memory is short, both in Porelo's words, and
     * that the vault is locked. A missing sign-in is no part of it, as a run in no plan waits for
     * one too.
     */
    private PlacedOffers.Decision withWaits(
            final String project,
            final List<Candidate> candidates,
            final PlacedOffers.Decision decision) {
        final Map<String, String> words = new LinkedHashMap<>();
        @Nullable String little = null;
        boolean locked = false;
        for (final Candidate candidate : candidates) {
            final @Nullable String plan = candidate.plan();
            if (plan == null
                    || !(results.get(List.of(project, key(candidate)))
                            instanceof StartResult.Waiting waiting)) {
                continue;
            }
            locked |= waiting.on() == StartResult.WaitsOn.VAULT_LOCKED;
            if (little == null && waiting.on() == StartResult.WaitsOn.MEMORY_SHORT) {
                // One shortage, told once, though each start was answered with figures of its own.
                little = waiting.words();
            }
            if (waiting.on() == StartResult.WaitsOn.CONVERSATION_UNREACHABLE) {
                words.put(
                        plan,
                        "The chat "
                                + PlanChat.name(plan)
                                + " cannot be reached, so the plan's new tasks wait: "
                                + waiting.words());
            }
        }
        PlacedOffers.Decision shown =
                locked && !decision.plan().vaultLocked()
                        ? decision.showing(new PlanHeld(PlanHeld.Code.VAULT_LOCKED))
                        : decision;
        if (little != null) {
            shown = shown.showing(new PlanHeld(PlanHeld.Code.MEMORY_SHORT, little, List.of()));
        }
        return words.isEmpty()
                ? shown
                : shown.showing(
                        new PlanHeld(
                                PlanHeld.Code.CONVERSATION_UNREACHABLE,
                                String.join("\n", words.values()),
                                List.of()));
    }

    /** One candidate; whether it is settled, false where it must be asked again. */
    /** Whether the read just made keeps an offer of a group: its agent's limit or the deputy. */
    private boolean laterKept(final Candidate candidate) {
        final @Nullable Placing plans = placing;
        final @Nullable String plan = candidate.plan();
        return holds.usage().keeps(candidate.offered().task().agent())
                || plans != null && plan != null && plans.later(plan);
    }

    private boolean handle(
            final String project,
            final Candidate waiting,
            final @Nullable Set<String> offered,
            final boolean held,
            final boolean grouped,
            final boolean lookedUp,
            final boolean onlyFound,
            final StartResult.WaitsOn on,
            final Predicate<Candidate> wanted,
            final Predicate<String> ended) {
        Candidate candidate = waiting;
        final List<String> key = List.of(project, key(candidate));
        runOf.put(key, candidate.run());
        final Not not = notOurs(candidate);
        if (not != null && !not.told()) {
            results.put(
                    key,
                    new StartResult.Refused(new StartRefusal(NOT_STARTED, Map.of(), not.detail())));
            return true;
        }
        if (!wanted.test(candidate)) {
            return true;
        }
        final Unwritten made = unwritten.get(key);
        if (made != null) {
            final boolean told = madeNone(project, made);
            // The next pass decides from the record as it stands then.
            anew.remove(key);
            return told;
        }
        // Porelo made no task, so after a restart the offer has to start and not ask the person.
        if (stillSaidSent.contains(key) && outside(() -> takes.unsent(project, key(candidate)))) {
            stillSaidSent.remove(key);
        }
        if (not != null) {
            final boolean told =
                    settleRefused(
                            project,
                            candidate,
                            new StartRefusal(NOT_STARTED, Map.of(), not.detail()));
            // Nothing will draw from the stock of a press the planner does not start.
            if (candidate.pressed()) {
                stockEnds.ended(project, StockPurposes.press(key(candidate)));
            }
            return told;
        }
        if (candidate.pressed()) {
            pressing.add(key);
        }
        // Looking for the task of a Start sent before needs no function.
        final List<String> missing = onlyFound ? List.of() : missing(offered, candidate);
        if (!missing.isEmpty()) {
            return waitsForFunctions(project, candidate, missing);
        }
        // Read again before each start, so a hold that arrived during the pass keeps this start,
        // and a usage limit of its agent or a deputy gone down keeps an offer of a group.
        if (held || holds.read().blocksStarts() || grouped && laterKept(candidate)) {
            // A hold keeps every offer, a pressed one too: nothing is moved, asked or shown. A
            // Start in flight keeps its own answer, which may still be a task.
            if (!inFlight.containsKey(key)) {
                results.put(key, new StartResult.Waiting(on));
            }
            keyless.remove(key);
            return false;
        }
        if (lookedUp) {
            return unanswered(project, candidate);
        }
        // Judged before the take, so an offer no key left fits takes nothing on the board, and one
        // whose Start found no key, or found none released for it, takes nothing while its stock
        // reads so: its issues do not move back and forth while the take owed back is given back.
        // A rework runs its standing task again and draws from the stock only where Porelo said so.
        final boolean found = noKey.contains(key) || notReleased.containsKey(key);
        if (!inFlight.containsKey(key) && (candidate.rerun() == null || found)) {
            final StartResult.@Nullable WaitsOn waits = keyWait(project, candidate, key, found);
            if (waits != null) {
                final StartResult result = new StartResult.Waiting(waits);
                results.put(key, result);
                waitForKey(project, candidate, result);
                // A take from a Start that waited for something else stands while its key is gone.
                // One sent before a restart may have made its task, so that take stays.
                if (!takes.unanswered(project, key(candidate))) {
                    oweAfterWait(project, candidate);
                }
                return false;
            }
        }
        if (!inFlight.containsKey(key)
                && shortOfMemory.contains(key)
                && stillShort(project, candidate)) {
            return false;
        }
        // One sent before a restart is looked for first, as its task may run.
        if (!inFlight.containsKey(key) && !onlyFound && waitsForSignIn(project, candidate)) {
            return false;
        }
        waitsNoMore(key);
        return decided(project, waiting, offered, onlyFound, ended);
    }

    /**
     * Tells an offer as starting once what it waited for was looked at and is there. Porelo answers
     * a Start only when its task stands, minutes later, and until then the person would read that
     * the key, the memory or the sign-in is missing. A locked vault and a chat out of reach are
     * known from the Start's own answer alone, so they are told until that comes.
     */
    private void waitsNoMore(final List<String> key) {
        if (results.get(key) instanceof StartResult.Waiting waiting
                && waiting.on() != StartResult.WaitsOn.VAULT_LOCKED
                && waiting.on() != StartResult.WaitsOn.CONVERSATION_UNREACHABLE) {
            results.put(key, new StartResult.Starting());
        }
    }

    /**
     * An offer whose start needs a function Porelo does not offer. Nothing is moved, asked or
     * refused: it starts once Porelo offers it all. Never settled.
     */
    private boolean waitsForFunctions(
            final String project, final Candidate candidate, final List<String> missing) {
        final List<String> key = List.of(project, key(candidate));
        if (!inFlight.containsKey(key)) {
            results.put(key, new StartResult.Waiting(missing));
            // One sent before a restart may have made its task, so its take stands.
            if (!takes.unanswered(project, key(candidate))) {
                oweAfterWait(project, candidate);
            }
        }
        keyless.remove(key);
        return false;
    }

    /**
     * Whether memory is still short for an offer refused for it, or Porelo does not say. Then it
     * takes nothing, so its issues do not move back and forth, and a take that stands is owed back
     * after one period.
     */
    private boolean stillShort(final String project, final Candidate candidate) {
        final List<String> key = List.of(project, key(candidate));
        final MemoryLooks.Look look = outside(() -> memory.look(sent(project, candidate)));
        if (!shortOfMemory.contains(key)) {
            // Its run ended while Porelo was asked, so nothing is kept of the offer any more.
            return true;
        }
        switch (look) {
            case MemoryLooks.Look.Goes goes -> {
                return false;
            }
            case MemoryLooks.Look.Unanswered none -> {
                // Porelo's last words stand, also where a hold was shown in between.
                if (!(results.get(key) instanceof StartResult.Waiting waiting)
                        || waiting.on() != StartResult.WaitsOn.MEMORY_SHORT) {
                    results.put(
                            key,
                            new StartResult.Waiting(
                                    StartResult.WaitsOn.MEMORY_SHORT,
                                    PlanHeld.Code.MEMORY_SHORT.text()));
                }
            }
            case MemoryLooks.Look.Short little ->
                    results.put(
                            key,
                            new StartResult.Waiting(
                                    StartResult.WaitsOn.MEMORY_SHORT, little.words()));
        }
        // Porelo refused the Start of this very process, so no task stands, whatever the record
        // could not be told of it.
        oweAfterWait(project, candidate);
        keyless.remove(key);
        return true;
    }

    /**
     * Whether an offer goes on waiting for the sign-in of its agent, for which Porelo refused it or
     * another start of the same agent and model. Then it takes nothing, and a take that stands is
     * owed back after one period, also where the offer is tried again later, as no task runs.
     */
    private boolean waitsForSignIn(final String project, final Candidate candidate) {
        final List<String> key = List.of(project, key(candidate));
        final List<String> order = signInOrder(project, candidate);
        if (signIns.wantsAnswer(order)) {
            signIns.answered(outside(signIns::ask));
            if (!runOf.containsKey(key)) {
                // Its run ended while Porelo was asked, so nothing is kept of the offer any more.
                return true;
            }
        }
        final SignInWaits.@Nullable Standing standing = signIns.standing(order);
        if (standing == null) {
            return false;
        }
        results.put(key, StartResult.Waiting.forSignIn(standing.agent()));
        oweAfterWait(project, candidate);
        keyless.remove(key);
        return true;
    }

    /**
     * What tells which sign-in a start needs: its agent and model, whose provider that is. A start
     * that leaves its agent to Porelo, or whose task keeps the model it was made with, speaks for
     * its own offer alone.
     */
    private static List<String> signInOrder(final String project, final Candidate candidate) {
        final WorkOrder.Task task = candidate.offered().task();
        final boolean alone = task.agent().isBlank() || candidate.rerun() != null;
        return List.of(project, alone ? key(candidate) : "", task.agent(), task.model());
    }

    /** Decides where a candidate starts and starts it there; whether it is settled. */
    private boolean decided(
            final String project,
            final Candidate waiting,
            final @Nullable Set<String> offered,
            final boolean onlyFound,
            final Predicate<String> ended) {
        Candidate candidate = waiting;
        final List<String> key = List.of(project, key(candidate));
        // Asked before the take, so an offer that does not start moves nothing; one whose Start was
        // called and not answered goes out again exactly as it was sent. Asking Porelo takes its
        // time, so the pass lets the monitor go.
        final Candidate sent = inFlight.get(key);
        if (sent == null) {
            switch (outside(() -> places.at(waiting))) {
                case StartPlaces.At.Here here -> {
                    candidate = here.candidate();
                    // A rework that starts anew needs what a new task needs, which the offer sent
                    // back to its standing task did not.
                    final List<String> missing =
                            onlyFound ? List.of() : missing(offered, candidate);
                    if (!missing.isEmpty()) {
                        places.notStarted(key(candidate));
                        return waitsForFunctions(project, candidate, missing);
                    }
                }
                case StartPlaces.At.Later later -> {
                    results.put(key, new StartResult.Starting());
                    return false;
                }
                case StartPlaces.At.Owed owed -> {
                    // What Porelo answered last stands until its take is given back.
                    return false;
                }
                case StartPlaces.At.Never never -> {
                    return lost(project, candidate, never.why());
                }
            }
        } else {
            candidate =
                    new Candidate(
                            sent.offered(),
                            sent.rerun(),
                            waiting.run(),
                            waiting.pressed(),
                            waiting.barred(),
                            waiting.plan(),
                            sent.goesOnIn(),
                            waiting.display());
        }
        final boolean settledNow;
        try {
            settledNow = taken(project, candidate, ended);
        } finally {
            // Only a Start that made a task, or may yet, holds another offer of that task back.
            if (!inFlight.containsKey(key) && !(results.get(key) instanceof StartResult.Started)) {
                places.notStarted(key(candidate));
            }
        }
        // Its pull request ended between the decision and the Start, which made nothing.
        return !settledNow && anew.remove(key)
                ? decided(project, waiting, offered, onlyFound, ended)
                : settledNow;
    }

    /** Takes a candidate's issues on the board and starts it; whether it is settled. */
    private boolean taken(
            final String project, final Candidate candidate, final Predicate<String> ended) {
        final List<String> key = List.of(project, key(candidate));
        // Right before Start: the take writes to the store, so the pass lets the monitor go.
        final OfferTakes.Take take = outside(() -> takes.take(project, key(candidate)));
        return switch (take) {
            case OfferTakes.Take.Free free ->
                    over(candidate, ended) ? false : startOne(project, candidate, false);
            case OfferTakes.Take.Lost lost -> lost(project, candidate, lost.why());
            case OfferTakes.Take.Later later -> false;
            case OfferTakes.Take.Taken taken -> {
                if (taken.written()) {
                    // A new take waits its own period before it is owed back.
                    takenWaits.remove(key);
                }
                if (taken.sent() && !sentHere.contains(key)) {
                    yield restarted(project, candidate);
                }
                if (over(candidate, ended)) {
                    // Not sent, its take is owed back at the next pass; sent, only its task counts.
                    yield taken.sent() && unanswered(project, candidate);
                }
                // Read under the monitor: the pass's reads change while it is let go.
                final @Nullable Instant end = releaseEnd(project, candidate);
                if (!taken.sent() && !outside(() -> takes.sent(project, key(candidate), end))) {
                    yield false;
                }
                sentHere.add(key);
                // Until its answer is judged it may have made its task, so it goes out again as it
                // was sent.
                inFlight.put(key, candidate);
                yield startOne(project, candidate, true);
            }
        };
    }

    /** Runs a call holding no monitor of the starter, and takes the monitor back after it. */
    private <T> T outside(final java.util.function.Supplier<T> call) {
        final int holds = monitor.getHoldCount();
        for (int at = 0; at < holds; at++) {
            monitor.unlock();
        }
        try {
            return call.get();
        } finally {
            for (int at = 0; at < holds; at++) {
                monitor.lock();
            }
        }
    }

    /**
     * Settles an offer whose issues another planner took, quietly: never started and not reported,
     * as its run voided it.
     */
    private boolean lost(final String project, final Candidate candidate, final String why) {
        return lost(project, key(candidate), why);
    }

    /**
     * Gives up a start that waits, for good, and ends the stock of its press; a settled one stays
     * as it is.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @param why one line why
     */
    public void givenUp(final String project, final String offer, final String why) {
        monitor.lock();
        try {
            if (!settled.contains(List.of(project, offer))) {
                lost(project, offer, why);
            }
        } finally {
            monitor.unlock();
        }
    }

    private boolean lost(final String project, final String offer, final String why) {
        final List<String> key = List.of(project, offer);
        results.put(
                key,
                new StartResult.Refused(
                        new StartRefusal(
                                NOT_STARTED, Map.of(), "The planner starts none: " + why)));
        settled.add(key);
        inFlight.remove(key);
        if (pressing.remove(key)) {
            stockEnds.ended(project, StockPurposes.press(offer));
        }
        return true;
    }

    /** Whether the candidate's plan ended by now, so nothing of it is sent to Start any more. */
    private static boolean over(final Candidate candidate, final Predicate<String> ended) {
        final @Nullable String plan = candidate.plan();
        return plan != null && ended.test(plan);
    }

    /**
     * An offer whose Start was sent and not answered before its plan ended, reached its bound or
     * could not be read any more. Porelo may still be making its task, so it is looked for over one
     * polling period before the person is asked.
     */
    private boolean unanswered(final String project, final Candidate candidate) {
        final List<String> key = List.of(project, key(candidate));
        final Instant since = takenWaits.computeIfAbsent(key, k -> keyAsk.clock().instant());
        if (keyAsk.clock().instant().isBefore(since.plus(keyAsk.after()))
                && !(lookup.byCallerKey(project, key(candidate))
                        instanceof TaskLookup.Found.Task)) {
            results.put(key, new StartResult.Starting());
            return false;
        }
        takenWaits.remove(key);
        return restarted(project, candidate);
    }

    /**
     * An offer whose Start was sent before the planner stopped: found by its key, it goes on; not
     * found, the person is asked and nothing is started; unreadable, it waits.
     */
    private boolean restarted(final String project, final Candidate candidate) {
        final List<String> key = List.of(project, key(candidate));
        return switch (lookup.byCallerKey(project, key(candidate))) {
            case TaskLookup.Found.Task found -> {
                goesOn(project, candidate, found);
                yield true;
            }
            case TaskLookup.Found.NotFound none -> {
                final boolean told =
                        settleRefused(
                                project,
                                candidate,
                                new StartRefusal(
                                        START_UNKNOWN,
                                        Map.of(),
                                        sentHere.contains(key)
                                                ? "The planner sent this Start before its plan"
                                                        + " stopped starting tasks, and Porelo knows"
                                                        + " no task by its key."
                                                : "The planner sent this Start before it stopped,"
                                                        + " and Porelo knows no task by its key."));
                if (candidate.pressed()) {
                    stockEnds.ended(project, StockPurposes.press(key(candidate)));
                }
                yield told;
            }
            case TaskLookup.Found.NotReadable unread -> {
                results.put(key, new StartResult.Starting());
                yield false;
            }
        };
    }

    /** Settles an offer as started by the task found by its key. */
    private void goesOn(
            final String project, final Candidate candidate, final TaskLookup.Found.Task found) {
        final List<String> key = List.of(project, key(candidate));
        results.put(key, new StartResult.Started(found.container(), machine));
        settled.add(key);
        begun.put(key, new Begun(candidate, keyAsk.clock().instant()));
        inFlight.remove(key);
        if (candidate.pressed()) {
            pressing.remove(key);
            stockEnds.ended(project, StockPurposes.press(key(candidate)));
        }
    }

    /** Keeps a refusal as the offer's result, settled, and reports it; false where that failed. */
    private boolean settleRefused(
            final String project, final Candidate candidate, final StartRefusal refusal) {
        final List<String> key = List.of(project, key(candidate));
        results.put(key, new StartResult.Refused(refusal));
        settled.add(key);
        pressing.remove(key);
        inFlight.remove(key);
        return report(key, Report.refused(key(candidate), machine, refusal));
    }

    private boolean report(final List<String> key, final Report report) {
        try {
            refusals.accept(report);
            unreported.remove(key);
            return true;
        } catch (final RuntimeException failed) {
            // The refusal stands as the answer; the report is made again at the next pass.
            unreported.put(key, report);
            problems.add("report of offer " + key.get(1) + ": " + failed);
            return false;
        }
    }

    private static String key(final Candidate candidate) {
        return candidate.offered().offer();
    }

    /**
     * What the candidate waits for before its take, or null where it goes on: a stock no key left
     * of fits, one that is empty, or one that reads as it did before its Start was refused as not
     * released.
     */
    private StartResult.@Nullable WaitsOn keyWait(
            final String project,
            final Candidate candidate,
            final List<String> key,
            final boolean found) {
        final KeyStocks.StockLeft left = left(project, candidate);
        keepReleaseEnd(project, candidate);
        final StockEnds.Fit fit =
                StockEnds.fit(left, ReleaseNeed.of(candidate.offered().task(), owns.get(project)));
        if (fit == StockEnds.Fit.NOT_RELEASED) {
            if (notReleased.containsKey(key)) {
                // The stock as it reads while it waits, so a change of it lets the start go on.
                notReleased.put(key, left);
            }
            return StartResult.WaitsOn.NOT_RELEASED;
        }
        if (keptForDeputy(project, candidate, left)) {
            return StartResult.WaitsOn.NO_CERTIFIED_KEY;
        }
        if (takes == OfferTakes.NONE) {
            return null;
        }
        // The window certifies only once the run stands, so the first look mostly comes before. One
        // sent before a restart may have drawn the last key, so its task is looked for.
        if (fit == StockEnds.Fit.EMPTY && (found || !takes.unanswered(project, key(candidate)))) {
            return StartResult.WaitsOn.NO_CERTIFIED_KEY;
        }
        if (!found) {
            return null;
        }
        if (notReleased.containsKey(key)) {
            // A Porelo whose stock names no release refuses the start alike until it changes.
            final KeyStocks.@Nullable StockLeft before = notReleased.get(key);
            if (before == null) {
                notReleased.put(key, left);
                return StartResult.WaitsOn.NOT_RELEASED;
            }
            if (before.equals(left)) {
                return StartResult.WaitsOn.NOT_RELEASED;
            }
            notReleased.remove(key);
        }
        return null;
    }

    /**
     * Whether the start may draw the last key of its plan's stock that fits the plan's deputy,
     * which starts in the project's own repository.
     */
    private boolean keptForDeputy(
            final String project, final Candidate candidate, final KeyStocks.StockLeft left) {
        final @Nullable Placing plans = placing;
        if (plans == null
                || candidate.plan() == null
                || candidate.pressed()
                || !(left instanceof KeyStocks.StockLeft.Count count)
                || !plans.keepsKey()) {
            return false;
        }
        final @Nullable String own = owns.get(project);
        final ReleaseNeed deputy = new ReleaseNeed(own, false);
        final ReleaseNeed start = ReleaseNeed.of(candidate.offered().task(), own);
        return count.fitting(deputy) == 1
                && (count.keys() > count.released().size()
                        || count.released().stream()
                                .anyMatch(each -> each.covers(deputy) && each.covers(start)));
    }

    /**
     * Reads the stock of each plan whose offers wait, held or behind another group, at most once a
     * minute and only while a run of it keeps no release end: keys that run out before any start
     * drew one were released all the same.
     */
    private void lookAtWaiting(
            final String project,
            final List<Candidate> candidates,
            final Predicate<Candidate> wanted) {
        final Instant now = keyAsk.clock().instant();
        for (final Candidate candidate : candidates) {
            if (candidate.pressed()
                    || candidate.plan() == null
                    || notOurs(candidate) != null
                    || settled.contains(List.of(project, key(candidate)))
                    || endsKept.containsKey(List.of(project, candidate.run()))) {
                continue;
            }
            final List<String> stock = List.of(project, purpose(candidate));
            try {
                if (!wanted.test(candidate)) {
                    continue;
                }
                final @Nullable Instant last = looked.get(stock);
                if (!reads.containsKey(stock)
                        && (last == null || !now.isBefore(last.plus(STOCK_LOOK)))) {
                    final @Nullable Instant before = takes.releaseEnd(project, key(candidate));
                    if (before != null) {
                        endsKept.put(List.of(project, candidate.run()), before);
                        continue;
                    }
                    looked.put(stock, now);
                    left(project, candidate);
                }
                keepReleaseEnd(project, candidate);
            } catch (final RuntimeException failed) {
                problems.add("stock of offer " + key(candidate) + ": " + failed);
            }
        }
    }

    /**
     * Hands the release end this pass read on to the candidate's run, where it is a later one, or
     * the one the record could not take before: the keys may be gone at the next look.
     */
    private void keepReleaseEnd(final String project, final Candidate candidate) {
        final List<String> run = List.of(project, candidate.run());
        final @Nullable Instant read = releaseEnd(project, candidate);
        final @Nullable Instant owed = endsOwed.get(run);
        final @Nullable Instant end =
                read == null || owed != null && owed.isAfter(read) ? owed : read;
        final @Nullable Instant kept = endsKept.get(run);
        if (end == null || kept != null && !end.isAfter(kept)) {
            return;
        }
        endsOwed.put(run, end);
        if (outside(() -> takes.releaseSeen(project, key(candidate), end))) {
            endsKept.put(run, end);
            endsOwed.remove(run, end);
        }
    }

    /** The latest end of a key this pass read in the candidate's stock, or null for none read. */
    private @Nullable Instant releaseEnd(final String project, final Candidate candidate) {
        return reads.get(List.of(project, purpose(candidate)))
                        instanceof KeyStocks.StockLeft.Count count
                ? count.until()
                : null;
    }

    /**
     * The keys left in the candidate's stock, read from Porelo once a pass and outside the monitor,
     * as the starter's other calls to Porelo are.
     */
    private KeyStocks.StockLeft left(final String project, final Candidate candidate) {
        final List<String> stock = List.of(project, purpose(candidate));
        final KeyStocks.@Nullable StockLeft read = reads.get(stock);
        if (read != null) {
            return read;
        }
        final KeyStocks.StockLeft left = outside(() -> stockEnds.left(project, stock.get(1)));
        final KeyStocks.@Nullable StockLeft raced = reads.putIfAbsent(stock, left);
        return raced == null ? left : raced;
    }

    /**
     * Counts one key less in what this pass read of a stock a start drew from: one without a
     * release where the stock holds such a key, else one whose release covers the start.
     */
    private void drawn(final String project, final String purpose, final Candidate candidate) {
        final List<String> stock = List.of(project, purpose);
        if (!(reads.get(stock) instanceof KeyStocks.StockLeft.Count count) || count.keys() == 0) {
            return;
        }
        final List<KeyStocks.Release> released = new ArrayList<>(count.released());
        if (released.size() == count.keys()) {
            final ReleaseNeed need = ReleaseNeed.of(candidate.offered().task(), owns.get(project));
            final int at =
                    java.util.stream.IntStream.range(0, released.size())
                            .filter(each -> released.get(each).covers(need))
                            .findFirst()
                            .orElse(0);
            released.remove(at);
        }
        reads.put(stock, new KeyStocks.StockLeft.Count(count.keys() - 1, released, count.until()));
    }

    /** The purpose of the stock a start of the candidate draws its key from. */
    private static String purpose(final Candidate candidate) {
        if (candidate.pressed()) {
            return StockPurposes.press(key(candidate));
        }
        final @Nullable String plan = candidate.plan();
        return StockPurposes.plan(plan == null ? candidate.run() : plan);
    }

    /**
     * What the planner started of an offer, as of the last pass that looked at it.
     *
     * @param project the project's name
     * @param offer the offer's id, its key
     * @return the result, starting where no pass has looked at the offer or Start has not answered
     */
    public StartResult result(final String project, final String offer) {
        return results.getOrDefault(List.of(project, offer), new StartResult.Starting());
    }

    /**
     * Why the planner does not start the offer, or null where it does. A reason of the task's role
     * or of a bar is told on the offer, since the person starts such a task.
     */
    private static @Nullable Not notOurs(final Candidate candidate) {
        final String byRole = StartRule.notOurs(candidate.offered(), true);
        if (byRole != null) {
            return new Not(byRole, true);
        }
        if (candidate.barred() != null) {
            return new Not(Objects.requireNonNull(candidate.barred()), true);
        }
        final @Nullable String plan = candidate.plan();
        if (plan != null
                && candidate.rerun() == null
                && candidate.offered().task().place() == null
                && PlanChat.name(plan) == null) {
            return new Not("The plan's id " + plan + " cannot name the plan's chat.", true);
        }
        final String unpressed = StartRule.notOurs(candidate.offered(), candidate.pressed());
        return unpressed == null ? null : new Not(unpressed, false);
    }

    /**
     * The offer as it is sent to Start. What stands in an open pull request nobody has reviewed
     * yet, so the order of a task that goes on there names no chat; the record keeps the order
     * whole, since the pull request may be merged before a task starts.
     */
    private static Offered asSent(final Candidate candidate) {
        return candidate.goesOnIn() == null
                ? candidate.offered()
                : new Offered(
                        candidate.offered().offer(),
                        candidate.offered().task().inNoChat(candidate.plan()));
    }

    /** The start of a candidate as Porelo is sent it. */
    private static PoreloStarts.Offer sent(final String project, final Candidate candidate) {
        return new PoreloStarts.Offer(
                project,
                asSent(candidate),
                candidate.rerun(),
                RUN_MINUTES,
                true,
                // A key of a stock names a new task; one that stands has its own.
                candidate.rerun() != null ? null : purpose(candidate),
                conversation(candidate),
                candidate.goesOnIn(),
                // A task that runs again keeps the name it has.
                candidate.rerun() != null ? null : candidate.display());
    }

    /** Whether an offer goes on at its task's own pull request, as decided before its Start. */
    private boolean atOwn(final Candidate candidate) {
        final org.fuin.porelo.planner.core.RunPlace place = candidate.offered().task().place();
        return places != StartPlaces.NONE
                && candidate.rerun() != null
                && place != null
                && place.ownPullRequest() != null;
    }

    /**
     * Starts one offer; answers whether it is settled, false where it must be asked again. A taken
     * offer that Porelo keeps waiting longer than one polling period owes its take back, once.
     */
    private boolean startOne(final String project, final Candidate candidate, final boolean taken) {
        if (candidate.rerun() != null
                && inFlight.containsKey(List.of(project, key(candidate)))
                && !(lookup.byCallerKey(project, key(candidate))
                        instanceof TaskLookup.Found.NotFound)) {
            // Its Start was not answered and began a run, or nobody can tell: Porelo knows no key
            // of it to refuse the same Start by.
            return restarted(project, candidate);
        }
        // Sent anew, so only the new answer tells whether the record may go on saying so.
        stillSaidSent.remove(List.of(project, key(candidate)));
        final String purpose = purpose(candidate);
        final PoreloStarts.Outcome answered = starts.start(sent(project, candidate));
        final List<String> key = List.of(project, key(candidate));
        final List<String> signIn = signInOrder(project, candidate);
        if (answered instanceof PoreloStarts.Outcome.Refused refused
                && refused.refusal() instanceof PoreloStarts.Refusal.SignInNeeded needed) {
            signIns.refused(signIn, needed.agent());
        } else {
            signIns.forget(signIn::equals);
        }
        final PoreloStarts.UsedKey used =
                answered instanceof PoreloStarts.Outcome.Refused refused
                                && refused.refusal()
                                        instanceof PoreloStarts.Refusal.CallerKeyUsed by
                        ? starts.usedKey(project, key(candidate), by)
                        : null;
        if (used instanceof PoreloStarts.UsedKey.Free
                || used instanceof PoreloStarts.UsedKey.Kept) {
            takenWaits.remove(key);
            noKey.remove(key);
            keyless.remove(key);
            return refused(
                    project,
                    candidate,
                    new PoreloStarts.Refusal.Other(
                            KEY_USED,
                            List.of(),
                            "An earlier try of this start failed and used its key"
                                    + (used instanceof PoreloStarts.UsedKey.Kept left
                                            ? "; " + left.why()
                                            : "")
                                    + "."));
        }
        final PoreloStarts.Outcome outcome =
                used instanceof PoreloStarts.UsedKey.Ran ran
                        ? new PoreloStarts.Outcome.Started(ran.container())
                        : answered;
        final List<String> missing = missingAfter(outcome, candidate);
        if (missing.isEmpty()
                && outcome instanceof PoreloStarts.Outcome.Refused refused
                && refused.refusal() instanceof PoreloStarts.Refusal.Other other) {
            if (candidate.goesOnIn() != null
                    || atOwn(candidate)
                            && (other.name().equals(NONE_OPEN) || other.name().equals(ANOTHERS))) {
                inFlight.remove(key);
                takenWaits.remove(key);
                results.put(key, new StartResult.Starting());
                return madeNone(project, new Unwritten(candidate, other));
            }
            return refused(project, candidate, other);
        }
        final StartResult result =
                missing.isEmpty()
                        ? resultOf(project, candidate, outcome)
                        : new StartResult.Waiting(missing);
        results.put(key, result);
        if (result instanceof StartResult.Waiting waiting
                && waiting.on() == StartResult.WaitsOn.NO_CERTIFIED_KEY) {
            noKey.add(key);
        } else {
            noKey.remove(key);
        }
        if (result instanceof StartResult.Waiting waiting
                && waiting.on() == StartResult.WaitsOn.NOT_RELEASED) {
            // What this pass read of the stock before the Start, if it read it.
            notReleased.put(key, reads.get(List.of(project, purpose)));
        } else {
            notReleased.remove(key);
        }
        if (result instanceof StartResult.Waiting waiting
                && waiting.on() == StartResult.WaitsOn.MEMORY_SHORT) {
            shortOfMemory.add(key);
        } else {
            shortOfMemory.remove(key);
        }
        if (taken && result instanceof StartResult.Waiting waiting) {
            // Porelo made no task, so a restart starts it again instead of asking the person.
            if (!outside(() -> takes.unsent(project, key(candidate)))) {
                if (candidate.goesOnIn() != null || candidate.rerun() != null) {
                    // Sent again without a new decision it would go where the record alone leads.
                    unwritten.put(key, new Unwritten(candidate, null));
                } else if (waiting.on() == StartResult.WaitsOn.SIGN_IN_NEEDED) {
                    stillSaidSent.add(key);
                }
            }
            oweAfterWait(project, candidate);
        } else {
            takenWaits.remove(key);
        }
        // Unanswered, the Start may still make its task, so no placement takes the offer back.
        if (result instanceof StartResult.Starting) {
            inFlight.put(key, candidate);
        } else {
            inFlight.remove(key);
        }
        final boolean settledNow = result instanceof StartResult.Started;
        waitForKey(project, candidate, result);
        if (settledNow) {
            // The key drawn may have been the last that fits; a rework draws none.
            if (candidate.rerun() == null) {
                drawn(project, purpose, candidate);
            }
            settled.add(key);
            begun.put(key, new Begun(candidate, keyAsk.clock().instant()));
            pressing.remove(key);
            if (candidate.pressed()) {
                stockEnds.ended(project, purpose);
            }
        }
        return settledNow;
    }

    /** Owes an offer's take back, once, where its Start waited one polling period on Porelo. */
    private void oweAfterWait(final String project, final Candidate candidate) {
        final List<String> key = List.of(project, key(candidate));
        final Instant since = takenWaits.computeIfAbsent(key, k -> keyAsk.clock().instant());
        if (!keyAsk.clock().instant().isBefore(since.plus(keyAsk.after()))) {
            takenWaits.remove(key);
            outside(
                    () -> {
                        takes.owe(project, key(candidate));
                        return true;
                    });
        }
    }

    /** The chat a start of the candidate names, or null for none. */
    private static @Nullable String conversation(final Candidate candidate) {
        // What stands in an open pull request nobody has reviewed yet, so a task that goes on
        // there is in no chat.
        return candidate.rerun() != null || candidate.goesOnIn() != null
                ? null
                : PlanChat.of(candidate.plan(), candidate.offered().task().place());
    }

    /** Whether an offer is still the planner's to start. */
    private boolean waitsForStart(final String project, final Candidate candidate) {
        return !settled.contains(List.of(project, key(candidate))) && notOurs(candidate) == null;
    }

    /** The functions a start of the candidate needs that are not among those offered. */
    private static List<String> missing(
            final @Nullable Set<String> offered, final Candidate candidate) {
        return NeededFunctions.missing(
                offered,
                conversation(candidate) != null,
                // A task that stands keeps its files, so only a new one is given any.
                candidate.rerun() == null && !candidate.offered().task().given().isEmpty());
    }

    /**
     * The functions a refused start turns out to lack: a Porelo exchanged since it was asked, or
     * one that did not say, refuses an input of a function it does not offer as it refuses a
     * malformed one, so only its functions, asked anew, tell the two apart.
     */
    private List<String> missingAfter(
            final PoreloStarts.Outcome outcome, final Candidate candidate) {
        return outcome instanceof PoreloStarts.Outcome.Refused refused
                        && refused.refusal() instanceof PoreloStarts.Refusal.Other other
                        && other.name().equals(INVALID_INPUT)
                ? missing(outside(functions::read), candidate)
                : List.of();
    }

    /**
     * A Start that made no task and may not be taken for sent any more.
     *
     * @param candidate the offer as it was sent
     * @param refusal Porelo's refusal to judge once that is written, or null for an answer that the
     *     Start waits
     */
    private record Unwritten(Candidate candidate, PoreloStarts.Refusal.@Nullable Other refusal) {}

    /**
     * Keeps that a Start at a decided place made no task, so the offer is free to be decided again,
     * and then judges its refusal: the offer may go on elsewhere or later. Where the record cannot
     * be written yet, the next pass does it first. Whether the offer is settled.
     */
    private boolean madeNone(final String project, final Unwritten made) {
        final Candidate candidate = made.candidate();
        final List<String> key = List.of(project, key(candidate));
        unwritten.put(key, made);
        if (!outside(() -> takes.unsent(project, key(candidate)))) {
            return false;
        }
        unwritten.remove(key);
        sentHere.remove(key);
        final PoreloStarts.Refusal.Other other = made.refusal();
        if (other == null) {
            return false;
        }
        if (candidate.goesOnIn() == null) {
            // It may go on in its pull request as a new task, or that one may be merged or closed,
            // so
            // the refusal is not the end.
            outside(
                    () -> {
                        if (other.name().equals(NONE_OPEN)) {
                            places.gone(key(candidate));
                        } else {
                            places.anothers(key(candidate));
                        }
                        return true;
                    });
            return false;
        }
        final StartPlaces.Again again =
                outside(
                        () ->
                                places.refused(
                                        key(candidate),
                                        other.name(),
                                        parameters(other).get("reason"),
                                        other.detail()));
        if (again == StartPlaces.Again.NEVER) {
            return refused(project, candidate, other);
        }
        if (again == StartPlaces.Again.NOW) {
            anew.add(key);
        }
        return false;
    }

    /** Settles an offer Porelo refused to start; whether that is reported. */
    private boolean refused(
            final String project,
            final Candidate candidate,
            final PoreloStarts.Refusal.Other other) {
        final boolean told =
                settleRefused(
                        project,
                        candidate,
                        StartRefusal.clipped(other.name(), parameters(other), other.detail()));
        if (candidate.pressed()) {
            stockEnds.ended(project, purpose(candidate));
        }
        return told;
    }

    private static Map<String, String> parameters(final PoreloStarts.Refusal.Other other) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        other.parameters().forEach(p -> parameters.put(p.name(), p.value()));
        return parameters;
    }

    /**
     * Counts how long an offer has found no certified key, or none released for it; from one
     * polling period on the person is asked at each pass under what it waits for now, which the
     * record answers by writing nothing where it asks so already, so a cleared ask is made again,
     * an ask that failed is not lost, and one reason replaces the other when the cause changes. A
     * pressed offer draws from the stock of its own press, which the person's Certify more for the
     * plan does not fill, so it asks nobody: the press's answer says what it waits for.
     */
    private void waitForKey(
            final String project, final Candidate candidate, final StartResult result) {
        final List<String> key = List.of(project, key(candidate));
        if (candidate.pressed()
                || !(result instanceof StartResult.Waiting waiting)
                || !forKey(waiting.on())) {
            keyless.remove(key);
            return;
        }
        final Instant since = keyless.computeIfAbsent(key, ignored -> keyAsk.clock().instant());
        if (keyAsk.clock().instant().isBefore(since.plus(keyAsk.after()))) {
            return;
        }
        keyAsk.asks().ask(project, key(candidate), waiting.on());
    }

    /**
     * Whether a wait is one for a key: none left, or none released for the start.
     *
     * @param on what a start waits on
     * @return true for either
     */
    public static boolean forKey(final StartResult.WaitsOn on) {
        return on == StartResult.WaitsOn.NO_CERTIFIED_KEY || on == StartResult.WaitsOn.NOT_RELEASED;
    }

    private StartResult resultOf(
            final String project, final Candidate candidate, final PoreloStarts.Outcome outcome) {
        return switch (outcome) {
            case PoreloStarts.Outcome.Started started ->
                    new StartResult.Started(started.container(), machine);
            case PoreloStarts.Outcome.NoAnswer none ->
                    lookup.byCallerKey(project, key(candidate))
                                    instanceof TaskLookup.Found.Task found
                            ? new StartResult.Started(found.container(), machine)
                            : new StartResult.Starting();
            case PoreloStarts.Outcome.Refused refused ->
                    switch (refused.refusal()) {
                        case PoreloStarts.Refusal.StartsHeld held ->
                                new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD);
                        case PoreloStarts.Refusal.NoCertifiedKey missing ->
                                new StartResult.Waiting(StartResult.WaitsOn.NO_CERTIFIED_KEY);
                        case PoreloStarts.Refusal.VaultLocked locked ->
                                new StartResult.Waiting(StartResult.WaitsOn.VAULT_LOCKED);
                        case PoreloStarts.Refusal.ConversationUnreachable unreachable ->
                                new StartResult.Waiting(
                                        StartResult.WaitsOn.CONVERSATION_UNREACHABLE,
                                        unreachable.detail());
                        case PoreloStarts.Refusal.MemoryShort little ->
                                new StartResult.Waiting(
                                        StartResult.WaitsOn.MEMORY_SHORT, little.detail());
                        case PoreloStarts.Refusal.SignInNeeded needed ->
                                StartResult.Waiting.forSignIn(needed.agent());
                        // What the key stands for is not known yet.
                        case PoreloStarts.Refusal.CallerKeyUsed used -> new StartResult.Starting();
                        case PoreloStarts.Refusal.NotReleased missing ->
                                new StartResult.Waiting(StartResult.WaitsOn.NOT_RELEASED);
                        case PoreloStarts.Refusal.Other other ->
                                throw new IllegalStateException("handled before");
                    };
        };
    }
}
