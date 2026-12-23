package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.junit.jupiter.api.Test;

/** Which offers of a record the planner starts, and which runs are over. */
class OfferCandidatesTest extends WorkRunSupport {

    // Harm: an offer the planner never asks Porelo to start, so the run waits for nobody.
    @Test
    void anOfferedTaskOfARunThatGoesOnIsACandidateOfItsRun() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();

        final OfferStarts.Waiting waiting =
                OfferStarts.waiting(f.run.snapshot(), f.store.board(), f.store.work, Set.of());

        assertThat(waiting.candidates())
                .as("the one offer, of the run, not pressed")
                .singleElement()
                .satisfies(
                        c -> {
                            assertThat(c.offered().offer()).isEqualTo(build.offer());
                            assertThat(c.run())
                                    .isEqualTo(
                                            f.run.snapshot()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .id());
                            assertThat(c.pressed()).isFalse();
                            assertThat(c.rerun()).isNull();
                        });
        assertThat(waiting.ended()).as("no run is over").isEmpty();
    }

    // Harm: a task started a second time because its offer still stands as offered.
    @Test
    void anOfferThatStartedIsNoCandidate() {
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());

        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .isEmpty();
    }

    // Harm: a stopped run's offers started, or its key stock never ended.
    @Test
    void aStoppedRunOffersNothingAndIsOver() {
        final Fixture f = new Fixture();
        f.order();
        final String id = f.run.snapshot().runs().values().iterator().next().id();
        f.run.stop("ST1");

        final OfferStarts.Waiting waiting =
                OfferStarts.waiting(f.run.snapshot(), f.store.board(), f.store.work, Set.of());

        assertThat(waiting.candidates()).as("nothing to start").isEmpty();
        assertThat(waiting.ended()).as("the run is over").containsExactly(id);
    }

    // Harm: an agent builds unattended an issue the board no longer frees (its blocker went back).
    @Test
    void aFreedOfferWhoseBlockerWentBackToReworkIsNoCandidateUntilItIsFreeAgain() {
        final Fixture f = heldBack();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();
        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("free: AA2's building work")
                .anySatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));

        f.store.current = moved(f.store.current, "AA1", "Reworking");

        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("not free: nothing of AA2")
                .noneSatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));
        f.store.current = moved(f.store.current, "AA1", "Finished");
        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("free again")
                .anySatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));
    }

    // Harm: an issue waits for good on a blocker past review, or is built on work sent back.
    @Test
    void aWaitingIssueIsFreeOnceItsBlockerPassesReviewAndHeldAgainByARework() {
        final Fixture f = heldBack();
        final org.fuin.porelo.planner.store.Board base = f.store.current;
        final org.fuin.porelo.planner.store.Workflow given = base.workflow();
        final java.util.List<String> states = new java.util.ArrayList<>(given.states());
        states.addAll(states.indexOf("Review") + 1, java.util.List.of("Rework", "Finishing"));
        f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        base.revision(),
                        new org.fuin.porelo.planner.store.Workflow(
                                        states,
                                        given.phases(),
                                        given.closed(),
                                        java.util.List.of(
                                                "Building", "Reading", "Review", "Finishing"))
                                .marked(given.working(), given.review()),
                        base.stories(),
                        base.issues(),
                        base.repositories());
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Finishing");
        f.run.freed();
        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("free: its blocker is past review")
                .anySatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));

        f.store.current = moved(f.store.current, "AA1", "Rework");

        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("held: its blocker was sent back")
                .noneSatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));
    }

    // Harm: an agent no work rule offers any more still starts, because the offer was made before
    // the rules changed.
    @Test
    void aCandidateWhoseAgentNoRuleOffersAnyMoreIsBarredAndNamed() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        final org.fuin.porelo.planner.store.Board base = f.store.board();
        assertThat(OfferStarts.waiting(f.run.snapshot(), base, f.store.work, Set.of()).candidates())
                .as("offered by the rules as they stand")
                .singleElement()
                .satisfies(c -> assertThat(c.barred()).isNull());

        f.store.work = new Work(Map.of(), List.of());

        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("barred, with the agent named")
                .singleElement()
                .satisfies(c -> assertThat(c.barred()).contains(build.task().agent()));
    }

    private static org.fuin.porelo.planner.core.work.Snapshot withoutOffers(
            final org.fuin.porelo.planner.core.work.Snapshot snapshot) {
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs = new java.util.HashMap<>();
        snapshot.runs()
                .forEach(
                        (story, run) ->
                                runs.put(
                                        story,
                                        new org.fuin.porelo.planner.core.work.Run(
                                                run.id(),
                                                run.story(),
                                                run.to(),
                                                run.mode(),
                                                run.comment(),
                                                run.coordinator(),
                                                run.readingRounds(),
                                                run.issueReadingRounds(),
                                                run.repositories(),
                                                run.since(),
                                                List.of(),
                                                run.issues(),
                                                run.stopped(),
                                                run.halted(),
                                                run.pending(),
                                                run.places(),
                                                run.placeOffers(),
                                                run.heldBack())));
        return snapshot.withRuns(snapshot.generation(), runs);
    }

    private static org.fuin.porelo.planner.core.work.Snapshot withOnlyOfferAndNoPlace(
            final org.fuin.porelo.planner.core.work.Snapshot snapshot, final String offer) {
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs = new java.util.HashMap<>();
        snapshot.runs()
                .forEach(
                        (story, run) ->
                                runs.put(
                                        story,
                                        new org.fuin.porelo.planner.core.work.Run(
                                                run.id(),
                                                run.story(),
                                                run.to(),
                                                run.mode(),
                                                run.comment(),
                                                run.coordinator(),
                                                run.readingRounds(),
                                                run.issueReadingRounds(),
                                                run.repositories(),
                                                run.since(),
                                                run.offers().stream()
                                                        .filter(o -> o.id().equals(offer))
                                                        .toList(),
                                                run.issues(),
                                                run.stopped(),
                                                run.halted(),
                                                run.pending(),
                                                Map.of(),
                                                List.of(),
                                                run.heldBack())));
        return snapshot.withRuns(snapshot.generation(), runs);
    }

    // Harm: the keys of a run whose last offer was settled as never landing stay drawable for as
    // long as the planner runs.
    @Test
    void aRunWhoseLastOfferWasSettledAsNeverLandingIsOverForItsStock() {
        final Fixture f = new Fixture();
        final var offered = f.order().tasks().getFirst();
        final String id = offered.offer();
        final String run = f.run.snapshot().runs().values().iterator().next().id();
        f.start(offered);
        f.run.report(
                "task",
                new org.fuin.porelo.planner.core.work.Report(
                        id,
                        org.fuin.porelo.planner.core.work.Event.ENDED,
                        "box",
                        "workstation",
                        unlanded("Built")));
        f.store.current = moved(f.store.current, "AA1", "Finished");

        assertThat(
                        OfferStarts.waiting(
                                        withOnlyOfferAndNoPlace(f.run.snapshot(), id),
                                        f.store.board(),
                                        f.store.work,
                                        Set.of())
                                .ended())
                .as("an ended offer whose work may still land keeps the stock")
                .isEmpty();

        f.run.neverLands("ST1", id, "Its task ended failed, so its work never lands.");

        assertThat(
                        OfferStarts.waiting(
                                        withOnlyOfferAndNoPlace(f.run.snapshot(), id),
                                        f.store.board(),
                                        f.store.work,
                                        Set.of())
                                .ended())
                .as("its last offer will never land, so nothing is left to draw a key for")
                .containsExactly(run);
    }

    // Harm: keys certified for work that is over stay drawable for as long as the planner runs.
    @Test
    void aRunWithNoOfferLeftAndNoIssueItsRuleStartsFromIsOverForItsStockAlone() {
        final Fixture f = new Fixture();
        f.order();
        final String id = f.run.snapshot().runs().values().iterator().next().id();
        final var quiet = withoutOffers(f.run.snapshot());

        assertThat(OfferStarts.waiting(quiet, f.store.board(), f.store.work, Set.of()).ended())
                .as("an issue still in the state the rule starts from keeps the stock")
                .isEmpty();

        f.store.current = moved(f.store.current, "AA1", "Finished");

        assertThat(OfferStarts.waiting(quiet, f.store.board(), f.store.work, Set.of()).ended())
                .as("every issue is past the rule's start, and nothing is offered")
                .containsExactly(id);
    }

    // Harm: a run whose offer still waits loses its stock, and the offer never finds a key.
    @Test
    void aRunWithAnOfferThatWaitsKeepsItsStockWhereverItsIssuesStand() {
        final Fixture f = new Fixture();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Finished");

        assertThat(
                        OfferStarts.waiting(
                                        f.run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .ended())
                .as("an offer that waits is a start still to come")
                .isEmpty();
    }

    private static org.fuin.porelo.planner.core.work.Offer offerOf(
            final Fixture f, final String id) {
        return f.run.snapshot().runs().get("ST1").offers().stream()
                .filter(o -> o.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    // Harm: a settled offer is read back for again after every restart, since its reason was only
    // kept in memory.
    @Test
    void aReasonAnEndedOfferNeverLandsIsKeptInItsRecordOnceAndCutToOneLine() {
        final Fixture f = new Fixture();
        final var offered = f.order().tasks().getFirst();
        final String id = offered.offer();
        f.start(offered);
        f.run.report(
                "task",
                new org.fuin.porelo.planner.core.work.Report(
                        id,
                        org.fuin.porelo.planner.core.work.Event.ENDED,
                        "box",
                        "workstation",
                        unlanded("Built")));

        final var written = f.run.neverLands("ST1", id, "no push\nleft " + "x".repeat(500));

        assertThat(written).as("the run as written").isNotNull();
        assertThat(offerOf(f, id).ended().neverLands())
                .as("kept on the offer, in one line of at most 400 characters")
                .hasSize(org.fuin.porelo.planner.core.work.Ended.MOST_REASON)
                .doesNotContain("\n")
                .startsWith("no push left");
        assertThat(f.run.neverLands("ST1", id, "again")).as("settled once").isNull();
        assertThat(offerOf(f, id).ended().neverLands())
                .as("the first reason stands")
                .startsWith("no push left");
    }

    // Harm: an offer settled as never landing that is not ended, or whose work landed, gets a
    // reason that hides its real state.
    @Test
    void anOfferThatIsNotEndedOrAlreadyLandedGetsNoReason() {
        final Fixture f = new Fixture();
        final String id = f.order().tasks().getFirst().offer();

        assertThat(f.run.neverLands("ST1", id, "why")).as("not started").isNull();
        assertThat(offerOf(f, id).ended()).as("nothing written").isNull();
    }
}
