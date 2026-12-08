package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The ending of the stock of a plan or a press, once, and again where Porelo did not answer. */
class StockEndsTest {

    private final FakeKeyStocks stocks = new FakeKeyStocks();
    private final StockEnds ends = new StockEnds(stocks);

    // Harm: the keys of a plan another program's start could draw stay valid after the run is over.
    @Test
    void aRunsStockIsEndedOnceWhateverHowOftenItsEndIsTold() {
        ends.ended("example", StockPurposes.plan("r1"));
        ends.ended("example", StockPurposes.plan("r1"));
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
        assertThat(ends.pending()).as("kept for the next pass").isEqualTo(1);
        ends.pass();
        ends.pass();

        assertThat(stocks.ends().calls())
                .as("the failed call and the one that went through, no more")
                .hasSize(2);
        assertThat(ends.pending()).as("done").isZero();
    }

    // Harm: one stock's failure holds back the end of another's.
    @Test
    void eachStockIsEndedByItsOwnProjectAndPurpose() {
        ends.ended("one", StockPurposes.plan("r1"));
        ends.ended("two", StockPurposes.press("o1"));

        assertThat(stocks.ends().calls())
                .as("the plan's and the press's stock, each in its project")
                .containsExactly(List.of("one", "planner/r1"), List.of("two", "planner/press/o1"));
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
