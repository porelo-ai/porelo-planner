package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.TextEdit;
import org.junit.jupiter.api.Test;

/** The answered entries an edit takes out of an issue's Open questions. */
class BodySectionsAnsweredTest {

    private static String without(final String body, final String... answered) {
        return BodySections.edited(
                "AA1", // not-a-citation
                body,
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        Map.of(),
                        Set.of(),
                        null,
                        List.of(),
                        List.of(),
                        null,
                        List.of(answered)));
    }

    // Harm: taking one entry out changes a person's other questions or the text beside them.
    @Test
    void anEntryGoesWithAllUnderItAndEveryOtherByteStays() {
        final String kept = "Covers.\r\n\n## Open questions\n\nA person decides:\r\n\r\n";
        final String first = "- Which language?\r\n  Say one.\n\n  - German\n  - English\n";
        final String rest = "* Who  pays?\r\n\n1. How long?\n\nWhere\nto?\n\n## Plan\r\n\nIt.";
        final String body = kept + first + rest;

        assertThat(without(body, "Which language? Say one. - German - English"))
                .as("the list entry with its own list")
                .isEqualTo(kept + rest);
        assertThat(without(body, "- Who pays?"))
                .as("whatever its blanks, and its neighbours stay apart")
                .isEqualTo(body.replace("* Who  pays?\r\n", ""));
        assertThat(without(body, "Where to?", "1. How long?"))
                .as("a paragraph, and two at once")
                .isEqualTo(body.replace("1. How long?\n\nWhere\nto?\n\n", ""));
    }

    // Harm: a question nobody answered is deleted, since the words are part of it or stand twice.
    @Test
    void aPartOfAnEntryAndWordsThatStandTwiceTakeNothingOut() {
        final String body =
                "## Open questions\n\n- Which language?\n  - German\n- Which size?\n- Which size?\n"
                        + "- Who pays? And when?\n- And when?\n\n"
                        + "```\n- In code?\n```\n\n## Plan\n\n- Elsewhere?\n";

        for (final String words :
                List.of(
                        "Which language?",
                        "German",
                        "Which size?",
                        "Who pays?",
                        "And when?",
                        "In code?",
                        "Elsewhere?",
                        "Not there?",
                        " - ")) {
            assertThat(without(body, words)).as(words).isEqualTo(body);
        }
        assertThat(BodySections.read(body).standsOpen("And when?")).as("one entry is it").isTrue();
        assertThat(BodySections.read(body).standsOpen("Who pays?")).as("a part").isFalse();
    }

    // Harm: an issue goes on showing a heading of open questions with none under it.
    @Test
    void theSectionGoesWithItsLastEntry() {
        assertThat(
                        without(
                                "Covers.\n\n## Open questions\n\n- One?\n\n- Two?\n\n## Plan\n\nIt.\n",
                                "One?",
                                "Two?"))
                .isEqualTo("Covers.\n\n## Plan\n\nIt.\n");
        assertThat(without("Covers.\n\n## Open questions\n\n- One?", "One?"))
                .isEqualTo("Covers.\n");
    }
}
