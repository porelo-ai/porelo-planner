package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.FailedStart;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/** The run as one save edits it, frozen into the run when the edit is done. */
final class Draft {
    final Run original;
    final String story;
    final String comment;
    final List<Offer> offers;
    final Map<String, NextStep.Progress> progress;
    final Map<String, String> unavailable = new LinkedHashMap<>();
    final Map<String, IssuePlace> places;
    final List<String> placeOffers;
    final List<WorkProposal.Repository> repositories;
    final List<String> heldBack;
    final Map<String, List<String>> waitedFor;
    final List<String> seenDone;

    /** The ended offers whose tasks keep the unpushed work of their issues, which goes on there. */
    final List<Offer> leftWork = new ArrayList<>();

    /** The places read as merged that this save forgets, by issue, for the plan's log alone. */
    final Map<String, IssuePlace> merged = new LinkedHashMap<>();

    boolean stopped;
    boolean halted;
    @Nullable PendingSave pending;
    @Nullable Claim taken;
    @Nullable FailedStart failed;

    Draft(final Run run) {
        original = run;
        story = run.story();
        comment = run.comment();
        offers = new ArrayList<>(run.offers());
        progress = new LinkedHashMap<>(run.issues());
        places = new LinkedHashMap<>(run.places());
        placeOffers = new ArrayList<>(run.placeOffers());
        repositories = new ArrayList<>(run.repositories());
        heldBack = new ArrayList<>(run.heldBack());
        waitedFor = new LinkedHashMap<>(run.waitedFor());
        seenDone = new ArrayList<>(run.seenDone());
        stopped = run.stopped();
        halted = run.halted();
        pending = run.pending();
        taken = run.taken();
        failed = run.failed();
    }

    /**
     * Brings what a plan's run knows of its waiting issues' blockers to the board: one named since
     * is known, one that is done is seen done, and one that is no longer named and was never seen
     * done was taken off the issue by the person and is forgotten.
     *
     * @return whether anything changed
     */
    boolean looked(final Board board) {
        if (original.plan() == null || original.heldBack().isEmpty()) {
            return false;
        }
        original.heldBack().forEach(id -> Blockers.remember(board, waitedFor, id));
        final List<String> seen = Blockers.seenDone(board, waitedFor, seenDone);
        for (final String id : original.heldBack()) {
            final List<String> named = board.issue(id).map(Issue::blockedBy).orElse(List.of());
            waitedFor.computeIfPresent(
                    id,
                    (each, by) -> {
                        final List<String> left =
                                by.stream()
                                        .filter(b -> named.contains(b) || seen.contains(b))
                                        .toList();
                        return left.isEmpty() ? null : left;
                    });
        }
        seenDone.clear();
        seenDone.addAll(seen);
        return !waitedFor.equals(original.waitedFor()) || !seen.equals(original.seenDone());
    }

    void set(final Offer offer) {
        offers.replaceAll(old -> old.id().equals(offer.id()) ? offer : old);
    }

    NextStep.Progress progress(final String id) {
        return java.util.Objects.requireNonNull(
                progress.get(id), "Owned issues have recorded progress");
    }

    /** Asks the person about the issue, keeping the one line that says why. */
    void unavailable(final String id, final NextStep.Progress from, final String why) {
        progress.put(id, from.attention("NEXT_STEP_UNAVAILABLE"));
        unavailable.put(id, why);
    }

    void setFollowing(final String offer, final List<String> following) {
        offers.replaceAll(
                o ->
                        !o.id().equals(offer)
                                ? o
                                : new Offer(
                                        o.id(),
                                        o.arguments(),
                                        o.binding(),
                                        o.status(),
                                        o.task(),
                                        o.containerId(),
                                        o.machine(),
                                        o.since(),
                                        o.ended(),
                                        o.fingerprint(),
                                        following,
                                        o.deferred(),
                                        o.refusal(),
                                        o.reviewAnyway(),
                                        o.reworkComment(),
                                        o.rework(),
                                        o.startRefusal(),
                                        o.claim(),
                                        o.judged()));
    }

