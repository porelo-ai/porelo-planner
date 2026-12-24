package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Text edits a board's summary cannot prove written after an interrupted save. */
class CommandShownTest {

    @Test
    void aParagraphEditASectionRenameOrAnAttachmentCannotBeToldWrittenFromItsTitle() {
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
                                List.of(new TextEdit.Section("Why", "Chosen.", "Decided"))),
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                "Same title",
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(),
                                List.of(),
                                new AttachmentEdit.Remove("https://a", "![a](https://a)", 0)))) {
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

    @Test
    void aMoveBetweenOpenStatesThatLeavesAClosedIssueClosedIsToldWrittenOnlyWhileItStaysClosed() {
        // Harm: a move that was written and leaves the issue closed under its new state held for
        // good, since its warning stays; or one that was to reopen it told written while it is
        // still closed.
        final Workflow workflow =
                new Workflow(
                        List.of("Idea", "Backlog", "Finished"), List.of(), List.of("Finished"));
        final Writes.Landing stays = new Writes.Landing(false, false);
        final Writes.Landing reopens = new Writes.Landing(true, false);
        final Issue closedInIdea =
                new Issue("AA1", "porelo", "An issue", "Idea", "S", List.of(), null, null, "")
                        .withWarnings(List.of(Warning.closedUnderOpenState()));
        final Issue openInIdea =
                new Issue("AA1", "porelo", "An issue", "Idea", "S", List.of(), null, null, "");

        assertThat(CommandShown.shows(move("Idea", stays), board(workflow, closedInIdea)))
                .as("written, left closed as asked")
                .isTrue();
        assertThat(CommandShown.shows(move("Idea", stays), board(workflow, openInIdea)))
                .as("open, though the move was to leave it closed")
                .isFalse();
        assertThat(CommandShown.shows(move("Idea", reopens), board(workflow, closedInIdea)))
                .as("still closed, though the move was to reopen it")
                .isFalse();
        assertThat(CommandShown.shows(move("Idea", reopens), board(workflow, openInIdea)))
                .as("reopened")
                .isTrue();
        assertThat(CommandShown.shows(move("Idea", null), board(workflow, closedInIdea)))
                .as("a command that kept no landing is judged by the board alone")
                .isFalse();
    }

    private static Command.Write move(final String state, final Writes.@Nullable Landing landing) {
        return new Command.Write(
                "c1",
                "AA1",
                new Writes(
                        Map.of("AA1", state),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        landing == null ? Map.of() : Map.of("AA1", landing)),
                new Basis(Map.of()),
                Recheck.none());
    }

    private static Board board(final Workflow workflow, final Issue issue) {
        return new Board(
                new Revision("r"),
                workflow,
                List.of(),
                List.of(issue),
                ProjectRepository.named(List.of("porelo")));
    }
}
