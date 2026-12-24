package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.junit.jupiter.api.Test;

/** The lines of the section Attachments, added and taken out one by one. */
class BodySectionsAttachmentsTest {

    /** A made-up issue id. */
    private static final String ID = "AA1"; // not-a-citation

    private static final String A = "- ![a.png](https://files.example.org/a/1)";

    private static final String B = "- b.mp4 (1.2 MB)\n\n  [b.mp4](https://files.example.org/a/2)";

    private static final AttachmentEdit ADD_A =
            new AttachmentEdit.Add("https://files.example.org/a/1", A);

    private static final AttachmentEdit ADD_B =
            new AttachmentEdit.Add("https://files.example.org/a/2", B);

    private static AttachmentEdit remove(final AttachmentEdit added, final int left) {
        return new AttachmentEdit.Remove(added.address(), added.entry(), left);
    }

    private static AttachmentEdit removeA(final int left) {
        return remove(ADD_A, left);
    }

    private static String edited(final String held, final AttachmentEdit... edits) {
        String text = held;
        for (final AttachmentEdit edit : edits) {
            text = BodySections.edited(ID, text, TextEdit.of(TextEdit.Kind.ISSUE, edit));
        }
        return text;
    }

    @Test
    void twoFilesAttachedInARowBothStandAndEveryOtherByteStays() {
        // Harm: the second file attached takes the first one's line, or a person's words.
        assertThat(edited("Covers it.\r\n\r\n## Plan\r\n\r\n- Do.  \r\n", ADD_A, ADD_B))
                .isEqualTo(
                        "Covers it.\r\n\r\n## Plan\r\n\r\n- Do.  \r\n\r\n## Attachments\r\n\r\n"
                                + A
                                + "\r\n"
                                + B.replace("\n", "\r\n")
                                + "\r\n");
        assertThat(edited("## Attachments\n\n" + A + "\n\n## Findings\n\n- One.\n", ADD_B))
                .as("above the next section")
                .isEqualTo("## Attachments\n\n" + A + "\n" + B + "\n\n## Findings\n\n- One.\n");
        assertThat(edited("## Attachments\n\n" + A, ADD_B))
                .as("after a last line without an ending")
                .isEqualTo("## Attachments\n\n" + A + "\n" + B);
    }

    @Test
    void aLineAfterAPersonsWordsInTheSectionIsStillReadAsAnAttachment() {
        // Harm: a file uploaded is linked where the tracker shows no link, so nobody finds it.
        for (final String words :
                List.of("A note.\n", "<div>\nx\n</div>\n", "- One\n", "\n", "", "\n\n")) {
            for (final String next : List.of("", "## Findings\n\n- One.\n", "Next\n---\n")) {
                final boolean joins = next.startsWith("Next") && !words.isBlank();
                final String after = joins ? "\n" + next : next;
                final String held = "## Attachments\n" + words + after;
                final String text = edited(held, ADD_A);
                assertThat(text).as(held).contains("\n\n" + A + "\n");
                assertThat(edited(text, ADD_A)).as("again").isEqualTo(text);
                assertThat(text.replace("\n", ""))
                        .as("nothing else is lost")
                        .isEqualTo(
                                ("## Attachments\n" + words + A + "\n" + after).replace("\n", ""));
            }
        }
    }

    @Test
    void aFileAttachedAgainAfterALostAnswerStandsOnce() {
        // Harm: a save sent again writes its line twice.
        final String once = edited("Covers it.\n", ADD_A);

        assertThat(edited(once, ADD_A)).isEqualTo(once);
        assertThat(edited("See " + A.substring(2) + ".\n", ADD_A))
                .as("a link in the text is not the section's")
                .contains("## Attachments\n\n" + A);
        assertThat(edited("## Attachments\n\n```\n" + A + "\n```\n", ADD_A))
                .as("nor is one in a code block")
                .endsWith("```\n\n" + A + "\n");
    }

