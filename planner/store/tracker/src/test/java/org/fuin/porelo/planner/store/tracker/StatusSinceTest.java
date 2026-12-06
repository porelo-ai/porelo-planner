package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;

/** The time an item's Status value last changed, as GitHub gives it, and nothing else. */
class StatusSinceTest {

    private static final Map<String, String> NAMES =
            Map.of("F_status", FieldNames.STATUS, "F_size", FieldNames.SIZE);

    private static final Instant STATUS_AT = Instant.parse("2026-11-03T09:30:00Z");

    // Harm: another field's time, which moves when a size is set, is told as the state's.
    @Test
    void onlyTheStatusValueGivesTheTime() {
        final List<GitHubGraphQl.ItemValue> values =
                List.of(
                        new GitHubGraphQl.ItemValue(
                                "F_size",
                                "O_s",
                                "S",
                                null,
                                null,
                                Instant.parse("2026-11-20T00:00:00Z")),
                        new GitHubGraphQl.ItemValue(
                                "F_status", "O_idea", "Idea", null, null, STATUS_AT));

        assertThat(ItemsBoardReader.statusSince(values, NAMES)).isEqualTo(STATUS_AT);
    }

    // Harm: a Status GitHub gave no time for is dated by a guess.
    @Test
    void aStatusWithoutATimeAndAnItemWithoutAStatusGiveNull() {
        assertThat(
                        ItemsBoardReader.statusSince(
                                List.of(
                                        new GitHubGraphQl.ItemValue(
                                                "F_status", "O_idea", "Idea", null, null, null)),
                                NAMES))
                .isNull();
        assertThat(
                        ItemsBoardReader.statusSince(
                                List.of(
                                        new GitHubGraphQl.ItemValue(
                                                "F_size", "O_s", "S", null, null, STATUS_AT)),
                                NAMES))
                .isNull();
    }

    // Harm: the copy of the board loses the time, so a restart answers every issue undated.
    @Test
    void theBoardCopyKeepsTheTimeOfAValue() {
        final GitHubGraphQl.ProjectItem item =
                new GitHubGraphQl.ProjectItem(
                        "I1",
                        false,
                        null,
                        List.of(
                                new GitHubGraphQl.ItemValue(
                                        "F_status", "O_idea", "Idea", null, null, STATUS_AT)),
                        new GitHubGraphQl.PageInfo(false, null),
                        1);

        final GitHubGraphQl.ProjectItem back =
                BoardCopyMapping.item(BoardCopyMapping.tracked(item));

        assertThat(back.values().getFirst().updatedAt()).isEqualTo(STATUS_AT);
    }
}
