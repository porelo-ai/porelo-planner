package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ends the stocks of plans and presses that are over, once in each life of the planner, and again
 * where Porelo did not answer. Telling that a stock is over only notes it; {@link #pass()} calls
 * Porelo, outside the lock, so nobody who tells waits for an answer.
 */
public final class StockEnds {

    /** Told why a stock's end did not go through. */
    @FunctionalInterface
    public interface Failures {
        /**
         * @param project the project's name
         * @param purpose the stock's purpose
         * @param reason why, in Porelo's words
         */
        void failed(String project, String purpose, String reason);
    }

    private final KeyStocks stocks;
    private final Failures failures;

    /** The reason told last for each stock that waits, so each pass does not tell it again. */
    private final Map<List<String>, String> told = new HashMap<>();

    private final Set<List<String>> done = new HashSet<>();
    private final Set<List<String>> waiting = new LinkedHashSet<>();
    private final Set<List<String>> inFlight = new HashSet<>();

    /**
     * @param stocks the key stocks
     */
    public StockEnds(final KeyStocks stocks) {
        this(stocks, (project, purpose, reason) -> {});
    }

    /**
     * @param stocks the key stocks
     * @param failures told once of each reason for which a stock's end did not go through
     */
    public StockEnds(final KeyStocks stocks, final Failures failures) {
        this.stocks = stocks;
        this.failures = failures;
    }

    /** Whether a key left in a stock fits a start. */
    public enum Fit {
        /** A key fits, or Porelo did not say, which is no proof that none does. */
        FITS,
        /** Porelo counts no key left. */
        EMPTY,
        /** Keys are left, but none whose release covers the start. */
        NOT_RELEASED
    }

    /**
     * Reads the keys left in a stock.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     * @return the count, or not readable
     */
    public KeyStocks.StockLeft left(final String project, final String purpose) {
        return stocks.left(project, purpose);
    }

    /**
     * Whether a key left fits a start.
     *
     * @param left the keys left, as Porelo said
     * @param need what the start needs released
     * @return whether one fits, none is left, or none is released for it
     */
    public static Fit fit(final KeyStocks.StockLeft left, final ReleaseNeed need) {
        if (!(left instanceof KeyStocks.StockLeft.Count count)) {
            return Fit.FITS;
        }
        if (count.keys() == 0) {
            return Fit.EMPTY;
        }
        return count.fitting(need) > 0 ? Fit.FITS : Fit.NOT_RELEASED;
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
            final KeyStocks.EndStock answer = stocks.end(stock.get(0), stock.get(1));
            final boolean anew;
            synchronized (this) {
                inFlight.remove(stock);
                if (answer instanceof KeyStocks.EndStock.Failed failed) {
                    waiting.add(stock);
                    anew = !failed.reason().equals(told.put(stock, failed.reason()));
                } else {
                    done.add(stock);
                    told.remove(stock);
                    anew = false;
                }
            }
            if (anew && answer instanceof KeyStocks.EndStock.Failed failed) {
                failures.failed(stock.get(0), stock.get(1), failed.reason());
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
