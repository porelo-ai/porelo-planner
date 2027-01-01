package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/**
 * An in-memory {@link KeyStocks}: records each call, answers as scripted, else plenty left and
 * done, since Porelo refuses each start from a stock that holds no key.
 */
public final class FakeKeyStocks implements KeyStocks {

    private final Script<List<String>, StockLeft> left = new Script<>(new StockLeft.Count(1000));
    private final Script<List<String>, EndStock> ended = new Script<>(new EndStock.Done());

    /**
     * @return the reads taken and the answers to script
     */
    public Script<List<String>, StockLeft> lefts() {
        return left;
    }

    /**
     * @return the ends taken and the answers to script
     */
    public Script<List<String>, EndStock> ends() {
        return ended;
    }

    @Override
    public StockLeft left(final String project, final String purpose) {
        return left.answer(List.of(project, purpose));
    }

    @Override
    public EndStock end(final String project, final String purpose) {
        return ended.answer(List.of(project, purpose));
    }
}
