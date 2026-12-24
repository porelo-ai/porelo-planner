package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import java.time.Duration;
import java.util.List;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.Capability;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.junit.jupiter.api.Test;

/**
 * A repository's labels read through the issues interface and corrected in one batch, and the
 * labels kept after it.
 */
class RepositoryLabelsCorrectTest {

    private static final ScopeRef ALPHA = scope("alpha");

    private static final ScopeRef BETA = scope("beta");

    private final MemoryTracker memory = new MemoryTracker(List.of("Idea"));

    private final CountingTracker counting = new CountingTracker(memory);

    private final RepositoryLabels labels =
            new RepositoryLabels(
                    counting,
                    RepositoryLabelsCorrectTest::scope,
                    TrackerLimits.WRITE_WITHIN,
                    () -> MemoryTracker.GITHUB_DEFAULTS);

    private static ScopeRef scope(final String repository) {
        return new ScopeRef("https://github.com/o/" + repository);
    }

    /** Seeds a repository with the topic labels, the one named of another color, and a default. */
    private void seed(final ScopeRef scope, final String differing) {
        for (final TopicLabels.Label topic : TopicLabels.ALL) {
            memory.label(
                    scope,
                    new Label(
                            topic.name(),
                            topic.name().equals(differing) ? "000000" : topic.color(),
                            topic.description()));
        }
        memory.label(scope, new Label("bug", "d73a4a", "Something isn't working"));
    }

    private static RepositoryWarning.Call delete(final String name) {
        return new RepositoryWarning.Call(RepositoryWarning.Call.Action.DELETE, name, null, null);
    }

    private static RepositoryWarning.Call create(final TopicLabels.Label topic) {
        return new RepositoryWarning.Call(
                RepositoryWarning.Call.Action.CREATE,
                topic.name(),
                topic.color(),
                topic.description());
    }

    private static RepositoryWarning.Call update(final TopicLabels.Label topic) {
        return new RepositoryWarning.Call(
                RepositoryWarning.Call.Action.UPDATE,
                topic.name(),
                topic.color(),
                topic.description());
    }

    private static TopicLabels.Label topic(final String name) {
        return TopicLabels.ALL.stream()
                .filter(t -> t.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    /** The warnings a fresh store shows from the labels the tracker holds now. */
    private List<RepositoryWarning> warningsAsTheTrackerHolds(final String repository) {
        final RepositoryLabels fresh =
                new RepositoryLabels(
                        memory,
                        RepositoryLabelsCorrectTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);
        fresh.read(List.of(repository), () -> false);
        return fresh.warnings(List.of(repository));
    }

    @Test
    void eachRepositorysLabelsAreReadWithOneViewOfItsOwnScope() {
        // Harm: the labels are asked more than once per repository, or of the wrong scope, so a
        // project's first read costs more calls and shows another repository's labels.
        seed(ALPHA, "tests");
        seed(BETA, "");

        labels.read(List.of("alpha", "beta"), () -> false);

        assertThat(counting.reads())
                .as("one Labels view per repository, of its own scope, and nothing else")
                .containsExactly(new View.Labels(ALPHA), new View.Labels(BETA));
        assertThat(labels.warnings(List.of("alpha", "beta")))
                .as("each repository warned of from its own labels")
                .extracting(RepositoryWarning::repository, RepositoryWarning::differing)
                .containsExactly(tuple("alpha", List.of("tests")), tuple("beta", List.of()));
    }

    @Test
    void aRepositoryLackingOnePlatformLabelAndHoldingTheOtherInAnotherColorIsSetRight() {
        // Harm: a repository of a project left without windows, or with a macos of the person's
        // own color, so a platform label the planner sets looks different in each repository.
        for (final TopicLabels.Label each : TopicLabels.ALL) {
            if (each.name().equals("windows")) {
                continue;
            }
            memory.label(
                    ALPHA,
                    new Label(
                            each.name(),
                            each.name().equals("macos") ? "ffffff" : each.color(),
                            each.description()));
        }
        labels.read(List.of("alpha"), () -> false);
        final RepositoryWarning warning = labels.warnings(List.of("alpha")).getFirst();
        assertThat(warning.missing()).as("the platform label lacking").containsExactly("windows");
        assertThat(warning.differing()).as("the other one's color").containsExactly("macos");

        labels.correct("alpha", warning.calls());

        assertThat(warning.calls())
                .as("the calls the correction made")
                .containsExactly(create(topic("windows")), update(topic("macos")));
        assertThat(warningsAsTheTrackerHolds("alpha"))
                .as("both platform labels in their one color and description afterwards")
                .isEmpty();
    }

    @Test
    void aWholeCorrectionIsOneExecuteOfABatchPerCallWithoutExpectations() {
        // Harm: a correction made call by call costs a request per label, one guarded by an
        // expectation is refused for an issue's change that has nothing to do with labels, and
        // one call refused takes the calls beside it down with it.
        seed(ALPHA, "tests");
        labels.read(List.of("alpha"), () -> false);
        counting.reset();

        labels.correct("alpha", List.of(delete("bug"), update(topic("tests")), delete("question")));

        assertThat(counting.executes()).as("the calls of execute").hasSize(1);
        final List<Batch> batches = counting.executes().getFirst();
        assertThat(batches).as("a batch per call").hasSize(3);
        assertThat(batches)
                .as("no batch guarded")
                .allSatisfy(each -> assertThat(each.expectations()).isEmpty());
        assertThat(batches.stream().map(each -> each.commands().getFirst()).toList())
                .as("the commands, in the correction's order")
                .hasExactlyElementsOfTypes(
                        Command.DeleteLabel.class,
                        Command.UpdateLabel.class,
                        Command.DeleteLabel.class);
        assertThat(counting.reads()).as("the reads a whole correction makes").isEmpty();
        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings once every command stands")
                .isEmpty();
        assertThat(warningsAsTheTrackerHolds("alpha"))
                .as("the warnings from the labels the tracker holds after the correction")
                .isEmpty();
    }

    @Test
    void aFailedCorrectionLeavesTheLabelsAsTheTrackerHoldsThemAndSaysSo() {
        // Harm: a correction refused halfway is shown as made, or as not begun though its first
        // command stands, so the window offers the wrong calls next.
        seed(ALPHA, "tests");
        labels.read(List.of("alpha"), () -> false);
        memory.failLabel("tests", new Failure.Refused(null, "secret words of the tracker"));

        assertThatThrownBy(
                        () ->
                                labels.correct(
                                        "alpha",
                                        List.of(
                                                delete("bug"),
                                                update(topic("tests")),
                                                delete("question"))))
                .as("the refusal, named by its kind alone")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("the tracker refused the call: Refused")
                .hasMessageNotContaining("secret words");

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings kept, as the tracker holds the labels")
                .isEqualTo(warningsAsTheTrackerHolds("alpha"));
        assertThat(labels.warnings(List.of("alpha")).getFirst().defaults())
                .as("the default deleted before the refusal no longer warned of")
                .doesNotContain("bug");
        assertThat(labels.warnings(List.of("alpha")).getFirst().differing())
                .as("the label the refused command was for still warned of")
                .containsExactly("tests");
    }

    @Test
    void aRateLimitOnACorrectionIsToldWithItsWaitAndChangesNoLabel() {
        // Harm: a rate limit told as a refused correction, without its wait, so the window asks
        // again at once, or the labels shown as corrected though nothing was written.
        seed(ALPHA, "tests");
        labels.read(List.of("alpha"), () -> false);
        final List<RepositoryWarning> before = labels.warnings(List.of("alpha"));
        memory.failNextExecute(new Failure.RateLimited(Duration.ofSeconds(42), "slow down"));

        assertThatThrownBy(() -> labels.correct("alpha", List.of(update(topic("tests")))))
                .as("the rate limit")
                .isInstanceOfSatisfying(
                        StoreException.Unreachable.class,
                        limited ->
                                assertThat(limited.retryAfter())
                                        .as("the wait the tracker asked for")
                                        .isEqualTo(Duration.ofSeconds(42)))
                .hasMessageContaining("42 seconds");

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings after a correction of which nothing was written")
                .isEqualTo(before);
    }

    @Test
    void aRateLimitOnARereadIsToldWithItsWait() {
        // Harm: a rate limit on a correction's preview told as a refused read, so the window does
        // not wait before it asks again.
        seed(ALPHA, "tests");
        memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(7), "slow down"));

        assertThatThrownBy(() -> labels.reread("alpha"))
                .as("the rate limit")
                .isInstanceOfSatisfying(
                        StoreException.Unreachable.class,
                        limited ->
                                assertThat(limited.retryAfter())
                                        .as("the wait the tracker asked for")
                                        .isEqualTo(Duration.ofSeconds(7)));
    }

