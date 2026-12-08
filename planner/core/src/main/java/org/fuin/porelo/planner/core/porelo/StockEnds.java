package org.fuin.porelo.planner.core.porelo;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ends the stocks of plans and presses that are over, once, and again where Porelo did not answer.
 */
public final class StockEnds {

    private final KeyStocks stocks;
    private final Set<List<String>> done = new HashSet<>();
    private final Map<List<String>, Boolean> failed = new LinkedHashMap<>();

    /**
     * @param stocks the key stocks
     */
    public StockEnds(final KeyStocks stocks) {
        this.stocks = stocks;
    }

    /**
     * Tells that a stock's plan or press is over; the stock is ended now unless that was asked
     * before.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     */
    public synchronized void ended(final String project, final String purpose) {
        final List<String> stock = List.of(project, purpose);
        if (!done.contains(stock) && !failed.containsKey(stock)) {
            end(stock);
        }
    }

    /** Ends again each stock whose end did not go through. */
    public synchronized void pass() {
        for (final List<String> stock : List.copyOf(failed.keySet())) {
            end(stock);
        }
    }

    /**
     * @return how many stocks wait to be ended again
     */
    public synchronized int pending() {
        return failed.size();
    }

    private void end(final List<String> stock) {
        if (stocks.end(stock.get(0), stock.get(1)) instanceof KeyStocks.EndStock.Done) {
            failed.remove(stock);
            done.add(stock);
        } else {
            failed.put(stock, Boolean.TRUE);
        }
    }
}
