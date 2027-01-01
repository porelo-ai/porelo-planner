package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The minutes left of each issue. */
class MinutesLeftTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of(
                                    "Idea",
                                    "Backlog",
                                    "Implementing",
                                    "Review",
                                    "Finished",
                                    "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), "Review");

    private final List<Issue> issues = new ArrayList<>();

    private Workflow workflow = WORKFLOW;

    // Minutes told for work that is done would promise a story later than it ends.
    @Test
    void anIssueInReviewOrClosedHasNoMinutesLeft() {
        issue("own#1", "Review", "M", 30.0, null);
        issue("own#2", "Backlog", "M", 30.0, null);
        issue("own#3", "Finished", "M", 30.0, null);

        assertThat(MinutesLeft.of(board()))
                .as("only the issue in Backlog has minutes left")
                .containsOnlyKeys("own#2");
    }

    // An analysis's or an estimate's end taken for the review state would leave out the minutes of
    // work still to build; review is where the last work ends.
    @Test
    void underPorelosOwnRulesAnAnalyzedOrEstimatedIssueKeepsItsMinutesAndOneInReviewHasNone() {
        // The states of porelo-project's workflow and the work rules a tracked project runs.
        final Workflow workflow =
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Accepted",
                                        "In analysis",
                                        "Analyzed",
                                        "Under estimation",
                                        "Estimated",
                                        "Backlog",
                                        "Implementing",
                                        "Reading",
                                        "Reworking",
                                        "Review",
                                        "Rework",
                                        "Finishing",
                                        "Finished",
                                        "Rejected"),
                                List.of(),
                                List.of("Finished", "Rejected"))
                        .marked(
                                List.of(
                                        "In analysis",
                                        "Under estimation",
                                        "Implementing",
                                        "Reading",
                                        "Reworking"),
                                "Review");
        issue("own#1", "Analyzed", "M", 30.0, null);
        issue("own#2", "Estimated", "S", 30.0, null);
        issue("own#3", "Review", "M", 30.0, null);
        final Board board =
                new Board(
                        new Revision("r1"),
                        workflow,
                        List.of(
                                new Story(
                                        "own#100",
                                        "A story",
                                        "Analyzed",
                                        "High",
                                        null,
                                        List.of("own#1", "own#2", "own#3"),
                                        "",
                                        null,
                                        true)),
                        List.copyOf(issues),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("own", "other")),
                        List.of(),
                        false);

        assertThat(MinutesLeft.of(board))
                .as("the analyzed and the estimated issue are left to build")
                .containsOnlyKeys("own#1", "own#2");
    }

    // Minutes from the wrong source would promise a story sooner or later than its record says.
    @Test
    void minutesComeFromTheEstimateThenTheRepositoryMedianThenTheMedianOfEveryRepository() {
        issue("own#1", "Backlog", "S", 20.0, null);
        issue("own#2", "Backlog", "S", null, null);
        issue("other#3", "Backlog", "S", null, null);
        issue("own#4", "Backlog", "L", null, null);
        finished("own", "S", 10.0, 20.0, 30.0, 40.0, 50.0);
        finished("other", "S", 100.0, 110.0);

        assertThat(MinutesLeft.of(board()))
                .as("own#1 its estimate; own#2 the S median of own; other#3 the S median of all")
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("own#1", 20.0, "own#2", 30.0, "other#3", 40.0));
    }

    // Harm: two or three lucky issues stand for a size, so a story is promised on a guess that
    // looks measured.
    @Test
    void fourMeasuredIssuesOfASizeGiveNoMinutesAndFiveDo() {
        issue("own#1", "Backlog", "S", null, null);
        finished("own", "S", 10.0, 20.0, 30.0, 40.0);

        assertThat(MinutesLeft.of(board())).as("four measured").isEmpty();

        finished("own", "S", 50.0);

        assertThat(MinutesLeft.of(board()))
                .as("five measured: their median")
                .isEqualTo(Map.of("own#1", 30.0));
    }

    // Harm: a new project shows no minutes for weeks, or keeps its first guess although its own
    // issues say otherwise by now.
    @Test
    void aSizeWithNeitherAnEstimateNorAMedianTakesTheSeedAndAMedianReplacesIt() {
        workflow = WORKFLOW.withSeed(Map.of("S", 25.0, "M", 70.0));
        issue("own#1", "Backlog", "S", null, null);
        issue("own#2", "Implementing", "M", null, 30.0);
        issue("own#3", "Backlog", "L", null, null);
        issue("own#4", "Backlog", "M", 15.0, null);
        finished("own", "S", 1.0, 2.0, 3.0, 4.0);

        assertThat(MinutesLeft.of(board()))
                .as("the seed of S; of M, less what it took; none for L; the estimate before it")
                .isEqualTo(Map.of("own#1", 25.0, "own#2", 40.0, "own#4", 15.0));

        finished("other", "S", 5.0);

        assertThat(MinutesLeft.of(board()))
                .as("the project's median of S now that five are measured")
                .containsEntry("own#1", 3.0);
    }

    // Harm: work given up half way pulls down what every later issue of its size is expected to
    // take.
    @Test
    void aRejectedIssueNeverCounts() {
        issue("own#1", "Backlog", "S", null, null);
        finished("own", "S", 10.0, 20.0, 30.0, 40.0);
        issue("own#50", "Rejected", "S", null, 1.0);

        assertThat(MinutesLeft.of(board())).as("still four measured").isEmpty();
    }

    // Work that took longer than expected must not count as negative time left.
    @Test
    void theMinutesAnIssuesWorkTookAreTakenOffItsExpectationNeverBelowZero() {
        issue("own#1", "Implementing", "S", 30.0, 12.0);
        issue("own#2", "Implementing", "S", 30.0, 45.0);

        assertThat(MinutesLeft.of(board()))
                .as("18 minutes left of 30, and none of an overrun")
                .containsExactlyInAnyOrderEntriesOf(Map.of("own#1", 18.0, "own#2", 0.0));
    }

    // Two of the largest figures summed as one double would turn the median into infinity.
    @Test
    void theMedianOfTheLargestFiguresStaysFinite() {
        issue("own#1", "Backlog", "S", null, null);
        final Double most = Double.MAX_VALUE;
        finished("own", "S", most, most, most, most, most, most);

        assertThat(MinutesLeft.of(board()).get("own#1"))
                .as("the median of six of the largest doubles")
                .isEqualTo(Double.MAX_VALUE);
    }

    /** Finished issues of a repository and size, one for each of the minutes. */
    private void finished(final String repository, final String size, final Double... minutes) {
        for (final Double taken : minutes) {
            issue(repository + "#" + (100 + issues.size()), "Finished", size, null, taken);
        }
    }

    private Board board() {
        return new Board(
                new Revision("r1"),
                workflow,
                List.of(
                        new Story(
                                "own#900",
                                "A story",
                                "Backlog",
                                "High",
                                null,
                                issues.stream().map(Issue::id).toList(),
                                "",
                                null,
                                true)),
                List.copyOf(issues),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("own", "other")),
                List.of(),
                false);
    }

    private Issue issue(
            final String id,
            final String state,
            final String size,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final String... blockedBy) {
        final Issue issue =
                new Issue(
                        id,
                        id.substring(0, id.indexOf('#')),
                        "An issue",
                        state,
                        size,
                        List.of(blockedBy),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        estimate,
                        minutes);
        issues.add(issue);
        return issue;
    }
}
