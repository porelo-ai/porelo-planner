package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.fuin.porelo.planner.core.work.Snapshot;

/** The assistants of the person the planner started on the board, as the work record keeps them. */
public final class BoardAssistants {

    /** The most assistants kept per project; past it the oldest is dropped. */
    public static final int MOST = 200;

    private final WorkRun.Record record;
    private final Clock clock;

    BoardAssistants(final WorkRun.Record record, final Clock clock) {
        this.record = record;
        this.clock = clock;
    }

    /**
     * Whether a key is an offer: a canonical lowercase UUID.
     *
     * @param key the key
     * @return whether it is one
     */
    public static boolean offerKey(final String key) {
        try {
            return UUID.fromString(key).toString().equals(key);
        } catch (final IllegalArgumentException notOne) {
            return false;
        }
    }

    /**
     * Notes the offer an assistant is started under, with the clock's time.
     *
     * @param offer the offer, a canonical lowercase UUID
     * @throws IllegalArgumentException when it is none
     */
    void note(final String offer) {
        if (!offerKey(offer)) {
            throw new IllegalArgumentException("An offer is a canonical lowercase UUID");
        }
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Map<String, Instant> kept =
                            new LinkedHashMap<>(snapshot.boardAssistants());
                    kept.put(offer, clock.instant());
                    while (kept.size() > MOST) {
                        kept.remove(oldestBeside(kept, offer));
                    }
                    final Snapshot written =
                            snapshot.withBoardAssistants(snapshot.generation() + 1, kept);
                    session.preflight(written);
                    session.write(written);
                    return Boolean.TRUE;
                });
    }

    /**
     * The oldest assistant but the one just noted, which a clock set back would make the oldest.
     */
    private static String oldestBeside(final Map<String, Instant> kept, final String noted) {
        return kept.entrySet().stream()
                .filter(each -> !each.getKey().equals(noted))
                .min(Map.Entry.comparingByValue())
                .orElseThrow()
                .getKey();
    }
}
