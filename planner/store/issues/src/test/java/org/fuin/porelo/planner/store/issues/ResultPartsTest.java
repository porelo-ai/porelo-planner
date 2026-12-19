package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Which parts of an issue a stage's result would write over a person's words. */
class ResultPartsTest {

    private static final String BEFORE =
            "**Why this size.** One module.\n\n**What must be true.** It works.\n\n"
                    + "## Plan\n\nOld.\n\n## To be checked\n\n- The bound.\n";

    private static final StageResult RESULT =
            new StageResult(
                    StageResult.Kind.ANALYSIS,
                    List.of(
                            new StageResult.ForIssue(
                                    "AA1",
                                    "In analysis",
                                    "Analyzed",
                                    "Read it.",
                                    "L",
                                    "Two modules.",
                                    90,
                                    List.of(),
                                    List.of("A finding."))));

    private static Issue issue(
            final String text, final @Nullable String size, final @Nullable Double estimate) {
        return new Issue(
                "AA1",
                "porelo",
                "Title",
                "In analysis",
                size,
                List.of(),
                null,
                null,
                text,
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null);
    }

    private static List<String> taken(final Issue now) {
        return ResultParts.taken(now, RESULT, ResultParts.stood(issue(BEFORE, "M", null)));
    }

    private static String written() {
        return BodySections.read(BEFORE)
                .withResult(RESULT.kind(), RESULT.issues().getFirst())
                .text();
    }

    @Test
    void eachPartAPersonWroteSinceIsNamed() {
        // Harm: a person's words in a part are written over, as nobody saw them there.
        assertThat(taken(issue(BEFORE.replace("One module.", "Theirs."), "M", null)))
                .containsExactly("Why this size");
        assertThat(taken(issue(BEFORE.replace("Old.", "Theirs."), "M", null)))
                .containsExactly("Plan");
        assertThat(taken(issue(BEFORE.replace("## Plan\n\nOld.\n\n", ""), "M", null)))
                .as("a plan taken away")
                .containsExactly("Plan");
        assertThat(taken(issue(BEFORE.replace("The bound.", "Theirs."), "M", null)))
                .as("a section the result takes away")
                .containsExactly("To be checked");
        assertThat(taken(issue(BEFORE + "\n## Findings\n\n- Theirs.\n", "M", null)))
                .containsExactly("Findings");
        assertThat(taken(issue(BEFORE, "XL", 30.0))).containsExactly("Size", "Estimate");
    }

    @Test
    void aPartThatAppearedInAnIssueJudgedWithNoneIsNamed() {
        // Harm: an issue judged with no part at all reads as one nobody knows anything of, so a
        // person's first words there are written over.
        final Map<String, String> none = ResultParts.stood(issue("", null, null));

        assertThat(none).as("each part is kept as not there").isNotEmpty();
        assertThat(none.values()).containsOnly("");
        assertThat(ResultParts.taken(issue("", null, null), RESULT, none)).isEmpty();
        assertThat(ResultParts.taken(issue("## Plan\n\nTheirs.\n", "XL", 30.0), RESULT, none))
                .containsExactly("Plan", "Size", "Estimate");
    }

    @Test
    void whatStandsAsJudgedOrAsTheResultWritesItAndAnyOtherPartNamesNone() {
        // Harm: an edit of another part, or a try before that landed in part, refuses the finished
        // work.
        assertThat(taken(issue(BEFORE, "M", null))).as("as judged").isEmpty();
        assertThat(taken(issue(written(), "L", 90.0))).as("written whole").isEmpty();
        assertThat(taken(issue(BEFORE, "L", 90.0))).as("written in part").isEmpty();
        assertThat(
                        taken(
                                issue(
                                        BEFORE.replace("It works.", "It works well.")
                                                + "\n## Acceptance\n\nTry it.\n",
                                        "M",
                                        null)))
                .as("other parts")
                .isEmpty();
    }

    @Test
    void aStoreThatToldNothingWhenItWasJudgedNamesNone() {
        // Harm: a result nobody kept the parts of can never be saved.
        assertThat(ResultParts.taken(issue(BEFORE, "XL", null), RESULT, Map.of())).isEmpty();
    }
}
