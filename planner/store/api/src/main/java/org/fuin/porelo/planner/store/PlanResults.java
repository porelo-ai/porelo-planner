package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.List;

/** Finished plans retained per project, independently of any plan's directory. */
public interface PlanResults {

    /**
     * Identity and retention order read by the result codec.
     *
     * @param id the plan's id
     * @param ended when it ended
     */
    record Key(String id, Instant ended) implements Comparable<Key> {

        @Override
        public int compareTo(final Key other) {
            final int byTime = ended.compareTo(other.ended());
            return byTime == 0 ? id.compareTo(other.id()) : byTime;
        }
    }

    /** The most recent distinct plans retained. */
    int MOST = 50;

    /**
     * The most bytes all results take together. A result names a plan's stories and issues of no
     * story with three times and an estimate each, some two hundred bytes apiece, so fifty real
     * ones stay far below it; the bound keeps one read of the file, held in memory whole, from
     * growing without end.
     */
    int MOST_BYTES = 8 * 1024 * 1024;

    /** The most bytes one result's line takes, its share of {@link #MOST_BYTES}. */
    int MOST_RESULT = MOST_BYTES / MOST;

    /**
     * Reads every retained result, refusing any unreadable line.
     *
     * @return the results in their retention order
     * @throws PlanStore.Unavailable when any result cannot be read
     */
    List<byte[]> results();

    /**
     * Keeps a result once by plan id, under the project's work-record lock.
     *
     * @param result one encoded result, without a line separator, at most {@link #MOST_RESULT}
     *     bytes
     * @throws PlanStore.Unavailable when validation or persistence fails, or the result is larger
     */
    void keep(byte[] result);
}
