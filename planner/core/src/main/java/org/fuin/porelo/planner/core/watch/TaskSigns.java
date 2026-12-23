package org.fuin.porelo.planner.core.watch;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * When each standing task last changed what Porelo gives no time for: its held items, its landed
 * work and whether it waits for the person or for Porelo. Each change is timed as it is seen in
 * porelod's list, a task's first sight too.
 */
public final class TaskSigns {

    /**
     * One task of porelod's list.
     *
     * @param container its container
     * @param key the key its first start was given, empty for none
     * @param reports the number of its last report, 0 before its first
     * @param held how many of its items wait for a decision
     * @param landed how many landings it has
     * @param waits whether it waits for the person or for Porelo, or that cannot be told
     */
    public record Row(
            String container, String key, long reports, long held, int landed, boolean waits) {}

    /**
     * A standing task.
     *
     * @param row what the last list said of it
     * @param changed when it last changed, or stopped waiting
     */
    public record Standing(Row row, Instant changed) {}

    /** The key of an offer's start, which is the offer's id; one started by hand has none. */
    private static final Pattern OFFER =
            Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private final Clock clock;

    private Map<String, Standing> standing = Map.of();

    /**
     * Knows no task yet.
     *
     * @param clock the time source
     */
    public TaskSigns(final Clock clock) {
        this.clock = clock;
    }

    /**
     * Takes a whole list of the account's tasks.
     *
     * @param rows every standing task
     */
    public synchronized void listed(final List<Row> rows) {
        final Instant now = clock.instant();
        final Map<String, Standing> next = new HashMap<>();
        for (final Row row : rows) {
            final Standing before = standing.get(row.container());
            next.put(
                    row.container(),
                    new Standing(
                            row,
                            before == null || changed(before.row(), row) ? now : before.changed()));
        }
        standing = Map.copyOf(next);
    }

    private static boolean changed(final Row before, final Row row) {
        return !before.key().equals(row.key())
                || before.held() != row.held()
                || before.landed() != row.landed()
                || before.waits() && !row.waits();
    }

    /**
     * The standing task an offer works in.
     *
     * @param work the work record
     * @param offer a started offer of it
     * @return the task, or null where the last list has none
     */
    public synchronized @Nullable Standing of(final Snapshot work, final Offer offer) {
        for (final Standing each : standing.values()) {
            if (each.row().key().equals(offer.id())) {
                return each;
            }
        }
        // A rework that goes on in its build's task is listed under the key of that task's start.
        final String container = offer.containerId();
        final Standing found = container == null ? null : standing.get(container);
        return found != null && began(work, found.row().key(), offer) ? found : null;
    }

    /**
     * Whether the key is that of another offer of the same task. The run of a plan that ended is
     * gone from the record, so an offer's key in the task of the issue's kept build is one too.
     */
    private static boolean began(final Snapshot work, final String key, final Offer offer) {
        final String task = offer.task();
        if (task == null) {
            return false;
        }
        return work.runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .anyMatch(each -> each.id().equals(key) && task.equals(each.task()))
                || OFFER.matcher(key).matches()
                        && offer.binding().issues().stream()
                                .map(work.builds()::get)
                                .anyMatch(build -> build != null && task.equals(build.task()));
    }

    /**
     * Whether a container stood in the last list.
     *
     * @param container the container
     * @return whether it did
     */
    synchronized boolean stands(final String container) {
        return standing.containsKey(container);
    }
}
