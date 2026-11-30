package org.fuin.porelo.planner.store.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.TextEdit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A story's second-level sections of the person's own headings, written and removed by name. */
class BodySectionsOwnSectionsTest {

    /** A made-up story id. */
    private static final String ID = "ST01"; // not-a-citation

    private static final String STORY =
            "**What a user gains.** A gain.\n\n**The test.** A test.\n\n"
                    + "## Why\n\nA reason.\n\n"
                    + "## The shape\n\nOne window.\n\n- a\n- b\n\n"
                    + "## Acceptance\n\n- Measured.\n\n"
                    + "## To be checked\n\n- Read it.\n\n"
                    + "## Also needs\n\n- example-lib#3\n";

    @Test
    void aPersonsSectionIsRemovedWithItsHeadingAndEveryOtherByteStays() {
        // Harm: a section removed by its heading that takes a neighbor or leaves its heading.
        assertThat(edited(STORY, section("The shape", null)))
                .as("the shape removed, every other byte as it was")
                .isEqualTo(STORY.replace("## The shape\n\nOne window.\n\n- a\n- b\n\n", ""));
    }

    @Test
    void theFourSectionsOfAStoryAreRemovedAndAlsoNeedsStays() {
        // Harm: the sections of a story that its agent cannot clear through the planner.
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.STORY,
                        null,
                        Map.of(),
                        Set.of(TextEdit.Part.ACCEPTANCE, TextEdit.Part.TO_BE_CHECKED),
                        null,
                        List.of(
                                new TextEdit.Section("Why", null),
                                new TextEdit.Section("The shape", null)));

