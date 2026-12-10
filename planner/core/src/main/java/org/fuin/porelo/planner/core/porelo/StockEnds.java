package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Ends the stocks of plans and presses that are over, once in each life of the planner, and again
 * where Porelo did not answer. Telling that a stock is over only notes it; {@link #pass()} calls
 * Porelo, outside the lock, so nobody who tells waits for an answer.
 */
public final class StockEnds {

    private final KeyStocks stocks;
    private final Set<List<String>> done = new HashSet<>();
    private final Set<List<String>> waiting = new LinkedHashSet<>();
    private final Set<List<String>> inFlight = new HashSet<>();

    /**
     * @param stocks the key stocks
     */
    public StockEnds(final KeyStocks stocks) {
        this.stocks = stocks;
    }

    /**
     * Whether Porelo says a stock holds no certified key now.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     * @return true only where Porelo counts none left; an answer it did not give is no proof
     */
    public boolean empty(final String project, final String purpose) {
        return stocks.left(project, purpose) instanceof KeyStocks.StockLeft.Count count
                && count.keys() == 0;
    }

    /**
     * Tells that a stock's plan or press is over; the next pass ends it unless that was done or
     * asked before.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     */
    public synchronized void ended(final String project, final String purpose) {
        final List<String> stock = List.of(project, purpose);
        if (!done.contains(stock) && !inFlight.contains(stock)) {
            waiting.add(stock);
        }
    }

    /** Ends each stock that waits, one that did not go through before included. */
    public void pass() {
        final List<List<String>> taken;
        synchronized (this) {
            taken = new ArrayList<>(waiting);
            waiting.clear();
            inFlight.addAll(taken);
        }
        for (final List<String> stock : taken) {
            final boolean ended =
                    stocks.end(stock.get(0), stock.get(1)) instanceof KeyStocks.EndStock.Done;
            synchronized (this) {
                inFlight.remove(stock);
                if (ended) {
                    done.add(stock);
                } else {
                    waiting.add(stock);
                }
            }
        }
    }

    /**
     * @return how many stocks wait to be ended or are being ended now
     */
    public synchronized int pending() {
        return waiting.size() + inFlight.size();
    }
}
