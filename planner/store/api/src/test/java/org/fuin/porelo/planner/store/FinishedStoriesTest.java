package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Guards release membership independently of HTTP and any concrete store. */
class FinishedStoriesTest {

    /** Release cuts exclude a whole UTC calendar day. */
    private static final LocalDate AFTER = LocalDate.of(2026, 1, 2);

    /** Reopened or rejected work must not ship as completed in release notes. */
    @Test
    void onlyCurrentCompletionsAfterTheWholeDayAreSelectedFromOneBoard() {
        final AtomicInteger reads = new AtomicInteger();
        final PlanningStore store =
                store(
                        List.of(
                                story("ST9", "Done", "2026-01-04T00:00:00Z"),
                                story("ST2", "Done", "2026-01-03T00:00:00Z"),
                                story("ST1", "Done", "2026-01-02T23:59:59.999999999Z"),
                                story("ST3", "Backlog", "2026-01-05T00:00:00Z"),
                                story("ST4", "Rejected", "2026-01-05T00:00:00Z"),
                                story("ST5", "Done", "2026-01-03T00:00:00Z")),
                        reads);
        assertThat(store.finishedStories(AFTER))
                .as("release rows retain their identity, title, link and exact completion time")
                .containsExactly(
                        new FinishedStory(
                                "ST2",
                                "Story ST2",
                                URI.create("https://example.org/ST2"),
                                Instant.parse("2026-01-03T00:00:00Z")),
                        new FinishedStory(
                                "ST5",
                                "Story ST5",
                                URI.create("https://example.org/ST5"),
                                Instant.parse("2026-01-03T00:00:00Z")),
                        new FinishedStory(
                                "ST9",
                                "Story ST9",
                                URI.create("https://example.org/ST9"),
                                Instant.parse("2026-01-04T00:00:00Z")));
        assertThat(reads.get()).as("the whole selection describes one snapshot").isEqualTo(1);
        assertThat(store.finishedStories(LocalDate.of(9999, 12, 31)))
                .as("the largest request day does not overflow a next-day calculation")
                .isEmpty();
    }

    /** Missing dates must not silently remove completed work from release notes. */
    @Test
    void oneUnknownCompletionTimeRefusesTheWholeRelease() {
        final PlanningStore store =
                store(
                        List.of(
                                story("ST1", "Done", "2026-01-04T00:00:00Z"),
                                story("ST2", "Done", null)),
                        new AtomicInteger());
        assertThatThrownBy(() -> store.finishedStories(AFTER))
                .as("a partial release would hide a completed story")
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("close time");
    }

    /** An empty release is legitimate when the source has no matching completion. */
    @Test
    void noCompletedStoriesAnswersAnEmptyRelease() {
        assertThat(
                        store(
                                        List.of(
                                                story("ST1", "Backlog", null),
                                                story("ST2", "Rejected", null)),
                                        new AtomicInteger())
                                .finishedStories(AFTER))
                .as("open and rejected stories need no completion dates")
                .isEmpty();
    }

    /** Supplies one immutable board and counts reads to catch mixed revisions. */
    private static PlanningStore store(final List<Story> stories, final AtomicInteger reads) {
        final Board board =
                new Board(
                        new Revision("release@1"),
                        new Workflow(
                                List.of("Backlog", "Done", "Rejected"),
                                List.of(),
                                List.of("Done", "Rejected")),
                        stories,
                        List.of(),
                        new Work(Map.of(), List.of()));
        return new PlanningStore() {
            /** Counts the snapshot reads observed by the caller. */
            @Override
            public Board board() {
                reads.incrementAndGet();
                return board;
            }

            /** Keeps this unit fixture independent of a source. */
            @Override
            public Board refresh() {
                return board();
            }
        };
    }

    /** Deliberately permits a stale time on a reopened or rejected story. */
    private static Story story(final String id, final String state, final @Nullable String at) {
        return new Story(
                id,
                "Story " + id,
                state,
                true,
                "High",
                null,
                List.of(),
                "",
                URI.create("https://example.org/" + id),
                true,
                at == null ? null : Instant.parse(at),
                List.of());
    }
}
