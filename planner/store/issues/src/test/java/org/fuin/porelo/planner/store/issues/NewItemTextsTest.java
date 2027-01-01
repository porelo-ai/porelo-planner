package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/** The body a new issue is made with from the text an analysis's agent gave. */
class NewItemTextsTest {

    // Harm: the person accepts an analysis and none of its new issues is made.
    @Test
    void anIssueGivenInItsUsualFormKeepsEachSectionAsItsOwn() throws IOException {
        final String given = given();

        final BodySections body = BodySections.read(body(given));

        assertThat(body.text()).as("the text as the agent gave it").isEqualTo(given);
        assertThat(body.ambiguity()).as("what is unclear in it").isEmpty();
        assertThat(body.part(BodySections.Part.WHAT_MUST_BE_TRUE).orElseThrow())
                .as("what must be true")
                .startsWith("The README.md of utils4j ends with one sentence")
                .doesNotContain("## ");
        assertThat(body.ownSections()).as("its own sections").containsKey("What is there now");
        assertThat(body.part(BodySections.Part.PLAN).orElseThrow()).startsWith("Append, after");
        assertThat(body.part(BodySections.Part.ACCEPTANCE).orElseThrow()).startsWith("- The last");
    }

    // Harm: a proposed issue states a decision the operator never took, or leaves sections no
    // later save can write.
    @Test
    void aWholeTextWithADoubledBlankOrForeignSectionIsRefused() throws IOException {
        final String given = given();
        for (final String wrong :
                List.of(
                        given + "\n## Plan\nAgain.\n",
                        given + "\n## Operator decisions\n- Yes.\n",
                        given + "\nHidden\n======\nKeep this.\n",
                        given + "\n<h2>Hidden</h2>\nKeep this.\n",
                        given + "\n## What is there now\nAgain.\n",
                        given + "\n## Also needs\n- x#1\n",
                        given + "\n```\nopen\n",
                        "## What must be true\n\n## Plan\nDo it.\n")) {
            assertThatThrownBy(() -> body(wrong))
                    .as(wrong.substring(Math.max(0, wrong.length() - 40)))
                    .isInstanceOf(StoreException.NotSavable.class);
        }
    }

    private static String body(final String text) {
        return NewItemTexts.issueBody(
                new NewIssue("engine", "A title", text, "XS", Worker.AGENT, null));
    }

    private static String given() throws IOException {
        try (InputStream in =
                Objects.requireNonNull(
                        NewItemTextsTest.class.getResourceAsStream("/proposed-issue.md"))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