    @Test
    void aVideoRemovedTakesBothItsPartsAndLeavesTheFileAfterIt() {
        // Harm: a removal leaves half of an entry, or takes a part of the next one.
        assertThat(edited("## Attachments\n\n", ADD_B, ADD_A, remove(ADD_B, 0)).stripTrailing())
                .isEqualTo("## Attachments\n\n" + A);
        assertThat(edited("Covers it.\n", ADD_B, ADD_A, remove(ADD_B, 0)))
                .isEqualTo("Covers it.\n\n## Attachments\n\n" + A + "\n");
        assertThat(edited("Covers it.\r\n", ADD_A, ADD_B, remove(ADD_B, 0)))
                .as("the last of two, with the text's own line endings")
                .isEqualTo("Covers it.\r\n\r\n## Attachments\r\n\r\n" + A + "\r\n");
        final String twice = "## Attachments\n\n" + B + "\n" + B + "\n";
        final String once = edited(twice, remove(ADD_B, 1));
        assertThat(once).as("one of two equal").isEqualTo("## Attachments\n\n" + B + "\n");
        assertThat(edited(once, remove(ADD_B, 1))).as("sent again").isEqualTo(once);
    }

    @Test
    void eachOfThreeFilesIsRemovedAndLeavesTheOthersByteForByte() {
        // Harm: a removal breaks the form a neighbor needs to be shown and fetched.
        final String m = "- m.mp4 (1.2 MB)\n\n  [m.mp4](https://files.example.org/a/m)\n";
        final String p = "- ![p.png](https://files.example.org/a/p)\n";
        final String n = "- n.mp4 (1.2 MB)\n\n  [n.mp4](https://files.example.org/a/n)\n";
        final String head = "Covers it.\n\n## Attachments\n\n";
        final String held = head + m + p + n;
        final java.util.function.BiFunction<String, String, AttachmentEdit.Add> add =
                (name, entry) ->
                        new AttachmentEdit.Add(
                                "https://files.example.org/a/" + name, entry.stripTrailing());

        assertThat(edited("Covers it.\n", add.apply("m", m), add.apply("p", p), add.apply("n", n)))
                .as("attached one after the other")
                .isEqualTo(held);
        assertThat(edited(held, remove(add.apply("m", m), 0))).isEqualTo(head + p + n);
        assertThat(edited(held, remove(add.apply("p", p), 0))).isEqualTo(head + m + n);
        assertThat(edited(held, remove(add.apply("n", n), 0))).isEqualTo(head + m + p);
        assertThat(
                        edited(
                                head + m + "\n" + p + "\n" + n,
                                remove(add.apply("p", p), 0),
                                remove(add.apply("n", n), 0)))
                .as("with empty lines around the image")
                .isEqualTo(head + m + "\n\n");
    }

    @Test
    void ofTwoEqualLinesOneRemovedAndSentAgainLeavesOne() {
        // Harm: a removal sent again takes the second of two equal lines too.
        final String held = "## Attachments\n\n" + A + "\n" + B + "\n" + A + "\n";
        final String once = edited(held, removeA(1));

        assertThat(once).isEqualTo("## Attachments\n\n" + A + "\n" + B + "\n");
        assertThat(edited(once, removeA(1))).as("sent again").isEqualTo(once);
        assertThat(edited(held, removeA(0))).as("both").isEqualTo("## Attachments\n\n" + B + "\n");
    }