        assertThat(BodySections.edited(ID, STORY, edit))
                .as("only the lead parts and the list of issues are left")
                .isEqualTo(
                        "**What a user gains.** A gain.\n\n**The test.** A test.\n\n"
                                + "## Also needs\n\n- example-lib#3\n");
    }

    @Test
    void aPersonsSectionIsReplacedByItsHeadingAndANewHeadingIsAddedAtTheEnd() {
        // Harm: a section written to the wrong place or a new heading placed among the planner's.
        assertThat(edited(STORY, section("Why", "A better reason.\n\nTwo paragraphs.")))
                .as("the reason replaced in place")
                .isEqualTo(
                        STORY.replace(
                                "## Why\n\nA reason.\n\n",
                                "## Why\n\nA better reason.\n\nTwo paragraphs.\n\n"));
        assertThat(edited(STORY, section("Risks", "Few.")))
                .as("a new heading goes after the last line")
                .isEqualTo(STORY + "\n## Risks\n\nFew.\n");
        assertThat(
                        edited(
                                "Words.\n\n## Why\n\nA reason.",
                                section("Why", "More."),
                                section("Risks", "Few.")))
                .as("sections are applied in the order named, an added one ends with a line feed")
                .isEqualTo("Words.\n\n## Why\n\nMore.\n\n## Risks\n\nFew.\n");
    }

    @Test
    void aSectionWrittenWithItsOwnTextChangesNothing() {
        // Harm: a save sent again that rewrites the story and moves its version.
        assertThat(edited(STORY, section("Why", "A reason."))).isEqualTo(STORY);
        assertThat(edited(STORY, section("Missing", null))).isEqualTo(STORY);
    }

    @Test
    void eachKnownPartIsWrittenAndRemovedOnAStory() {
        // Harm: a story whose acceptance, plan, questions or checks only an issue can change.
        for (final TextEdit.Part part :
                List.of(
                        TextEdit.Part.PLAN,
                        TextEdit.Part.ACCEPTANCE,
                        TextEdit.Part.OPEN_QUESTIONS,
                        TextEdit.Part.TO_BE_CHECKED)) {
            final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
            written.put(part, "- New.");
            final String body =
                    BodySections.edited(
                            ID,
                            "**What a user gains.** A gain.\n",
                            new TextEdit(TextEdit.Kind.STORY, null, written, Set.of()));
            assertThat(body)
                    .as("the %s added after the lead", part)
                    .isEqualTo(
                            "**What a user gains.** A gain.\n\n## "
                                    + part.heading()
                                    + "\n\n- New.\n");
            assertThat(
                            BodySections.edited(
                                    ID,
                                    body,
                                    new TextEdit(
                                            TextEdit.Kind.STORY, null, Map.of(), EnumSet.of(part))))
                    .as("the %s removed again", part)
                    .isEqualTo("**What a user gains.** A gain.\n");
        }
    }

    @Test
    void aHeadingThatStandsTwiceIsRefusedNamingItAndItsLines() {
        // Harm: a guess at which of two sections of one name is meant.
        final String twice = "Words.\n\n## Notes\n\nOne.\n\n## Plan\n\n- p\n\n## Notes\n\nTwo.\n";

        final TextEdit.Refused refused =
                catchThrowableOfType(
                        TextEdit.Refused.class,
                        () -> BodySections.edited(ID, twice, edit(section("Notes", null))));

        assertThat(refused).as("the repeated heading is refused").isNotNull();
        assertThat(refused.part()).isEqualTo("Notes");
        assertThat(refused.fault()).isEqualTo(TextEdit.Fault.SECTIONS);
        assertThat(refused).hasMessageContaining("lines 3 and 11");
        assertThat(BodySections.edited(ID, twice, edit(new TextEdit.Section("Other", "Text."))))
                .as("a section of another name is written beside the repeated one")
                .isEqualTo(twice + "\n## Other\n\nText.\n");
    }

    @Test
    void aTextHoldingAHeadingOfTheFirstOrSecondLevelIsRefused() {
        // Harm: a text that opens a section of its own and leaves the story's sections unclear.
        for (final String text : List.of("One.\n## Inner", "# Top", "One.\n\n## Why")) {
            final TextEdit.Refused refused =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () -> BodySections.edited(ID, STORY, edit(section("Why", text))));
            assertThat(refused).as("the text %s", text).isNotNull();
            assertThat(refused.fault()).isEqualTo(TextEdit.Fault.HEADING);
            assertThat(refused.part()).isEqualTo("Why");
        }
    }

    @Test
    void aHeadingOfAPartTheStoryHasItsOwnWayToWriteIsRefused() {
        // Harm: a part written twice, once as a part and once as a section of the same name.
        for (final String heading :
                List.of(
                        "Plan",
                        "Acceptance",
                        "Open questions",
                        "To be checked",
                        "Findings",
                        "What must be true",
                        "Why this size",
                        "What a user gains",
                        "The test",
                        "Also needs")) {
            final TextEdit.Refused refused =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () -> BodySections.edited(ID, STORY, edit(section(heading, "Text."))));
            assertThat(refused).as("the heading %s", heading).isNotNull();
            assertThat(refused.part()).isEqualTo(heading);
        }
    }

    private static TextEdit edit(final TextEdit.Section... sections) {
        return new TextEdit(TextEdit.Kind.STORY, null, Map.of(), Set.of(), null, List.of(sections));
    }

    private static String edited(final String body, final TextEdit.Section... sections) {
        return BodySections.edited(ID, body, edit(sections));
    }

    @Test
    void aTextHoldingASetextHeadingOrARawHeadingTagIsRefused() {
        // Harm: a heading of the first or second level that GitHub renders and the planner never
        // sees, so a later write runs through the section it opens.
        for (final String text :
                List.of(
                        "Injected\n---",
                        "Injected\n===",
                        "Injected\n  ---  ",
                        "One.\n\nInjected\n-",
                        "<h2>Injected</h2>",
                        "<H1 class=\"x\">Injected</H1>",
                        "Words <h3>x</h3>")) {
            final TextEdit.Refused refused =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () -> BodySections.edited(ID, STORY, edit(section("Why", text))));
            assertThat(refused).as("the section text %s", text).isNotNull();
            assertThat(refused.fault()).isEqualTo(TextEdit.Fault.HEADING);
            final TextEdit.Refused part =
                    catchThrowableOfType(
                            TextEdit.Refused.class,
                            () ->
                                    BodySections.edited(
                                            ID,
                                            STORY,
                                            new TextEdit(
                                                    TextEdit.Kind.STORY,
                                                    null,
                                                    Map.of(TextEdit.Part.PLAN, text),
                                                    Set.of())));
            assertThat(part).as("the plan %s", text).isNotNull();
        }
    }

    @Test
    void aThematicBreakAfterABlankLineAndHeadingTagsInCodeAreNoHeading() {
        // Harm: a text refused for what GitHub renders as a rule or as code.
        assertThat(edited(STORY, section("Why", "One.\n\n---\n\nTwo.")))
                .contains("One.\n\n---\n\nTwo.");
        assertThat(edited(STORY, section("Why", "```\n<h2>x</h2>\n---\n```")))
                .contains("<h2>x</h2>");
        assertThat(edited(STORY, section("Why", "Use `<h2>` and a list:\n\n- a\n---")))
                .as("a rule after a list item is no heading")
                .contains("- a\n---");
    }

    @Test
    void aFenceInsideAnHtmlBlockIsRefusedSinceGitHubReadsItAsHtml() {
        // Harm: a fence the planner counts as code while GitHub ends it with the HTML block, so
        // the heading after it is real on GitHub and unseen here.
        final String attack = "<div>\n```\n</div>\n\n## Injected\n\n<div>\n```\n</div>";
        final TextEdit.Refused refused =
                catchThrowableOfType(
                        TextEdit.Refused.class,
                        () -> BodySections.edited(ID, STORY, edit(section("Why", attack))));
        assertThat(refused).isNotNull();
        assertThat(refused.fault()).isEqualTo(TextEdit.Fault.OPEN_BLOCK);
        for (final String text :
                List.of("<script>\nx\n</script>", "<style>\nx\n</style>", "<textarea>\nx")) {
            assertThat(
                            catchThrowableOfType(
                                    TextEdit.Refused.class,
                                    () ->
                                            BodySections.edited(
                                                    ID, STORY, edit(section("Why", text)))))
                    .as(text)
                    .isNotNull();
        }
        assertThat(edited(STORY, section("Why", "<div>\nA block.\n</div>\n\n```\ncode\n```")))
                .as("a fence after the block's blank line is code")
                .contains("```\ncode\n```");
    }

    @Test
    void aSectionRemovedOrRewrittenBeforeASetextSectionKeepsItWhole() {
        // Harm: a section removed together with the Setext section GitHub shows after it, or a
        // person's own Markdown refused for being ordinary.
        for (final String underline : List.of("---", "===")) {
            final String tail = "Setext heading\n" + underline + "\n\nIts body.\n";
            final String held = "Words.\n\n## Why\n\nA reason.\n\n" + tail;

            assertThat(BodySections.read(held).ambiguity()).as("no ambiguity").isEmpty();
            assertThat(edited(held, section("Why", null)))
                    .as("the section removed, the Setext section whole")
                    .isEqualTo("Words.\n\n" + tail);
            assertThat(edited(held, section("Why", "New.")))
                    .as("the section rewritten, the Setext section whole")
                    .isEqualTo("Words.\n\n## Why\n\nNew.\n\n" + tail);
        }
        assertThat(BodySections.read("Words.\n\n## Why\n\nA.\n\n---\n\nB.\n").ambiguity())
                .as("a rule after a blank line is none")
                .isEmpty();
    }

    @Test
    void aStageResultOnABodyWithASetextHeadingIsStillWritten() {
        // Harm: a person's own Markdown blocking every write to the body, stage results included.
        final String held = "Covers.\n\n## Plan\n\n- Old.\n\nNotes\n---\n\nKept.\n";

        assertThat(BodySections.read(held).with(BodySections.Part.PLAN, "- New.").text())
                .isEqualTo("Covers.\n\n## Plan\n\n- New.\n\nNotes\n---\n\nKept.\n");
    }

    @Test
    void aSectionKeepsTheBodysCrLfLineEndingsAndAPersonsOwnTextUnderAHeadingIsNotChecked() {
        // Harm: a body with CRLF rewritten with LF, or a person's own markup refused by a write
        // elsewhere.
        final String crlf =
                "Words.\r\n\r\n## Why\r\n\r\nA reason.\r\n\r\n## The shape\r\n\r\n<div>\r\n```\r\n"
                        + "code\r\n```\r\n</div>\r\n";
        assertThat(edited(crlf, section("Why", "Two\nlines.")))
                .isEqualTo(crlf.replace("A reason.", "Two\r\nlines."));
    }

    private static TextEdit.Section section(final String heading, final @Nullable String text) {
        return new TextEdit.Section(heading, text);
    }

    @Test
    void anIssuesOrStorysOwnHeadingIsRenamedWhereItStands() {
        // Harm: a renamed decision moves past the plan or changes another section's bytes.
        final String body =
                "Covers.\r\n\r\n## Decided by the operator\n\r\nOld.\r\n\r\n"
                        + "## Plan\r\n\r\nKept.\r\n";
        for (final TextEdit.Kind kind : TextEdit.Kind.values()) {
            final TextEdit edit =
                    new TextEdit(
                            kind,
                            null,
                            Map.of(),
                            Set.of(),
                            null,
                            List.of(
                                    new TextEdit.Section(
                                            "Decided by the operator", "New.", "Decided")));
            assertThat(BodySections.edited(ID, body, edit))
                    .as("the heading is renamed in place for %s", kind)
                    .isEqualTo(
                            body.replace("## Decided by the operator", "## Decided")
                                    .replace("Old.", "New."));
        }
    }

    @Test
    void aRenameCannotTakeAReservedOrExistingHeadingOrGuessAMissingSection() {
        // Harm: a rename merges two sections or disguises a named part as a person's section.
        for (final String as : List.of("Plan", "Also needs", "The shape")) {
            assertThat(
                            catchThrowableOfType(
                                    TextEdit.Refused.class,
                                    () -> edited(STORY, new TextEdit.Section("Why", "New.", as))))
                    .as("a conflicting destination %s", as)
                    .isNotNull();
        }
        assertThat(
                        catchThrowableOfType(
                                TextEdit.Refused.class,
                                () ->
                                        edited(
                                                STORY,
                                                new TextEdit.Section(
                                                        "Missing", "New.", "Decided"))))
                .as("an in-place rename needs the old section")
                .isNotNull();
        final String repeated = "Words.\n\n## Why\n\nOne.\n\n## Why\n\nTwo.\n";
        assertThat(
                        catchThrowableOfType(
                                TextEdit.Refused.class,
                                () ->
                                        edited(
                                                repeated,
                                                new TextEdit.Section("Why", "New.", "Decided"))))
                .as("a rename must not guess which heading is meant")
                .isNotNull();
    }

    @Test
    void aRenameUsesTheWholeNameOfAnExistingUnderlinedHeading() {
        // Harm: a multiline Setext heading is merged with a renamed section or blocks another name.
        final String body = "Words.\n\n## Why\n\nOld.\n\nDecision\nrecord\n---\n\nKept.\n";
        assertThat(
                        catchThrowableOfType(
                                TextEdit.Refused.class,
                                () ->
                                        edited(
                                                body,
                                                new TextEdit.Section(
                                                        "Why", "New.", "Decision record"))))
                .as("the whole existing underlined heading conflicts")
                .isNotNull();
        assertThat(edited(body, new TextEdit.Section("Why", "New.", "Decision")))
                .as("one line of that heading alone is not its name")
                .isEqualTo(body.replace("## Why", "## Decision").replace("Old.", "New."));
    }
}
