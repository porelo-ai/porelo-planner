package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** Keeps how far the ended runs are accounted for as long as the test holds it. */
final class AccountedInMemory implements RunAccounts.Since {

    final Map<String, Instant> times = new HashMap<>();

    @Override
    public Map<String, Instant> read() {
        return Map.copyOf(times);
    }

    @Override
    public void write(final Map<String, Instant> now) {
        times.clear();
        times.putAll(now);
    }
}
