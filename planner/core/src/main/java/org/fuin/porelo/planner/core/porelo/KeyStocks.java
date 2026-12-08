package org.fuin.porelo.planner.core.porelo;

/** The key stocks the person certified ahead, by project and purpose. */
public interface KeyStocks {

    /**
     * Stocks that read nothing and end nothing, for a planner whose Porelo gives no stock.
     *
     * @return stocks answering not readable and failed
     */
    static KeyStocks unavailable() {
        return new KeyStocks() {
            @Override
            public StockLeft left(final String project, final String purpose) {
                return new StockLeft.NotReadable();
            }

            @Override
            public EndStock end(final String project, final String purpose) {
                return new EndStock.Failed("This Porelo keeps no key stock.");
            }
        };
    }

    /**
     * Counts the certified keys left in a stock.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     * @return the count, or not readable
     */
    StockLeft left(String project, String purpose);

    /**
     * Drops the keys of a stock not yet drawn.
     *
     * @param project the project's name
     * @param purpose the stock's purpose
     * @return done or failed
     */
    EndStock end(String project, String purpose);

    /** The keys left. */
    sealed interface StockLeft {
        /**
         * A count.
         *
         * @param keys the certified keys left, not negative
         */
        record Count(int keys) implements StockLeft {
            /** Refuses a negative count. */
            public Count {
                if (keys < 0) {
                    throw new IllegalArgumentException("A stock holds no fewer than no keys");
                }
            }
        }

        /** Porelo did not say. */
        record NotReadable() implements StockLeft {}
    }

    /** What became of ending a stock. */
    sealed interface EndStock {
        /** Porelo answered, with the rest of the stock dropped or with an error: no retry. */
        record Done() implements EndStock {}

        /**
         * Porelo did not answer; asked again at the next pass.
         *
         * @param reason why, in words
         */
        record Failed(String reason) implements EndStock {}
    }
}
