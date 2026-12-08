package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.junit.jupiter.api.Test;

/** Which offers of a record the planner starts, and which runs are over. */
class OfferCandidatesTest extends WorkRunSupport {

    // Harm: an offer the planner never asks Porelo to start, so the run waits for nobody.
    @Test
    void anOfferedTaskOfARunThatGoesOnIsACandidateOfItsRun() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();

        final OfferStarts.Waiting waiting = OfferStarts.waiting(f.run.snapshot(), f.store.board());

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

        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates()).isEmpty();
    }

    // Harm: a stopped run's offers started, or its key stock never ended.
    @Test
    void aStoppedRunOffersNothingAndIsOver() {
        final Fixture f = new Fixture();
        f.order();
        final String id = f.run.snapshot().runs().values().iterator().next().id();
        f.run.stop("ST1");

        final OfferStarts.Waiting waiting = OfferStarts.waiting(f.run.snapshot(), f.store.board());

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
        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates())
                .as("free: AA2's building work")
                .anySatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));

        f.store.current = moved(f.store.current, "AA1", "Reworking");

        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates())
                .as("not free: nothing of AA2")
                .noneSatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));
        f.store.current = moved(f.store.current, "AA1", "Finished");
        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates())
                .as("free again")
                .anySatisfy(c -> assertThat(c.offered().task().issues()).containsExactly("AA2"));
    }

    // Harm: an agent no work rule offers any more still starts, because the offer was made before
    // the rules changed.
    @Test
    void aCandidateWhoseAgentNoRuleOffersAnyMoreIsBarredAndNamed() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        final org.fuin.porelo.planner.store.Board base = f.store.board();
        assertThat(OfferStarts.waiting(f.run.snapshot(), base).candidates())
                .as("offered by the rules as they stand")
                .singleElement()
                .satisfies(c -> assertThat(c.barred()).isNull());

        f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        base.revision(),
                        base.workflow(),
                        base.stories(),
                        base.issues(),
                        new org.fuin.porelo.planner.store.Work(Map.of(), List.of()),
                        base.repositories());

        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).candidates())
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

    // Harm: keys certified for work that is over stay drawable for as long as the planner runs.
    @Test
    void aRunWithNoOfferLeftAndNoIssueItsRuleStartsFromIsOverForItsStockAlone() {
        final Fixture f = new Fixture();
        f.order();
        final String id = f.run.snapshot().runs().values().iterator().next().id();
        final var quiet = withoutOffers(f.run.snapshot());

        assertThat(OfferStarts.waiting(quiet, f.store.board()).ended())
                .as("an issue still in the state the rule starts from keeps the stock")
                .isEmpty();

        f.store.current = moved(f.store.current, "AA1", "Finished");

        assertThat(OfferStarts.waiting(quiet, f.store.board()).ended())
                .as("every issue is past the rule's start, and nothing is offered")
                .containsExactly(id);
    }

    // Harm: a run whose offer still waits loses its stock, and the offer never finds a key.
    @Test
    void aRunWithAnOfferThatWaitsKeepsItsStockWhereverItsIssuesStand() {
        final Fixture f = new Fixture();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Finished");

        assertThat(OfferStarts.waiting(f.run.snapshot(), f.store.board()).ended())
                .as("an offer that waits is a start still to come")
                .isEmpty();
    }
}
