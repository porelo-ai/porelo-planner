package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.store.issues.BodySections.Part;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** An agent's headings written as text into a part. */
class BodySectionsHeadingsAsTextTest {

    // Harm: a form of a heading still refuses the agent's text or opens a part of its own, or each
    // later write of the same part adds another backslash.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "# One | \\# One",
                "## Two ## | \\## Two ##",
                "##\tTab | \\##\tTab",
                "## | \\##",
                "a~   ## Indented | a~   \\## Indented",
                "Name~=== | Name~\\===",
                "Name~  --- | Name~  \\---",
                "## Two~--- | \\## Two~\\---",
                "a <H2 id='x'>b</H2> | a &lt;H2 id='x'>b&lt;/H2>",
                "\\<h1> | &lt;h1>",
                "`<h1>` and <h1> | `<h1>` and &lt;h1>",
                "~```~## In code~```~# Out | ```~## In code~```~\\# Out",
            })
    void aHeadingBecomesTextOnceAndForAll(final String given, final String expected) {
        final String written = BodySections.headingsAsText(given.replace('~', '\n'));

        assertThat(written).isEqualTo(expected.replace('~', '\n'));
        assertThat(BodySections.headingsAsText(written)).as("given again").isEqualTo(written);
        assertThat(
                        BodySections.read("## Findings\n\nNone.\n")
                                .with(Part.PLAN, written)
                                .part(Part.PLAN))
                .as("read back from the part")
                .contains(written);
    }

    // Harm: what is no heading for the writer is changed in the agent's text for nothing.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "### Three",
                "#979 is done",
                "- ## In a list",
                "> ## In a quote",
                "a\n\n    ## Indented code",
                "a\n\n---\n\nb",
                "| a | b |\n|---|---|",
                "~~~\nName\n===\n<h1>\n~~~",
                "Write `<h2>` or `## Name`.",
                "<hr> <h7>",
            })
    void whatOpensNoPartStaysAsWritten(final String text) {
        assertThat(BodySections.headingsAsText(text)).isEqualTo(text);
        assertThat(BodySections.read("").with(Part.PLAN, text).part(Part.PLAN)).contains(text);
    }
}
