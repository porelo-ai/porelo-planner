package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.RenamedRepositories;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.KeyStocks.EndStock;
import org.fuin.porelo.planner.core.porelo.KeyStocks.StockLeft;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.junit.jupiter.api.Test;

/** How Porelo's StockLeft and EndStock are answered to the planner's rules. */
class PoreloKeyStocksTest {

    private static StockLeft left(final Map<String, Object> answer) {
        return new PoreloKeyStocks(new FakeCalls(method -> answer), project -> RepositoryKeys.SAME)
                .left("example", "planner/r1");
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
                                                        "2030-02-01T00:00:00Z")))))
                .as("two keys named, with the latest end of them")
                .isEqualTo(
                        new StockLeft.Count(
                                2, List.of(), java.time.Instant.parse("2030-02-01T00:00:00Z")));
        assertThat(left(Map.of("left", List.of())))
                .as("none named is none left, which is an answer")
                .isEqualTo(new StockLeft.Count(0));
    }

    // Harm: a key released for a repository by Porelo's key is not counted for the one the board
    // names, so the whole plan waits for a release that lies in the stock; or it is counted for
    // another repository, which the forge calls by that key.
    @Test
    void aReleaseCountsForTheRepositoryItsKeyStandsForAndForNoneWithoutOne() {
        final FakeCalls calls =
                new FakeCalls(
                        method ->
                                Map.of(
                                        "left",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "a",
                                                        "until",
                                                        "2030-01-01T00:00:00Z",
                                                        "release",
                                                        Map.of(
                                                                "work",
                                                                "plan",
                                                                "repositories",
                                                                List.of("porelo", "gone"),
                                                                "wholeProject",
                                                                false)))));

        final StockLeft.Count own =
                (StockLeft.Count)
                        new PoreloKeyStocks(calls, project -> RenamedRepositories.KEYS)
                                .left("porelo", "planner/r1");

        assertThat(own.released())
                .containsExactly(new KeyStocks.Release(Set.of("porelo-project"), false));
        assertThat(own.fitting(new ReleaseNeed("porelo-project", false))).isEqualTo(1);
        assertThat(own.fitting(new ReleaseNeed("porelo", false)))
                .as("the forge's porelo, whose key is core")
                .isZero();
        assertThat(
                        new PoreloKeyStocks(
                                        calls,
                                        project -> {
                                            throw new org.fuin.porelo.planner.store.StoreException
                                                    .WorkflowMissing("porelo-project");
                                        })
                                .left("porelo", "planner/r1"))
                .as("not judged while the repositories cannot be read")
                .isEqualTo(new StockLeft.NotReadable());
    }

    // Harm: a key released for other repositories is taken for one that fits, so an offer takes
    // its issues and is refused, or a key without a release is taken for none that fits.
    @Test
    void eachKeysReleaseIsReadAndAKeyWithoutOneFitsEveryRepository() {
        final StockLeft left =
                left(
                        Map.of(
                                "left",
                                List.of(
                                        Map.of(
                                                "name",
                                                "a",
                                                "until",
                                                "2030-01-01T00:00:00Z",
                                                "release",
                                                Map.of(
                                                        "work",
                                                        "plan “Round 13”",
                                                        "repositories",
                                                        List.of("porelo", "porelo-planner"),
                                                        "wholeProject",
                                                        false)),
                                        Map.of("name", "b", "until", "2030-01-01T00:00:00Z"))));

        assertThat(left)
                .as("two keys, one of them with its release")
                .isEqualTo(
                        new StockLeft.Count(
                                2,
                                List.of(
                                        new KeyStocks.Release(
                                                Set.of("porelo", "porelo-planner"), false)),
                                java.time.Instant.parse("2030-01-01T00:00:00Z")));
        final StockLeft.Count count = (StockLeft.Count) left;
        assertThat(count.fitting(new ReleaseNeed("porelo-frontend", false)))
                .as("only the key without a release fits a repository the other does not name")
                .isEqualTo(1);
        assertThat(count.fitting(new ReleaseNeed("porelo", false)))
                .as("both fit a repository the release names")
                .isEqualTo(2);
        assertThat(count.fitting(new ReleaseNeed(null, true)))
                .as("only the key without a release fits a start that reads the whole project")
                .isEqualTo(1);
    }

    // Harm: a release that cannot be read is taken for one, so an offer waits for ever or takes
    // what it cannot start.
    @Test
    void aReleaseThatCannotBeReadIsNoAnswer() {
        assertThat(
                        left(
                                Map.of(
                                        "left",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "a",
                                                        "until",
                                                        "2030-01-01T00:00:00Z",
                                                        "release",
                                                        Map.of("repositories", "porelo"))))))
                .as("a release without its list and its whole project")
                .isInstanceOf(StockLeft.NotReadable.class);
    }

    // Harm: an answer that was not one read as none left.
    @Test
    void anAnswerWithoutTheListOrACallThatFailsIsNotReadable() {
        assertThat(left(Map.of("left", "two")))
                .as("a list that is none")
                .isInstanceOf(StockLeft.NotReadable.class);
        assertThat(
                        new PoreloKeyStocks(FakeCalls.silent(), project -> RepositoryKeys.SAME)
                                .left("example", "planner/r1"))
                .as("porelod did not answer")
                .isInstanceOf(StockLeft.NotReadable.class);
    }

    // Harm: the stock of another project or purpose is read, so a plan counts keys that are not its
    // own.
    @Test
    void theStockIsAskedByItsProjectAndPurposeAlone() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("left", List.of()));
        new PoreloKeyStocks(calls, project -> RepositoryKeys.SAME).left("example", "planner/r1");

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
        assertThat(
                        new PoreloKeyStocks(calls, project -> RepositoryKeys.SAME)
                                .end("example", "planner/r1"))
                .as("the empty answer EndStock gives")
                .isInstanceOf(EndStock.Done.class);
        assertThat(calls.asked.getFirst()).as("the method").startsWith("EndStock ");
        assertThat(
                        new PoreloKeyStocks(FakeCalls.silent(), project -> RepositoryKeys.SAME)
                                .end("example", "planner/r1"))
                .as("no answer is not done")
                .isInstanceOf(EndStock.Failed.class);
    }

    // Harm: a stock porelod refuses to end (none was ever certified) is asked again at every pass.
    @Test
    void aRefusalOfEndStockIsAnAnswerAndIsNotAskedAgain() {
        final FakeCalls refusing =
                new FakeCalls(
                        method -> {
                            throw ScriptedPorelo.refusal(method, "NoSuchStock", Map.of());
                        });

        assertThat(
                        new PoreloKeyStocks(refusing, project -> RepositoryKeys.SAME)
                                .end("example", "planner/r1"))
                .as(
                        "porelod answered, with an error: nothing is left to end, so nothing is retried")
                .isInstanceOf(EndStock.Done.class);
    }
}
