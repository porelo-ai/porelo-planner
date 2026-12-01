package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Text edits a board's summary cannot prove written after an interrupted save. */
class CommandShownTest {

    @Test
    void aParagraphEditOrSectionRenameCannotBeToldWrittenFromItsTitle() {
        // Harm: a held body edit is told saved merely because its title already stands.
        for (final TextEdit edit :
                List.of(
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                "Same title",
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(),
                                List.of(new TextEdit.Paragraph("Filed.", null))),
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                "Same title",
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(new TextEdit.Section("Why", "Chosen.", "Decided"))))) {
            final Command.SetText command =
                    new Command.SetText("c1", "AA1", edit, new Basis(Map.of()), Recheck.none());
            assertThat(CommandShown.showable(command))
                    .as("a title does not prove the body edit was written")
                    .isFalse();
        }
    }

    @Test
    void aMoveIsNotToldWrittenWhileTheIssuesTrackerDisagreesWithTheStateItShows() {
        // Harm: a move cut off before its close or its reopen told saved because the issue's
        // Status already names the state, so the issue stays warned and nobody is told.
        final Workflow workflow =
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished"));
        final Command.Write close =
                new Command.Write(
                        "c1",
                        "AA1",
                        new Writes(Map.of("AA1", "Finished"), Map.of()),
                        new Basis(Map.of()),
                        Recheck.none());
        final Issue done =
                new Issue("AA1", "porelo", "An issue", "Finished", "S", List.of(), null, null, "");

        assertThat(CommandShown.shows(close, board(workflow, done)))
                .as("closed on its tracker under Finished")
                .isTrue();
        assertThat(
                        CommandShown.shows(
                                close,
                                board(
                                        workflow,
                                        done.withWarnings(
                                                List.of(Warning.openUnderClosedState())))))
                .as("still open on its tracker under Finished")
                .isFalse();
    }

    private static Board board(final Workflow workflow, final Issue issue) {
        return new Board(
                new Revision("r"),
                workflow,
                List.of(),
                List.of(issue),
                new Work(Map.of(), List.of()),
                ProjectRepository.named(List.of("porelo")));
    }
}
