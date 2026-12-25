package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.fuin.porelo.planner.store.Issue;

/** A queue's ended saves as a test adds them, kept across a restart of the planner. */
final class NumberedSaves implements EndedSaves {

    private final List<EndedSave> kept = new ArrayList<>();

    private long newest;

    /** A save ended that moved one issue, or an item standing in {@code from} for a no-op. */
    synchronized void moved(final String item, final String from, final String to) {
        ended(Map.of(item, from), Map.of(item, to));
    }

    /** A save given ended as the newest. */
    synchronized void ended(final EndedSave save) {
        newest = save.number();
        kept.add(save);
    }

    /** A save ended that left the issues of one board as they stand on the other. */
    synchronized void moved(final Board before, final Board after) {
        final Map<String, String> from = new HashMap<>();
        final Map<String, String> to = new HashMap<>();
        for (final Issue issue : after.issues()) {
            final String was = before.issue(issue.id()).map(Issue::state).orElse("");
            if (!was.isEmpty() && !was.equals(issue.state())) {
                from.put(issue.id(), was);
                to.put(issue.id(), issue.state());
            }
        }
        ended(from, to);
    }

    private void ended(final Map<String, String> from, final Map<String, String> to) {
        newest++;
        kept.add(
                new EndedSave(
                        newest,
                        "save-" + newest,
                        "",
                        Instant.parse("2026-01-01T00:00:00Z"),
                        from,
                        to));
    }

    /** The queue keeps none of the saves ended so far any more, as once it is full. */
    synchronized void dropped() {
        kept.clear();
    }

    @Override
    public synchronized Since since(final long after) {
        final List<EndedSave> saves = kept.stream().filter(save -> save.number() > after).toList();
        return new Since(saves, newest, saves.size() < newest - after, Set.of(), Map.of());
    }

    @Override
    public synchronized void past(final long number) {
        newest = Math.max(newest, number);
    }
}
