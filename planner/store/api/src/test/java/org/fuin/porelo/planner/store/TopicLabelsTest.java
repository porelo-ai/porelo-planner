package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import org.junit.jupiter.api.Test;

/** An item's labels: the topic labels the planner sets and the person's own it keeps. */
class TopicLabelsTest {

    @Test
    void aLabelNameHoldsOneToAThousandCharactersAndNothingThatHidesOrTurnsText() {
        assertThat(TopicLabels.wellFormed("needs-design")).isTrue();
        assertThat(TopicLabels.wellFormed("Größe 🙂")).isTrue();
        assertThat(TopicLabels.wellFormed("🙂".repeat(1_000))).as("a thousand characters").isTrue();
        assertThat(TopicLabels.wellFormed("a".repeat(1_001))).as("one more").isFalse();
        assertThat(TopicLabels.wellFormed("")).isFalse();
        // Named by their code points, so no character that hides or turns text stands in the
        // source.
        for (final int hidden :
                List.of(
                        0x0000, 0x001F, 0x007F, 0x0085, 0x009F, 0x061C, 0x200B, 0x200F, 0x202A,
                        0x202E, 0x2060, 0x2064, 0x2066, 0x206F, 0xFEFF, 0x2028, 0x2029, 0x00AD,
                        0x034F, 0x180E, 0xE0000, 0xE0001, 0xE0041, 0xE007F)) {
            assertThat(TopicLabels.wellFormed("a" + Character.toString(hidden) + "b"))
                    .as("U+%04X", hidden)
                    .isFalse();
        }
        assertThat(TopicLabels.wellFormed("a" + Character.toString(0x2065) + "b"))
                .as("U+2065, unassigned")
                .isTrue();
        assertThat(TopicLabels.wellFormed("a" + Character.toString(0xE0080) + "b"))
                .as("U+E0080, past the tag characters")
                .isTrue();
    }

    @Test
    void anItemsLabelsAreCheckedAndAWriteSetsOnlyTopicLabelsInTheirOwnOrder() {
        assertThat(TopicLabels.checked("AB1", List.of("tests", "needs-design")))
                .containsExactly("tests", "needs-design");
        assertThatThrownBy(() -> TopicLabels.checked("AB1", List.of("tests", "tests")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                TopicLabels.checked(
                                        "AB1", List.of("a" + Character.toString(0x202E) + "b")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(TopicLabels.topic(List.of("usability", "tests")))
                .containsExactly("tests", "usability");
        assertThatThrownBy(() -> TopicLabels.topic(List.of("bug")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(TopicLabels.after(List.of("usability", "needs-design"), List.of("tests")))
                .as("the person's own label is kept, the topic labels are replaced")
                .containsExactly("needs-design", "tests");
    }

    @Test
    void aTopicLabelInAnotherCaseIsTheTopicLabelAndIsNeverWrittenBesideIt() {
        // Harm: a label GitHub matches as a topic label in any case was kept beside it, so a write
        // named one label twice, or could not take it off.
        assertThat(TopicLabels.topicOf(List.of("Tests", "needs-design", "USABILITY")))
                .containsExactly("tests", "usability");
        assertThat(TopicLabels.after(List.of("Tests", "needs-design"), List.of("tests")))
                .containsExactly("needs-design", "tests");
        assertThat(TopicLabels.after(List.of("Tests", "needs-design"), List.of()))
                .containsExactly("needs-design");
        assertThat(
                        TopicLabels.same(
                                List.of("needs-design", "Tests"), List.of("tests", "Needs-Design")))
                .as("the same labels in another case and order")
                .isTrue();
        assertThat(TopicLabels.same(List.of("tests"), List.of("tests", "needs-design")))
                .as("a label left out")
                .isFalse();
    }

    @Test
    void thePlannersLabelsAreTheSevenTopicsThenTheTwoPlatformsEachWithItsColorAndDescription() {
        // Harm: a platform label missing from the set the correction walks and an edit checks, or
        // one in another color or wording than the one every repository carries.
        assertThat(TopicLabels.ALL)
                .extracting(
                        TopicLabels.Label::name,
                        TopicLabels.Label::color,
                        TopicLabels.Label::description,
                        TopicLabels.Label::platform)
                .containsExactly(
                        tuple("documentation", "0075ca", "Guides, references and decisions", false),
                        tuple("security", "b60205", "A guard, a secret or a trust boundary", false),
                        tuple("tests", "fbca04", "Tests and what runs them", false),
                        tuple("build", "5319e7", "Building, packaging, releasing and CI", false),
                        tuple("dependencies", "0366d6", "A dependency moved or pinned", false),
                        tuple("performance", "d4c5f9", "Time, memory or size", false),
                        tuple("usability", "c2e0c6", "What a person sees, reads or types", false),
                        tuple("windows", "bfdadc", "Runs on or concerns Windows", true),
                        tuple("macos", "bfdadc", "Runs on or concerns macOS", true));
        assertThat(TopicLabels.topic(List.of("macos", "tests", "windows")))
                .containsExactly("tests", "windows", "macos");
        assertThat(TopicLabels.refused(List.of("tests", "linux"))).isEqualTo("linux");
        assertThat(TopicLabels.after(List.of("Windows", "needs-design"), List.of("tests")))
                .as("Windows carried is the platform label, taken off when left out")
                .containsExactly("needs-design", "tests");
    }
}
