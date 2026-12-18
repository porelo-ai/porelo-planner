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
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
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
        final Map<String, WorkRule> rules = new java.util.LinkedHashMap<>();
        rules.put("In analysis", rule(List.of("Idea", "Accepted"), "Analyzed", null, null));
        rules.put("Under estimation", rule(List.of("Analyzed"), "Estimated", null, null));
        rules.put("Implementing", rule(List.of("Backlog", "Rework"), "Review", "Reading", null));
        rules.put(
                "Reading",
                rule(List.of("Implementing", "Reworking", "Review"), "Review", null, "Reworking"));
        rules.put("Reworking", rule(List.of("Reading"), "Review", "Reading", null));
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
                        new Work(rules, List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("own", "other")),
                        List.of(),
                        null);

        assertThat(MinutesLeft.of(board))
                .as("the analyzed and the estimated issue are left to build")
                .containsOnlyKeys("own#1", "own#2");
    }

    // Minutes from the wrong source would promise a story sooner or later than its record says.
    @Test
    void minutesComeFromTheEstimateThenTheRepositoryMedianThenTheMedianOfEveryRepository() {
        issue("own#1", "Backlog", "S", 20.0, null);
        issue("own#2", "Backlog", "S", null, null);
        issue("other#3", "Backlog", "M", null, null);
        issue("own#4", "Backlog", "L", null, null);
        issue("own#10", "Finished", "S", null, 10.0);
        issue("own#11", "Finished", "S", null, 30.0);
        issue("other#12", "Finished", "S", null, 100.0);
        issue("own#13", "Finished", "M", null, 40.0);
        issue("own#14", "Rejected", "M", null, 400.0);

        final Map<String, Double> minutes = MinutesLeft.of(board());

        assertThat(minutes)
                .as("own#1 its estimate; own#2 the S median of own; other#3 the M median of all")
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("own#1", 20.0, "own#2", 20.0, "other#3", 40.0));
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
        issue("own#10", "Finished", "S", null, Double.MAX_VALUE);
        issue("own#11", "Finished", "S", null, Double.MAX_VALUE);

        assertThat(MinutesLeft.of(board()).get("own#1"))
                .as("the median of two of the largest doubles")
                .isEqualTo(Double.MAX_VALUE);
    }

    private Board board() {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                List.of(
                        new Story(
                                "own#100",
                                "A story",
                                "Backlog",
                                "High",
                                null,
                                issues.stream().map(Issue::id).toList(),
                                "",
                                null,
                                true)),
                List.copyOf(issues),
                new Work(Map.of("Implementing", rule()), List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("own", "other")),
                List.of(),
                null);
    }

    private static WorkRule rule(
            final List<String> from,
            final String done,
            final @Nullable String then,
            final @Nullable String blocked) {
        return new WorkRule(
                from,
                done,
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("UNATTENDED"),
                "Work on {story}",
                Map.of("codex", "gpt"),
                Roles.forRule(blocked, null));
    }

    private static WorkRule rule() {
        return new WorkRule(
                List.of("Backlog"),
                "Review",
                null,
                null,
                WorkRule.Per.STORY,
                List.of("UNATTENDED"),
                "Build {story}",
                Map.of("codex", "gpt"),
                Roles.forRule(null, null));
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
