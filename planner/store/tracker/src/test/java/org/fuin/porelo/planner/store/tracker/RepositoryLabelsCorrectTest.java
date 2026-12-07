package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.wire.adapter.FunctionNotSupported;
import org.junit.jupiter.api.Test;

/** A correction of a repository's labels, call by call, and the labels kept after it. */
class RepositoryLabelsCorrectTest {

    /** A tracker whose labels are the topic labels but one, and whose calls do what is given. */
    private static class Calls implements RepositoryLabels.Forge {

        @Override
        public RepositoryLabels.Page<RepositoryLabels.Label> labels(
                final String token, final String owner, final String repository, final int page) {
            return new RepositoryLabels.Page<>(
                    TopicLabels.ALL.stream()
                            .map(
                                    topic ->
                                            new RepositoryLabels.Label(
                                                    topic.name(),
                                                    topic.name().equals("tests")
                                                            ? "000000"
                                                            : topic.color(),
                                                    topic.description()))
                            .toList(),
                    false);
        }

        @Override
        public void delete(
                final String token,
                final String owner,
                final String repository,
                final String name) {}

        @Override
        public void create(
                final String token,
                final String owner,
                final String repository,
                final String name,
                final String color,
                final String description) {}

        @Override
        public void update(
                final String token,
                final String owner,
                final String repository,
                final String name,
                final String color,
                final String description) {}
    }

    @Test
    void aCorrectionThatFailsBeforeTheLabelsWereReadClaimsNoLabelMissing() {
        // Harm: a repository whose labels were never read is warned as lacking every topic label
        // after one failed call, and the window offers to create labels the repository holds.
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new Calls() {
                            @Override
                            public void create(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name,
                                    final String color,
                                    final String description) {
                                throw new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE);
                            }
                        });

        assertThatThrownBy(
                        () ->
                                labels.correct(
                                        "t",
                                        "o",
                                        "alpha",
                                        List.of(
                                                new RepositoryWarning.Call(
                                                        RepositoryWarning.Call.Action.CREATE,
                                                        "tests",
                                                        "fbca04",
                                                        "Tests and what runs them"))))
                .isInstanceOf(ForgeIssuesRefused.class);

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings of a repository whose labels were never read")
                .isEmpty();
    }

    @Test
    void aCallTheAdapterDoesNotOfferIsRefusedAsNotSavable() {
        // Harm: the person's correction is answered as an unreadable board, not as a correction
        // the tracker's adapter cannot make.
        final RepositoryLabels labels =
                new RepositoryLabels(
                        new Calls() {
                            @Override
                            public void delete(
                                    final String token,
                                    final String owner,
                                    final String repository,
                                    final String name) {
                                throw new FunctionNotSupported("deleteLabel");
                            }
                        });
        labels.read("t", "o", List.of("alpha"));

        assertThatThrownBy(
                        () ->
                                labels.correct(
                                        "t",
                                        "o",
                                        "alpha",
                                        List.of(
                                                new RepositoryWarning.Call(
                                                        RepositoryWarning.Call.Action.DELETE,
                                                        "bug",
                                                        null,
                                                        null))))
                .as("a delete the adapter does not offer")
                .isInstanceOf(StoreException.NotSavable.class);
    }

    @Test
    void aColorSetInCapitalsMatchesTheTopicLabelAfterwards() {
        // Harm: a label set to its topic color, given in capitals, is warned as differing at once.
        final RepositoryLabels labels = new RepositoryLabels(new Calls());
        labels.read("t", "o", List.of("alpha"));

        labels.correct(
                "t",
                "o",
                "alpha",
                List.of(
                        new RepositoryWarning.Call(
                                RepositoryWarning.Call.Action.UPDATE,
                                "tests",
                                "FBCA04",
                                "Tests and what runs them")));

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings once the label holds its topic color")
                .isEmpty();
    }
}
