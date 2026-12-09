package org.fuin.porelo.planner.store.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A board's copy written and read in a native image that holds no metadata but the jars' own, run
 * by {@code -Pnative}.
 */
class BoardCopyNativeTest {

    private static final BoardCopy.Project PROJECT =
            new BoardCopy.Project("github.com", "porelo-ai", 1);

    @TempDir Path directory;

    // Prevents a native planner from showing no board at start, because Fory cannot make the
    // copy's records through their constructors, which only the cache's own metadata allows.
    @Test
    void aCopyWithEveryKindOfRecordIsReadBackAsItWas() {
        final CopyFiles files =
                new CopyFiles() {
                    @Override
                    public FileAttribute<?>[] ownerOnlyFile() {
                        return new FileAttribute<?>[0];
                    }

                    @Override
                    public void requireOwnFile(final Path file, final boolean alone) {
                        // The files are the test's own.
                    }
                };
        final BoardCopy written = copy(PROJECT, "c0ffee0");

        new BoardCopies(directory, files).write(written);

        assertThat(new BoardCopies(directory, files).read(PROJECT))
                .as("the copy read back, equal to the one written")
                .contains(written);
    }

    private static BoardCopy copy(final BoardCopy.Project project, final String commit) {
        final TrackedItem.Issue issue =
                new TrackedItem.Issue(
                        "I_one",
                        11L,
                        1,
                        "One",
                        "# One\n\nText.",
                        "OPEN",
                        null,
                        Instant.parse("2026-11-21T10:00:00Z"),
                        "porelo-ai/porelo-planner",
                        List.of("story"),
                        null,
                        new TrackedItem.Links(
                                List.of(
                                        new TrackedItem.Link(
                                                "I_two", 12L, 2, "porelo-ai/porelo-planner")),
                                true,
                                "cursor-1",
                                3),
                        new TrackedItem.Links(List.of(), false, null, 0),
                        "Story",
                        List.of(new TrackedItem.Choice("Priority", "Urgent")));
        final TrackedItem one =
                new TrackedItem(
                        "PVTI_one",
                        false,
                        issue,
                        List.of(
                                new TrackedItem.Value(
                                        "PVTSSF_status", "opt-1", "Backlog", null, null),
                                new TrackedItem.Value("PVTF_estimate", null, null, null, 82.0)),
                        Instant.parse("2026-11-21T10:01:00Z"),
                        true,
                        2);
        return new BoardCopy(
                project,
                commit,
                List.of("porelo-planner"),
                Instant.parse("2026-11-21T10:05:00Z"),
                new TrackerBoard(
                        "PVT_one",
                        Map.of("Status", "PVTSSF_status"),
                        Map.of("PVTSSF_status", "Status", "PVTF_estimate", "Estimate"),
                        Map.of("Status", Map.of("Backlog", "opt-1")),
                        List.of("The field Size is missing"),
                        Map.of("PVTSSF_status", 11L, "PVTF_estimate", 12L),
                        List.of("High", "Medium", "Low")),
                List.of(one, new TrackedItem("PVTI_draft", true, null, List.of(), null, false, 0)),
                new ChangeCursor(
                        Instant.parse("2026-11-21T10:04:00Z"),
                        List.of(
                                new ChangeCursor.Page(
                                        null, "W/\"etag-1\"", true, List.of("PVTI_one")),
                                new ChangeCursor.Page("c1", null, false, List.of()))),
                List.of(
                        // An item held over the list is one of the board's, read by id.
                        new OverlaidItem(
                                "PVTI_one",
                                one,
                                false,
                                "version-2",
                                List.of("version-1", "absent"))),
                List.of(
                        new TrackedWait("I_far", "other-org/elsewhere", 7, false),
                        new TrackedWait("I_hidden", "other-org/private", 8, null)),
                List.of(
                        new TrackedUnlisted("I_made", "porelo-planner", 4, "Made by hand", "Story"),
                        new TrackedUnlisted("I_plain", "porelo-planner", 5, "Plain", null)),
                "board-token-1",
                List.of(new TrackedList("porelo-planner", "list-token-1")));
    }
}
