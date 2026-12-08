package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.junit.jupiter.api.Test;

/** Which offers of a record the planner starts, and which runs are over. */
class OfferCandidatesTest extends WorkRunSupport {

    // Harm: an offer the planner never asks Porelo to start, so the run waits for nobody.
    @Test
    void anOfferedTaskOfARunThatGoesOnIsACandidateOfItsRun() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();

        final OfferStarts.Waiting waiting = OfferStarts.waiting(f.run.snapshot());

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

        assertThat(OfferStarts.waiting(f.run.snapshot()).candidates()).isEmpty();
    }

    // Harm: a stopped run's offers started, or its key stock never ended.
    @Test
    void aStoppedRunOffersNothingAndIsOver() {
        final Fixture f = new Fixture();
        f.order();
        final String id = f.run.snapshot().runs().values().iterator().next().id();
        f.run.stop("ST1");

        final OfferStarts.Waiting waiting = OfferStarts.waiting(f.run.snapshot());

        assertThat(waiting.candidates()).as("nothing to start").isEmpty();
        assertThat(waiting.ended()).as("the run is over").containsExactly(id);
    }
}
