package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The offers of the person's assistants, as a run notes them in the record. */
class BoardAssistantsTest {

    private static final Instant NOW = Instant.parse("2026-11-25T08:00:00Z");

    private final WorkRunSupport.Memory record = new WorkRunSupport.Memory();

    private final BoardAssistants assistants =
            new BoardAssistants(record, Clock.fixed(NOW, ZoneOffset.UTC));

    private static String offer(final int number) {
        return new UUID(0, number).toString();
    }

    @Test
    void anAssistantIsNotedWithItsStart() {
        // Harm: a call of the person's assistant is taken for any task's.
        assistants.note(offer(1));

        assertThat(record.value.boardAssistants()).containsExactly(Map.entry(offer(1), NOW));
        assertThat(record.value.generation()).as("one write further").isEqualTo(1);
    }

    @Test
    void theOldestIsDroppedPastTheBoundAndNeverTheOneNoted() {
        // Harm: a record that grows with every assistant until it is full and stops all work, or
        // an assistant that is forgotten as it starts, after the clock was set back.
        final Map<String, Instant> full = new HashMap<>();
        for (int at = 1; at <= BoardAssistants.MOST; at++) {
            full.put(offer(at), NOW.plusSeconds(at));
        }
        record.value = record.value.withBoardAssistants(1, full);

        assistants.note(offer(1000));

        assertThat(record.value.boardAssistants())
                .as("the bound, the oldest gone, the new one kept")
                .hasSize(BoardAssistants.MOST)
                .doesNotContainKey(offer(1))
                .containsKeys(offer(2), offer(1000));
    }

    @Test
    void aKeyThatIsNoCanonicalOfferIsRefusedAndNothingIsWritten() {
        // Harm: a key no offer has, or one written another way, stands for an assistant.
        for (final String key :
                List.of("", "talk", "1-1-1-1-1", "4F2C1D7E-8A3B-4C5D-9E6F-0A1B2C3D4E5F")) {
            assertThatThrownBy(() -> assistants.note(key))
                    .as("the key %s", key)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(record.writes).as("the writes").isZero();
    }
}
