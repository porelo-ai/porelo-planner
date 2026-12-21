package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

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

    /**
     * What the release signed into a key names: the repositories its task may start in, and whether
     * it may read the whole project.
     *
     * @param repositories the repositories' names
     * @param wholeProject whether a task that reads every repository may start with it
     */
    record Release(Set<String> repositories, boolean wholeProject) {
        /** Keeps the names. */
        public Release {
            repositories = Set.copyOf(repositories);
        }

        /**
         * Whether a start that needs this may draw the key.
         *
         * @param need what the start needs released
         * @return true where the release names its repository and, for a start that reads every
         *     repository, the whole project
         */
        public boolean covers(final ReleaseNeed need) {
            final String repository = need.repository();
            return (!need.wholeProject() || wholeProject)
                    && (repository == null || repositories.contains(repository));
        }
    }

    /** The keys left. */
    sealed interface StockLeft {
        /**
         * A count.
         *
         * @param keys the certified keys left, not negative
         * @param released the releases of those keys that carry one; a key without one fits every
         *     start
         * @param until the latest end of a key left, or null where none is left or none names one
         */
        record Count(int keys, List<Release> released, @Nullable Instant until)
                implements StockLeft {
            /** Refuses a negative count and more releases than keys. */
            public Count {
                if (keys < 0) {
                    throw new IllegalArgumentException("A stock holds no fewer than no keys");
                }
                released = List.copyOf(released);
                if (released.size() > keys) {
                    throw new IllegalArgumentException("Each release belongs to a key left");
                }
            }

            /**
             * Keys none of which carries a release.
             *
             * @param keys the certified keys left, not negative
             */
            public Count(final int keys) {
                this(keys, List.of());
            }

            /**
             * Keys whose ends are not told.
             *
             * @param keys the certified keys left, not negative
             * @param released the releases of those keys that carry one
             */
            public Count(final int keys, final List<Release> released) {
                this(keys, released, null);
            }

            /**
             * Counts the keys a start may draw.
             *
             * @param need what the start needs released
             * @return the keys without a release and those whose release covers the start
             */
            public int fitting(final ReleaseNeed need) {
                return keys
                        - released.size()
                        + (int) released.stream().filter(release -> release.covers(need)).count();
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
