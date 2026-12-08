package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A change of a title and named parts of a text. */
class TextEditTest {

    @Test
    void whatAnIssueCoversOrWhatMustBeTrueIsNeverRemovedAndAPartIsOfItsOwnKind() {
        // An issue without what must be true has no goal left; a story's part written into an
        // issue's body would open a paragraph nobody reads.
        for (final TextEdit.Part kept :
                Set.of(TextEdit.Part.COVERS, TextEdit.Part.WHAT_MUST_BE_TRUE)) {
            assertThatThrownBy(
                            () -> new TextEdit(TextEdit.Kind.ISSUE, null, Map.of(), Set.of(kept)))
                    .as("the removal of %s", kept)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(TextEdit.Part.GAIN, "More."),
                                        Set.of()))
                .as("a story's part in an issue's edit")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(TextEdit.Part.PLAN, "A plan."),
                                        Set.of(TextEdit.Part.PLAN)))
                .as("a part written and removed at once")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aStoryTakesTheFourPartsAnIssueTakesButNotFindings() {
        // Harm: a story whose acceptance or plan cannot be rewritten, or whose findings open a part
        // only an issue has.
        for (final TextEdit.Part part :
                Set.of(
                        TextEdit.Part.PLAN,
                        TextEdit.Part.ACCEPTANCE,
                        TextEdit.Part.OPEN_QUESTIONS,
                        TextEdit.Part.TO_BE_CHECKED)) {
            assertThat(new TextEdit(TextEdit.Kind.STORY, null, Map.of(), Set.of(part)).removed())
                    .as("the removal of %s on a story", part)
                    .containsExactly(part);
        }
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.STORY,
                                        null,
                                        Map.of(TextEdit.Part.FINDINGS, "A find."),
                                        Set.of()))
                .as("an issue's findings in a story's edit")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aStoryTakesWhatItCoversAndWhatMustBeTrueAndLosesNeither() {
        // Harm: a story's opening paragraph and its goal can only be written by hand on the
        // tracker, or an edit removes the goal the story is judged by.
        for (final TextEdit.Part part :
                List.of(TextEdit.Part.COVERS, TextEdit.Part.WHAT_MUST_BE_TRUE)) {
            assertThat(
                            new TextEdit(
                                            TextEdit.Kind.STORY,
                                            null,
                                            Map.of(part, "A text."),
                                            Set.of())
                                    .written())
                    .as("%s written on a story", part)
                    .containsOnlyKeys(part);
            assertThatThrownBy(
                            () -> new TextEdit(TextEdit.Kind.STORY, null, Map.of(), Set.of(part)))
                    .as("the removal of %s on a story", part)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aSectionNeedsAHeadingOfOneBoundedLineAndIsNamedOnce() {
        // Harm: a heading that opens another section, breaks a line or is named twice.
        for (final String heading :
                List.of(
                        "",
                        " Why",
                        "Why ",
                        "A # B",
                        "A\nB",
                        "A\u0007B",
                        "A\u2028B",
                        "A\u2029B",
                        "x".repeat(121))) {
            assertThatThrownBy(() -> new TextEdit.Section(heading, null))
                    .as("the heading %s", heading.length())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new TextEdit.Section("x".repeat(120), "Text.").heading()).hasSize(120);
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.STORY,
                                        null,
                                        Map.of(),
                                        Set.of(),
                                        null,
                                        List.of(
                                                new TextEdit.Section("Why", null),
                                                new TextEdit.Section("Why", "A."))))
                .as("one heading named twice")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(
                        new TextEdit(
                                        TextEdit.Kind.STORY,
                                        null,
                                        Map.of(),
                                        Set.of(),
                                        null,
                                        List.of(new TextEdit.Section("Why", null)))
                                .none())
                .as("a section is a change")
                .isFalse();
    }

    @Test
    void anIssueTakesItsOwnSectionsAndParagraphsAsTextChanges() {
        // Harm: an issue's own text is dropped as an empty edit before it reaches the store.
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        Map.of(),
                        Set.of(),
                        null,
                        List.of(new TextEdit.Section("Why", "Chosen.", "Decided")),
                        List.of(new TextEdit.Paragraph("Filed.", null)));
        assertThat(edit.none()).as("the edit names text").isFalse();
        assertThat(edit.text()).as("the body changes").isTrue();
        final TextEdit paragraph =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        Map.of(),
                        Set.of(),
                        null,
                        List.of(),
                        List.of(new TextEdit.Paragraph("Filed.", "Ready.")));
        assertThat(paragraph.none()).as("a paragraph alone is a change").isFalse();
        assertThat(paragraph.text()).as("a paragraph alone changes the body").isTrue();
    }

    @Test
    void aRenameNeedsAHeadingAndCannotConflictWithAnotherEntry() {
        // Harm: a malformed or overlapping rename creates an unintended section.
        for (final String as : List.of("", " Plan", "Bad\nHeading", "# Plan")) {
            assertThatThrownBy(() -> new TextEdit.Section("Why", "Text.", as))
                    .as("the rename takes a heading")
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new TextEdit.Section("Why", null, "Decided"))
                .as("a removed section cannot also be renamed")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(),
                                        Set.of(),
                                        null,
                                        List.of(new TextEdit.Section("Why", "Text.", "Why"))))
                .as("the new heading cannot be the existing heading")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(),
                                        Set.of(),
                                        null,
                                        List.of(
                                                new TextEdit.Section("Why", "Text.", "Decided"),
                                                new TextEdit.Section("Decided", "Other."))))
                .as("one entry cannot overwrite another entry's rename")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new TextEdit(
                                        TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(),
                                        Set.of(),
                                        null,
                                        List.of(),
                                        List.of(
                                                new TextEdit.Paragraph("Filed.", "New."),
                                                new TextEdit.Paragraph("Filed.", null))))
                .as("a paragraph is targeted once")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Harm: a refused title answers the control characters it was refused for, so the person's
    // window or a log line reads an escape, a NUL or text turned around.
    @Test
    void aRefusedTitlesFoundReplacesControlAndTurningCharacters() {
        final TextEdit.Refused refused =
                new TextEdit.Refused(
                        "AA1",
                        "title",
                        TextEdit.Fault.BLANK_LINE,
                        "Fix \u001B[31mred\u0000 and \u202Eturned\tend",
                        "A title is one line.");

        assertThat(refused.found())
                .as("each control or turning character stands as U+FFFD")
                .isEqualTo("Fix \uFFFD[31mred\uFFFD and \uFFFDturned\uFFFDend");
        assertThat(refused.getMessage())
                .as("the message names the same found")
                .endsWith("Found: Fix \uFFFD[31mred\uFFFD and \uFFFDturned\uFFFDend");
    }

    // Harm: a plain found is changed, or the bound is lost once characters are replaced.
    @Test
    void aPlainFoundStaysAsItIsAndTheBoundHolds() {
        assertThat(
                        new TextEdit.Refused(
                                        "AA1",
                                        "title",
                                        TextEdit.Fault.BLANK_LINE,
                                        "A plain line",
                                        "A title is one line.")
                                .found())
                .as("unchanged")
                .isEqualTo("A plain line");
        assertThat(
                        new TextEdit.Refused(
                                        "AA1",
                                        "title",
                                        TextEdit.Fault.BLANK_LINE,
                                        "\u0007".repeat(300),
                                        "A title is one line.")
                                .found())
                .as("still 200 code points")
                .isEqualTo("\uFFFD".repeat(200));
    }
}
