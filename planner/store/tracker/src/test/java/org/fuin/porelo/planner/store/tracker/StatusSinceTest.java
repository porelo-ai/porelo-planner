package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;

/** The time an item's Status value last changed, as the tracker gives it, and nothing else. */
class StatusSinceTest {

    private static final Map<String, String> NAMES =
            Map.of("F_status", FieldNames.STATUS, "F_size", FieldNames.SIZE);

    private static final Instant STATUS_AT = Instant.parse("2026-11-03T09:30:00Z");

    // Harm: another field's time, which moves when a size is set, is told as the state's.
    @Test
    void onlyTheStatusValueGivesTheTime() {
        final List<BoardModel.ItemValue> values =
                List.of(
                        new BoardModel.ItemValue(
                                "F_size",
                                "O_s",
                                "S",
                                null,
                                null,
                                Instant.parse("2026-11-20T00:00:00Z")),
                        new BoardModel.ItemValue(
                                "F_status", "O_idea", "Idea", null, null, STATUS_AT));

        assertThat(BoardMapping.statusSince(values, NAMES)).isEqualTo(STATUS_AT);
    }

    // Harm: a Status the tracker gave no time for is dated by a guess.
    @Test
    void aStatusWithoutATimeAndAnItemWithoutAStatusGiveNull() {
        assertThat(
                        BoardMapping.statusSince(
                                List.of(
                                        new BoardModel.ItemValue(
                                                "F_status", "O_idea", "Idea", null, null, null)),
                                NAMES))
                .isNull();
        assertThat(
                        BoardMapping.statusSince(
                                List.of(
                                        new BoardModel.ItemValue(
                                                "F_size", "O_s", "S", null, null, STATUS_AT)),
                                NAMES))
                .isNull();
    }

    // Harm: the copy of the board loses the time, so a restart answers every issue undated.
    @Test
    void theBoardCopyKeepsTheTimeOfAValue() {
        final BoardModel.ProjectItem item =
                new BoardModel.ProjectItem(
                        "I1",
                        false,
                        null,
                        List.of(
                                new BoardModel.ItemValue(
                                        "F_status", "O_idea", "Idea", null, null, STATUS_AT)),
                        new BoardModel.PageInfo(false, null),
                        1);

        final BoardModel.ProjectItem back = BoardCopyMapping.item(BoardCopyMapping.tracked(item));

        assertThat(back.values().getFirst().updatedAt()).isEqualTo(STATUS_AT);
    }
}
