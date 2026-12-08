package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.KeyStocks.EndStock;
import org.fuin.porelo.planner.core.porelo.KeyStocks.StockLeft;
import org.junit.jupiter.api.Test;

/** How Porelo's StockLeft and EndStock are answered to the planner's rules. */
class PoreloKeyStocksTest {

    private static StockLeft left(final Map<String, Object> answer) {
        return new PoreloKeyStocks(new FakeCalls(method -> answer)).left("example", "planner/r1");
    }

    // Harm: a plan shown short of keys, or fine, by a count that was not read.
    @Test
    void theKeysLeftAreTheKeysPoreloNames() {
        assertThat(
                        left(
                                Map.of(
                                        "left",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "a",
                                                        "until",
                                                        "2030-01-01T00:00:00Z"),
                                                Map.of(
                                                        "name",
                                                        "b",
                                                        "until",
                                                        "2030-01-01T00:00:00Z")))))
                .as("two keys named")
                .isEqualTo(new StockLeft.Count(2));
        assertThat(left(Map.of("left", List.of())))
                .as("none named is none left, which is an answer")
                .isEqualTo(new StockLeft.Count(0));
    }

    // Harm: an answer that was not one read as none left.
    @Test
    void anAnswerWithoutTheListOrACallThatFailsIsNotReadable() {
        assertThat(left(Map.of())).as("no list").isInstanceOf(StockLeft.NotReadable.class);
        assertThat(left(Map.of("left", "two")))
                .as("a list that is none")
                .isInstanceOf(StockLeft.NotReadable.class);
        assertThat(new PoreloKeyStocks(FakeCalls.silent()).left("example", "planner/r1"))
                .as("porelod did not answer")
                .isInstanceOf(StockLeft.NotReadable.class);
    }

    // Harm: the stock of another project or purpose is read, so a plan counts keys that are not its
    // own.
    @Test
    void theStockIsAskedByItsProjectAndPurposeAlone() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("left", List.of()));
        new PoreloKeyStocks(calls).left("example", "planner/r1");

        assertThat(calls.asked).as("one call").hasSize(1);
        assertThat(calls.asked.getFirst())
                .as("the method and exactly the two parameters")
                .startsWith("StockLeft ")
                .contains("project=example")
                .contains("purpose=planner/r1");
    }

    // Harm: a stock whose end was not answered taken as ended, so its keys stay valid.
    @Test
    void endingIsDoneWhereAnswerAndFailedWherePoreloDoesNotAnswer() {
        final FakeCalls calls = new FakeCalls(method -> Map.of());
        assertThat(new PoreloKeyStocks(calls).end("example", "planner/r1"))
                .as("the empty answer EndStock gives")
                .isInstanceOf(EndStock.Done.class);
        assertThat(calls.asked.getFirst()).as("the method").startsWith("EndStock ");
        assertThat(new PoreloKeyStocks(FakeCalls.silent()).end("example", "planner/r1"))
                .as("no answer is not done")
                .isInstanceOf(EndStock.Failed.class);
    }

    // Harm: a stock porelod refuses to end (none was ever certified) is asked again at every pass.
    @Test
    void aRefusalOfEndStockIsAnAnswerAndIsNotAskedAgain() {
        final FakeCalls refusing =
                new FakeCalls(
                        method -> {
                            throw new org.fuin.porelo.planner.app.PoreloCalls.Refusal(
                                    method, "NoSuchStock", Map.of(), new RuntimeException("no"));
                        });

        assertThat(new PoreloKeyStocks(refusing).end("example", "planner/r1"))
                .as(
                        "porelod answered, with an error: nothing is left to end, so nothing is retried")
                .isInstanceOf(EndStock.Done.class);
    }
}
