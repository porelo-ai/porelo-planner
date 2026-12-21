package org.fuin.porelo.planner.core.plan;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import org.fuin.porelo.planner.store.PlanResults;

/** One project's distinct plan results without a disk. */
public final class MemoryPlanResults implements PlanResults {

    private final Map<Key, byte[]> kept = new TreeMap<>();
    private final Function<byte[], Key> identity;

    /**
     * Makes a project store with validation of each encoded result.
     *
     * @param identity validates bytes and reads their plan id
     */
    public MemoryPlanResults(final Function<byte[], Key> identity) {
        this.identity = identity;
    }

    @Override
    public synchronized List<byte[]> results() {
        return kept.values().stream().map(byte[]::clone).toList();
    }

    @Override
    public synchronized void keep(final byte[] result) {
        // The bound of the file on disk, so that no result kept here could not be kept there.
        if (result.length > MOST_RESULT) {
            throw new org.fuin.porelo.planner.store.PlanStore.Unavailable(
                    "A plan result is over " + MOST_RESULT + " bytes");
        }
        final Key key = identity.apply(result);
        if (kept.keySet().stream().noneMatch(prior -> prior.id().equals(key.id()))) {
            kept.put(key, result.clone());
        }
        while (kept.size() > MOST) {
            kept.remove(kept.keySet().iterator().next());
        }
    }
}
