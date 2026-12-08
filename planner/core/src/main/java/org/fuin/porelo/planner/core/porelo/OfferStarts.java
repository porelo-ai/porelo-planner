package org.fuin.porelo.planner.core.porelo;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/**
 * Hands each unattended offer of an ordered run to Porelo's Start once, with the offer's id as its
 * caller key, so a start whose answer was lost, or one a crash cut off, is found again by that key
 * and never made twice.
 */
public final class OfferStarts {

    /** The run length of a start, in minutes, which Porelo bounds the task's run by. */
    public static final int RUN_MINUTES = 240;

    /**
     * An offer that waits to be started.
     *
     * @param offered the offer
     * @param rerun the task an author's rework runs again, or null for a new task
     * @param run the planner's id of the run the offer belongs to, whose stock it draws a key from
     * @param pressed whether the person pressed the start of this one offer (With you, a
     *     discussion), which draws from a stock of its own
     */
    public record Candidate(Offered offered, @Nullable String rerun, String run, boolean pressed) {}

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
     * @param ended the ids of the runs that are stopped or halted
     */
    public record Waiting(List<Candidate> candidates, List<String> ended) {}

    /**
     * Reads which offers wait to be started and which runs are over.
     *
     * @param snapshot the work record
     * @return both
     */
    public static Waiting waiting(final org.fuin.porelo.planner.core.work.Snapshot snapshot) {
        final List<Candidate> candidates = new java.util.ArrayList<>();
        final List<String> ended = new java.util.ArrayList<>();
        for (final org.fuin.porelo.planner.core.work.Run run : snapshot.runs().values()) {
            if (run.stopped() || run.halted()) {
                ended.add(run.id());
                continue;
            }
            for (final org.fuin.porelo.planner.core.work.Offer offer : run.offers()) {
                if (offer.status().equals("OFFERED")
                        && offer.startRefusal() == null
                        && offer.refusal() == null) {
                    final Offered offered = new Offered(offer.id(), offer.arguments());
                    candidates.add(
                            new Candidate(offered, offered.rerun(run.places()), run.id(), false));
                }
            }
        }
        return new Waiting(candidates, ended);
    }

    private final PoreloStarts starts;
    private final TaskLookup lookup;
    private final Consumer<Report> refusals;
    private final String machine;
    private final StockEnds stockEnds;
    private final Set<List<String>> settled = new HashSet<>();

    /**
     * @param starts Porelo's Start
     * @param lookup finds a task by the key of its offer
     * @param refusals takes the report of each refused start
     * @param machine the machine the planner and its tasks run on
     * @param stockEnds ends the stock of a press once its start was answered
     */
    public OfferStarts(
            final PoreloStarts starts,
            final TaskLookup lookup,
            final Consumer<Report> refusals,
            final String machine,
            final StockEnds stockEnds) {
        this.stockEnds = stockEnds;
        this.starts = starts;
        this.lookup = lookup;
        this.refusals = refusals;
        this.machine = machine;
    }

    /**
     * Tells that runs are over, so each plan's stock of keys ends, once, and again where Porelo did
     * not answer.
     *
     * @param project the project's name
     * @param runs the planner's ids of the runs that ended
     */
    public synchronized void runsEnded(
            final String project, final java.util.Collection<String> runs) {
        for (final String run : runs) {
            stockEnds.ended(project, StockPurposes.plan(run));
        }
    }

    /**
     * One pass over the offers of a project that wait.
     *
     * @param project the project's name
     * @param candidates its offers not started, in the order the runs hold them
     * @return whether to come back
     */
    public synchronized Next pass(final String project, final List<Candidate> candidates) {
        stockEnds.pass();
        Next next = Next.DONE;
        for (final Candidate candidate : candidates) {
            if (!ours(candidate) || settled.contains(List.of(project, key(candidate)))) {
                continue;
            }
            if (!startOne(project, candidate)) {
                next = Next.AGAIN;
            }
        }
        return next;
    }

    private static String key(final Candidate candidate) {
        return candidate.offered().offer();
    }

    /**
     * Whether the planner starts the offer: unattended or pressed, by a role that starts no one.
     */
    private static boolean ours(final Candidate candidate) {
        final var task = candidate.offered().task();
        final var role = task.role();
        if (role == null
                || role.rights().contains(org.fuin.porelo.planner.store.Role.Right.START)
                || role.rights().contains(org.fuin.porelo.planner.store.Role.Right.STOP)) {
            return false;
        }
        return candidate.pressed() || task.mode().equals("UNATTENDED");
    }

    /** Starts one offer; answers whether it is settled, false where it must be asked again. */
    private boolean startOne(final String project, final Candidate candidate) {
        final String purpose =
                candidate.pressed()
                        ? StockPurposes.press(key(candidate))
                        : StockPurposes.plan(candidate.run());
        final PoreloStarts.Outcome outcome =
                starts.start(
                        new PoreloStarts.Offer(
                                project,
                                candidate.offered(),
                                candidate.rerun(),
                                RUN_MINUTES,
                                true,
                                purpose));
        final boolean settledNow =
                switch (outcome) {
                    case PoreloStarts.Outcome.Started started -> true;
                    case PoreloStarts.Outcome.NoAnswer none ->
                            lookup.byCallerKey(project, key(candidate))
                                    instanceof TaskLookup.Found.Task;
                    case PoreloStarts.Outcome.Refused refused ->
                            switch (refused.refusal()) {
                                case PoreloStarts.Refusal.StartsHeld held -> false;
                                case PoreloStarts.Refusal.NoCertifiedKey missing -> false;
                                case PoreloStarts.Refusal.CallerKeyUsed used -> true;
                                case PoreloStarts.Refusal.Other other -> {
                                    final Map<String, String> parameters = new LinkedHashMap<>();
                                    other.parameters()
                                            .forEach(p -> parameters.put(p.name(), p.value()));
                                    refusals.accept(
                                            Report.refused(
                                                    key(candidate),
                                                    machine,
                                                    new StartRefusal(
                                                            other.name(),
                                                            parameters,
                                                            other.detail())));
                                    yield true;
                                }
                            };
                };
        if (settledNow) {
            settled.add(List.of(project, key(candidate)));
            if (candidate.pressed()) {
                stockEnds.ended(project, purpose);
            }
        }
        return settledNow;
    }
}
