package org.fuin.porelo.planner.store.tracker;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * The store's own writes of stories' Status since it was opened, each with the story's version
 * before and after it. Such a write is no change by anyone, so a caller who saw the story before it
 * has seen all that a person or another program made of it.
 */
final class StoryFollows {

    /** The most writes kept, the oldest given up first: a caller that far behind reads again. */
    private static final int MOST = 1000;

    private final Map<Before, String> writes = new LinkedHashMap<>();

    private record Before(String story, String version) {}

    /**
     * One write.
     *
     * @param story the story's id
     * @param before its version before the write, as the window is shown it
     * @param after its version after it
     */
    record Write(String story, String before, String after) {}

    /** Keeps a write. */
    synchronized void wrote(final Write write) {
        final Before before = new Before(write.story(), write.before());
        writes.remove(before);
        writes.put(before, write.after());
        if (writes.size() > MOST) {
            writes.remove(writes.keySet().iterator().next());
        }
    }

    /** Whether these writes alone lead from one version of a story to another. */
    synchronized boolean lead(final String story, final String from, final String to) {
        final Set<String> passed = new HashSet<>();
        @Nullable String at = from;
        while (at != null && passed.add(at)) {
            if (at.equals(to)) {
                return true;
            }
            at = writes.get(new Before(story, at));
        }
        return false;
    }

    /** The versions seen, those of stories put on what these writes left of them. */
    synchronized Basis of(final Basis seen) {
        Basis now = seen;
        for (final Map.Entry<String, Version> item : seen.items().entrySet()) {
            final Set<String> passed = new HashSet<>();
            String at = item.getValue().value();
            while (passed.add(at)) {
                at = writes.getOrDefault(new Before(item.getKey(), at), at);
            }
            if (!at.equals(item.getValue().value())) {
                now = now.with(item.getKey(), new Version(at));
            }
        }
        return now;
    }
}