    /** Drops what an ended offer no longer needs; current names the offer just judged, if any. */
    void compact(final @Nullable String current) {
        final @Nullable Offer latest =
                current == null
                        ? null
                        : offers.stream()
                                .filter(o -> o.id().equals(current))
                                .findFirst()
                                .orElseThrow();
        offers.replaceAll(
                o -> {
                    if (o.status().equals("OFFERED") || o.status().equals("STARTED")) {
                        return o;
                    }
                    final WorkOrder.Task arguments = o.arguments();
                    final Ended end = o.ended();
                    final boolean olderReading =
                            latest != null
                                    && !o.id().equals(current)
                                    && ReportIntake.reads(o)
                                    && o.binding().issues().stream()
                                            .anyMatch(latest.binding().issues()::contains)
                                    && ReportIntake.reads(latest)
                                    && latest.ended() != null;
                    return new Offer(
                            o.id(),
                            new WorkOrder.Task(
                                    arguments.repository(),
                                    arguments.issues(),
                                    arguments.role(),
                                    arguments.agent(),
                                    arguments.model(),
                                    arguments.effort(),
                                    arguments.mode(),
                                    "",
                                    arguments.readLanded(),
                                    arguments.basis(),
                                    arguments.used(),
                                    arguments.result(),
                                    List.of(),
                                    arguments.parameters(),
                                    arguments.lead(),
                                    arguments.again(),
                                    arguments.place(),
                                    arguments.subAgents()),
                            o.binding(),
                            o.status(),
                            o.task(),
                            o.containerId(),
                            o.machine(),
                            o.since(),
                            end == null || !olderReading
                                    ? end
                                    : new Ended(
                                            end.at(),
                                            end.finished(),
                                            end.why(),
                                            "",
                                            end.unpushed(),
                                            end.landed(),
                                            end.outcome(),
                                            end.neverLands(),
                                            end.nothingPushed()),
                            o.fingerprint(),
                            o.following(),
                            o.deferred(),
                            o.refusal(),
                            o.reviewAnyway(),
                            o.reworkComment(),
                            o.rework(),
                            o.startRefusal(),
                            o.claim(),
                            o.judged());
                });
    }

    void voidOffers() {
        offers.replaceAll(
                o ->
                        !o.status().equals("OFFERED")
                                ? o
                                : new Offer(
                                        o.id(),
                                        o.arguments(),
                                        o.binding(),
                                        "VOID",
                                        o.task(),
                                        o.containerId(),
                                        o.machine(),
                                        o.since(),
                                        o.ended(),
                                        o.fingerprint(),
                                        List.of(),
                                        List.of(),
                                        o.refusal(),
                                        o.reviewAnyway(),
                                        o.reworkComment(),
                                        o.rework(),
                                        o.startRefusal(),
                                        unstartedEnd(o),
                                        o.judged()));
    }

    /**
     * The take an offer not started keeps once it ends: owed back where its Start was never sent,
     * since no task can hold its issues then; one whose Start was sent stays as it is, since its
     * task may still run on them and only a person moves them back.
     *
     * @param offer the offer that ends unstarted
     * @return the take it keeps, or null for none
     */
    static @Nullable Claim unstartedEnd(final Offer offer) {
        final Claim claim = offer.claim();
        return claim == null || claim.startSent() ? claim : claim.owed();
    }

    Run freeze() {
        return new Run(
                original.id(),
                original.plan(),
                story,
                original.to(),
                original.mode(),
                comment,
                original.coordinator(),
                original.readingRounds(),
                original.issueReadingRounds(),
                repositories,
                original.since(),
                offers,
                progress,
                stopped,
                halted,
                pending,
                places,
                placeOffers,
                heldBack,
                waitedFor,
                seenDone,
                original.issue(),
                original.lastReleaseEnd(),
                original.analysis(),
                taken,
                failed);
    }
}
