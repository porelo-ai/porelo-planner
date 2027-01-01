package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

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
     * @param story the story whose pre-analysis it is for, or null for none
     * @throws IllegalArgumentException when it is none
     */
    void note(final String offer, final @Nullable String story) {
        note(offer, story, null);
    }

    /**
     * Claims a story for the pre-analysis of one offer, before anything moves the story.
     *
     * @param offer the offer, a canonical lowercase UUID
     * @param story the story
     * @param settled the story's earlier offers whose moves of it are known to have ended
     * @return false, and nothing noted, while another offer's move of the story is not settled
     */
    boolean claim(final String offer, final String story, final Set<String> settled) {
        return note(offer, story, settled);
    }

    /** Forgets an offer whose story was surely never moved, so nothing was started under it. */
    void forget(final String offer) {
        changed(offer, null);
    }

    /** Keeps an offer as one of no story, once its story stands where it came from. */
    void letGo(final String offer) {
        changed(offer, start -> new BoardStart(start.at(), null));
    }

    /** Lays a change on the offer where the record still holds it; null takes the offer out. */
    private void changed(
            final String offer,
            final java.util.function.@Nullable UnaryOperator<BoardStart> change) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final BoardStart start = snapshot.boardAssistants().get(offer);
                    if (start == null) {
                        return Boolean.FALSE;
                    }
                    final Map<String, BoardStart> kept =
                            new LinkedHashMap<>(snapshot.boardAssistants());
                    if (change == null) {
                        kept.remove(offer);
                    } else {
                        kept.put(offer, change.apply(start));
                    }
                    final Snapshot written =
                            snapshot.withBoardAssistants(snapshot.generation() + 1, kept);
                    session.preflight(written);
                    session.write(written);
                    return Boolean.TRUE;
                });
    }

    private boolean note(
            final String offer, final @Nullable String story, final @Nullable Set<String> settled) {
        if (!offerKey(offer)) {
            throw new IllegalArgumentException("An offer is a canonical lowercase UUID");
        }
        return record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    if (settled != null
                            && snapshot.boardAssistants().entrySet().stream()
                                    .anyMatch(
                                            each ->
                                                    String.valueOf(story)
                                                                    .equals(each.getValue().story())
                                                            && !settled.contains(each.getKey()))) {
                        return Boolean.FALSE;
                    }
                    final Map<String, BoardStart> kept =
                            new LinkedHashMap<>(snapshot.boardAssistants());
                    kept.put(offer, new BoardStart(clock.instant(), story));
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
     * The start of each story's newest assistant, by the story's id.
     *
     * @param starts the assistants the record keeps, by offer
     * @return the offers, by story
     */
    public static Map<String, String> ofStories(final Map<String, BoardStart> starts) {
        final Map<String, String> offers = new LinkedHashMap<>();
        starts.entrySet().stream()
                .sorted(Map.Entry.comparingByValue(Comparator.comparing(BoardStart::at)))
                .forEach(
                        each -> {
                            final String story = each.getValue().story();
                            if (story != null) {
                                offers.put(story, each.getKey());
                            }
                        });
        return offers;
    }

    /**
     * The oldest assistant but the one just noted, which a clock set back would make the oldest.
     */
    private static String oldestBeside(final Map<String, BoardStart> kept, final String noted) {
        return kept.entrySet().stream()
                .filter(each -> !each.getKey().equals(noted))
                .min(Map.Entry.comparingByValue(Comparator.comparing(BoardStart::at)))
                .orElseThrow()
                .getKey();
    }
}
