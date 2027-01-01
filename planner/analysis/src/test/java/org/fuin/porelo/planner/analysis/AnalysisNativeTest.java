package org.fuin.porelo.planner.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The analysis in a native image that holds no metadata but the jars' own, run by {@code -Pnative}.
 */
class AnalysisNativeTest {

    // Prevents a native planner from refusing every agent's result because the reader of the
    // result format or the enums it names were left out of the image.
    @Test
    void readsAResultAndAnswersItsPoint() {
        final Fakes fakes = new Fakes();
        final Analyses analyses = fakes.analyses();
        final Made made = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true);
        analyses.start(made.id());

        analyses.resultGiven(
                made.id(),
                "porelo",
                Fakes.result(
                        1,
                        "ASKING",
                        Fakes.finding("f1", true),
                        Fakes.question("q1"),
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"}]"));
        analyses.answer(
                made.id(), Fakes.key(analyses, made.id(), "porelo/f1"), new Answer.Reject("No."));

        assertThat(analyses.view(made.id()).points())
                .extracting(AnalysisView.PointView::standing)
                .as("the finding rejected, the proposal open")
                .containsExactly(AnalysisView.Standing.REJECTED, AnalysisView.Standing.OPEN);
        assertThat(analyses.view(made.id()).questions()).as("the question").hasSize(1);
    }
}