    @Test
    void theSectionGoesWithItsLastLineUnlessAPersonsWordsStandInIt() {
        // Harm: a removal deletes what a person wrote, or leaves an empty heading behind.
        assertThat(
                        edited(
                                "One.\n\n## Attachments\n\n" + A + "\n\n## Findings\n\n- F.\n",
                                removeA(0)))
                .isEqualTo("One.\n\n## Findings\n\n- F.\n");
        assertThat(edited("One.\n\n## Attachments\n\n" + A + "\n", removeA(0))).isEqualTo("One.\n");
        assertThat(
                        edited(
                                "## Attachments\n\nMine.\n\n" + A + "\n\n## Findings\n\n- F.\n",
                                removeA(0)))
                .isEqualTo("## Attachments\n\nMine.\n\n\n## Findings\n\n- F.\n");
        for (final String untouched :
                List.of(
                        "See " + A.substring(2) + ".\n",
                        "## Attachments\n\n",
                        "## Attachments\n\nSee " + A + " here.\n",
                        "## Attachments\n\n<!--\n" + A + "\n-->\n",
                        "## Findings\n\n" + A + "\n")) {
            assertThat(edited(untouched, removeA(0))).as(untouched).isEqualTo(untouched);
        }
    }

    @Test
    void aTextWithTwoHeadingsAttachmentsRefusesBothChanges() {
        // Harm: a line is written to or taken from a section nobody meant.
        final String twice = "## Attachments\n\n" + A + "\n\n## Attachments\n\n" + A + "\n";
        for (final AttachmentEdit edit : List.of(ADD_A, ADD_B, removeA(0))) {
            final TextEdit.Refused refused =
                    catchThrowableOfType(TextEdit.Refused.class, () -> edited(twice, edit));
            assertThat(refused).as(edit.toString()).isNotNull();
            assertThat(refused.part()).isEqualTo("Attachments");
            assertThat(refused.fault()).isEqualTo(TextEdit.Fault.SECTIONS);
            assertThat(refused.getMessage()).contains("lines 1 and 5");
        }
    }

    @Test
    void whatIsNotOneEntryOfTheAddressIsRefused() {
        // Harm: an entry read from a damaged outbox opens a section of its own.
        for (final String entry :
                List.of(
                        A + "\n## Plan",
                        "## Plan",
                        "",
                        "<!-- " + A,
                        A + "\n" + A,
                        "Words.",
                        B + ".")) {
            assertThatThrownBy(
                            () ->
                                    edited(
                                            "Covers it.\n",
                                            new AttachmentEdit.Add(
                                                    "https://files.example.org/a/1", entry)))
                    .as(entry)
                    .isInstanceOf(TextEdit.Refused.class);
        }
    }

    @Test
    void aTextThatWouldGrowPastTheTrackersBoundIsRefused() {
        // Harm: the tracker cuts the text or refuses it without a reason the person can read.
        final TextEdit.Refused refused =
                catchThrowableOfType(
                        TextEdit.Refused.class,
                        () ->
                                BodySections.edited(
                                        ID,
                                        "Covers it.\n",
                                        TextEdit.of(TextEdit.Kind.ISSUE, ADD_A),
                                        new Takes.Most(40, "Elsewhere")));

        assertThat(refused.fault()).isEqualTo(TextEdit.Fault.LENGTH);
        assertThat(refused.part()).isEqualTo("Attachments");
    }

    @Test
    void theSectionIsNoSectionOfThePersonsOwn() {
        // Harm: a text edit written over the section drops every attachment at once.
        final String held = "## Attachments\n\n" + A + "\n\n## Why\n\nSo.\n";

        assertThat(BodySections.read(held).ownSections()).containsOnlyKeys("Why");
        for (final TextEdit.Section section :
                List.of(
                        new TextEdit.Section("Attachments", null),
                        new TextEdit.Section("Attachments", "Mine."),
                        new TextEdit.Section("Why", "So.", "Attachments"))) {
            assertThatThrownBy(
                            () ->
                                    BodySections.edited(
                                            ID,
                                            held,
                                            new TextEdit(
                                                    TextEdit.Kind.ISSUE,
                                                    null,
                                                    Map.of(),
                                                    Set.of(),
                                                    null,
                                                    List.of(section))))
                    .as(section.toString())
                    .isInstanceOf(TextEdit.Refused.class);
        }
    }
}