    @Test
    void aCorrectionThatFailsBeforeTheLabelsWereReadClaimsNoLabelMissing() {
        // Harm: a repository whose labels were never read is warned as lacking every topic label
        // after one failed call, and the window offers to create labels the repository holds.
        memory.failNextExecute(new Failure.Unreachable("no answer"));

        assertThatThrownBy(() -> labels.correct("alpha", List.of(create(topic("tests")))))
                .as("a correction the tracker did not answer")
                .isInstanceOf(StoreException.Unreachable.class);

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings of a repository whose labels were never read")
                .isEmpty();
    }

    @Test
    void aCommandTheTrackerDoesNotOfferIsRefusedAsNotSavable() {
        // Harm: the person's correction is answered as an unreadable board, not as a correction
        // the tracker cannot make.
        seed(ALPHA, "");
        labels.read(List.of("alpha"), () -> false);
        memory.failLabel("bug", new Failure.NotSupported(Capability.LABEL_EDIT, "no edits"));

        assertThatThrownBy(() -> labels.correct("alpha", List.of(delete("bug"))))
                .as("a delete the tracker does not offer")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("does not offer the call Delete");
    }

    @Test
    void aLabelGoneBeforeItsDeleteCountsAsDeleted() {
        // Harm: a correction refused because a person deleted a default label meanwhile.
        seed(ALPHA, "");
        labels.read(List.of("alpha"), () -> false);
        memory.failLabel("bug", new Failure.NotFound("bug", "gone"));

        labels.correct("alpha", List.of(delete("bug")));

        assertThat(labels.warnings(List.of("alpha")))
                .as("the warnings once the default is gone")
                .isEmpty();
    }

    @Test
    void anUpdateOfALabelGoneIsRefusedNamingTheLabel() {
        // Harm: an update of a label a person deleted meanwhile reported as made.
        labels.read(List.of("alpha"), () -> false);

        assertThatThrownBy(() -> labels.correct("alpha", List.of(update(topic("tests")))))
                .as("an update of a label the repository no longer has")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("the label tests is no longer in the repository");
    }

    @Test
    void aColorSetInCapitalsMatchesTheTopicLabelAfterwards() {
        // Harm: a label set to its topic color, given in capitals, is warned as differing at once.
        seed(ALPHA, "tests");
        labels.read(List.of("alpha"), () -> false);

        labels.correct(
                "alpha",
                List.of(
                        delete("bug"),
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
