package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The ending of the stock of a plan or a press, once, and again where Porelo did not answer. */
class StockEndsTest {

    private final FakeKeyStocks stocks = new FakeKeyStocks();
    private final StockEnds ends = new StockEnds(stocks);

    // Harm: the keys of a finished plan stay valid for the planner's own starts.
    @Test
    void aRunsStockIsEndedOnceWhateverHowOftenItsEndIsTold() {
        ends.ended("example", StockPurposes.plan("r1"));
        ends.ended("example", StockPurposes.plan("r1"));
        ends.pass();
        ends.pass();

        assertThat(stocks.ends().calls())
                .as("one end for one stock")
                .containsExactly(List.of("example", "planner/r1"));
    }

    // Harm: a stock whose end failed keeps its keys for good, since nobody asks again.
    @Test
    void aStockWhoseEndFailedIsEndedAgainAtTheNextPassUntilItIsDone() {
        stocks.ends().then(new KeyStocks.EndStock.Failed("porelod is down"));

        ends.ended("example", StockPurposes.plan("r1"));
        ends.pass();
        assertThat(ends.pending()).as("kept for the next pass").isEqualTo(1);
        ends.pass();
        ends.pass();

        assertThat(stocks.ends().calls())
                .as("the failed call and the one that went through, no more")
                .hasSize(2);
        assertThat(ends.pending()).as("done").isZero();
    }

    // Harm: Porelo's reason is lost while keys stay released, or fills the log at every pass.
    @Test
    void whyAStocksEndFailedIsToldOnceForEachReason() {
        final List<String> told = new java.util.ArrayList<>();
        final StockEnds telling =
                new StockEnds(
                        stocks,
                        (project, purpose, reason) ->
                                told.add(project + " " + purpose + ": " + reason));
        stocks.ends().then(new KeyStocks.EndStock.Failed("porelod is down"));
        stocks.ends().then(new KeyStocks.EndStock.Failed("porelod is down"));
        stocks.ends().then(new KeyStocks.EndStock.Failed("no such stock"));

        telling.ended("example", StockPurposes.plan("r1"));
        for (int pass = 0; pass < 5; pass++) {
            telling.pass();
        }

        assertThat(told)
                .containsExactly(
                        "example planner/r1: porelod is down", "example planner/r1: no such stock");
    }

    // Harm: one stock's failure holds back the end of another's.
    @Test
    void aStockWhoseEndFailedDoesNotHoldBackAnotherStocksEnd() {
        stocks.ends().then(new KeyStocks.EndStock.Failed("porelod is down"));

        ends.ended("one", StockPurposes.plan("r1"));
        ends.ended("two", StockPurposes.press("o1"));
        ends.pass();

        assertThat(stocks.ends().calls())
                .as(
                        "the plan's and the press's stock, each in its project, though the first failed")
                .containsExactly(List.of("one", "planner/r1"), List.of("two", "planner/press/o1"));
        assertThat(ends.pending()).as("only the failed one waits").isEqualTo(1);
    }

    // Harm: a stop on the person's request waits for porelod, up to a minute for each stock.
    @Test
    void tellingThatAStockIsOverMakesNoCallToPorelo() {
        ends.ended("example", StockPurposes.plan("r1"));

        assertThat(stocks.ends().calls())
                .as("the call is made by the pass that ends stocks, not by whoever tells")
                .isEmpty();
        assertThat(ends.pending()).as("kept for that pass").isEqualTo(1);
    }

    // Harm: a stop on the person's request waits for the end another thread's pass is inside.
    @Test
    void tellingThatAStockIsOverDoesNotWaitForAnEndThatPorelosAnswerHolds() throws Exception {
        final java.util.concurrent.CountDownLatch inside =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release =
                new java.util.concurrent.CountDownLatch(1);
        final StockEnds slow =
                new StockEnds(
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                return new StockLeft.NotReadable();
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                inside.countDown();
                                try {
                                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "release was not counted down within 30 s");
                                    }
                                } catch (final InterruptedException stopped) {
                                    Thread.currentThread().interrupt();
                                }
                                return new EndStock.Done();
                            }
                        });
        final Thread pass =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    slow.ended("example", StockPurposes.plan("r1"));
                                    slow.pass();
                                });
        try {
            assertThat(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    .as("the pass is inside Porelo's answer")
                    .isTrue();

            final java.util.concurrent.CompletableFuture<Void> told =
                    java.util.concurrent.CompletableFuture.runAsync(
                            () -> slow.ended("example", StockPurposes.plan("r2")));

            assertThat(told)
                    .as("the telling returns while the pass waits")
                    .succeedsWithin(java.time.Duration.ofSeconds(2));
        } finally {
            release.countDown();
            if (!pass.join(java.time.Duration.ofSeconds(30))) {
                throw new IllegalStateException("pass did not end within 30 s");
            }
        }
    }

    // Harm: a plan draws from a press's stock or the reverse, or from another program's.
    @Test
    void thePurposesNameTheProgramAndNeverMeetEachOther() {
        assertThat(StockPurposes.plan("r1")).as("a plan's stock").isEqualTo("planner/r1");
        assertThat(StockPurposes.press("o1")).as("a press's stock").isEqualTo("planner/press/o1");
        assertThatThrownBy(() -> StockPurposes.plan("press/o1"))
                .as("a run named like a press is refused, not merged")
                .isInstanceOf(IllegalArgumentException.class);
    }
}
