package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import org.fuin.porelo.planner.app.answers.Installation;
import org.fuin.porelo.planner.app.answers.WorkFrame;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * One connection's last sent work of the runs and the differences taken against it, in a sequence
 * of its own beside the board's, so a run that changes sends nothing of the board.
 *
 * <p>Not thread-safe: one stream sends its frames in turn.
 */
final class WorkFrames {

    /**
     * The work read with one board.
     *
     * @param revision the revision of that board
     * @param generation the work record's generation, or null when it could not be read
     * @param unavailable why the work record could not be read, or null when it was
     * @param facts the runs' facts, none when the record could not be read
     * @param plan the running plan's id, or null for none
     * @param installation this computer's installation
     * @param rules the digest of the work rules, or null when they could not be read
     */
    record Read(
            String revision,
            @Nullable Long generation,
            @Nullable String unavailable,
            WorkFacts facts,
            @Nullable String plan,
            Installation installation,
            @Nullable String rules) {

        /** Whether a reader would be told the same; a generation alone tells it nothing. */
        private boolean same(final Read other) {
            return revision.equals(other.revision)
                    && Objects.equals(unavailable, other.unavailable)
                    && facts.equals(other.facts)
                    && Objects.equals(plan, other.plan)
                    && installation.equals(other.installation)
                    && Objects.equals(rules, other.rules);
        }
    }

    private @Nullable Read last;

    private long frame;

    /** Starts a connection without a sent baseline. */
    WorkFrames() {}

    /**
     * Sends the whole first work or what changed since the work last sent successfully. Where no
     * change can say what became of the work held, it goes whole again at frame 0: when the record
     * could not be read, the first time it can be again, and when no plan runs any more.
     *
     * @param emitter the connection
     * @param now the work read
     * @return whether an event was sent
     * @throws IOException if the connection cannot receive the event
     */
    boolean send(final SseEmitter emitter, final Read now) throws IOException {
        final @Nullable Read before = last;
        if (before != null && before.same(now)) {
            return false;
        }
        final WorkFrame data =
                before == null
                                || now.unavailable() != null
                                || before.unavailable() != null
                                || (before.plan() != null && now.plan() == null)
                        ? whole(now)
                        : difference(before, now, frame + 1);
        emitter.send(
                SseEmitter.event()
                        .name("work")
                        .id(now.revision())
                        .data(data, MediaType.APPLICATION_JSON));
        frame = data.frame();
        last = now;
        return true;
    }

    private static WorkFrame whole(final Read now) {
        final boolean read = now.unavailable() == null;
        return new WorkFrame(
                0L,
                now.revision(),
                now.generation(),
                now.unavailable(),
                // Left out rather than empty when not read: an empty list says there are none.
                read ? List.copyOf(now.facts().stories().values()) : null,
                null,
                read ? List.copyOf(now.facts().issues().values()) : null,
                null,
                now.plan(),
                now.installation(),
                now.rules());
    }

    private static WorkFrame difference(final Read before, final Read now, final long frame) {
        return new WorkFrame(
                frame,
                now.revision(),
                now.generation(),
                null,
                some(
                        List.copyOf(
                                changed(before.facts().stories(), now.facts().stories()).values())),
                some(removed(before.facts().stories(), now.facts().stories())),
                some(List.copyOf(changed(before.facts().issues(), now.facts().issues()).values())),
                some(removed(before.facts().issues(), now.facts().issues())),
                Objects.equals(before.plan(), now.plan()) ? null : now.plan(),
                before.installation().equals(now.installation()) ? null : now.installation(),
                Objects.equals(before.rules(), now.rules()) ? null : now.rules());
    }

    private static <T> Map<String, T> changed(
            final SortedMap<String, T> before, final SortedMap<String, T> now) {
        final Map<String, T> changed = new TreeMap<>();
        now.forEach(
                (id, work) -> {
                    if (!work.equals(before.get(id))) {
                        changed.put(id, work);
                    }
                });
        return changed;
    }

    private static List<String> removed(
            final SortedMap<String, ?> before, final SortedMap<String, ?> now) {
        return before.keySet().stream().filter(id -> !now.containsKey(id)).toList();
    }

    private static <T> @Nullable List<T> some(final List<T> items) {
        return items.isEmpty() ? null : items;
    }
}
