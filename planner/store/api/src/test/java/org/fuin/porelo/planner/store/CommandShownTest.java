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
}
