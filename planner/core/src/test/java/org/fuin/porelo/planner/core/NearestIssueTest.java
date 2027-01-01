package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The finished issue most like one to estimate. Harm: an estimate made on unrelated figures. */
class NearestIssueTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Backlog", "Implementing", "Review", "Finished", "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), "Review");

    private final List<Issue> issues = new ArrayList<>();

    private final Issue wanted =
            issue(
                    "own#50",
                    "Backlog",
                    "M",
                    null,
                    "Retry a lost upload",
                    "The upload is sent anew.");

    @Test
    void theIssueThatSharesMoreWordsIsNamed() {
        issue("own#1", "Finished", "M", 40.0, "Show a picture", "The page draws it.");
        issue("own#2", "Finished", "S", 20.0, "RETRY an upload", "It is sent again.");

        assertThat(nearest()).as("compared in any case, over title and text").isEqualTo("own#2");
    }

    @Test
    void anIssueOfAnotherRepositoryIsNeverNamed() {
        issue("other#1", "Finished", "M", 40.0, "Retry a lost upload", "The upload is sent anew.");

        assertThat(nearest()).as("the only like one lies elsewhere").isNull();
    }

    @Test
    void onlyAFinishedIssueWithFiguresIsNamed() {
        final String title = "Retry a lost upload";
        issue("own#1", "Rejected", "M", 40.0, title, "");
        issue("own#2", "Review", "M", 40.0, title, "");
        issue("own#3", "Finished", "M", null, title, "");
        issue("own#4", "Finished", "M", 0.0, title, "");

        assertThat(nearest()).as("none of them was measured to its end").isNull();
    }

    @Test
    void anIssueWithTokensAloneOrWithoutASizeIsNamedToo() {
        final String title = "Retry a lost upload";
        issue("own#3", "Finished", null, 40.0, title, "");
        assertThat(nearest()).as("without a size").isEqualTo("own#3");

        issues.clear();
        issues.add(issue("own#4", "Finished", "M", null, title, "").withTokens(900.0));
        issues.removeFirst();
        assertThat(nearest()).as("its tokens alone are known").isEqualTo("own#4");
    }

    @Test
    void anIssueThatSharesNoWordIsNotNamed() {
        issue("own#1", "Finished", "M", 40.0, "Show pictures", "");

        assertThat(nearest()).as("nothing in common").isNull();
    }

    @Test
    void aTieGoesToTheSameSizeThenToTheLowerNumber() {
        issue("own#3", "Finished", "S", 40.0, "Retry", "");
        issue("own#10", "Finished", "M", 40.0, "Retry", "");
        issue("own#9", "Finished", "M", 40.0, "Retry", "");

        assertThat(nearest()).as("9 before 10, as numbers").isEqualTo("own#9");
    }

    private @Nullable String nearest() {
        return new NearestIssue(board()).of(wanted).map(Issue::id).orElse(null);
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
                ProjectRepository.named(List.of("own", "other")),
                List.of(),
                false);
    }

    private Issue issue(
            final String id,
            final String state,
            final @Nullable String size,
            final @Nullable Double minutes,
            final String title,
            final String text) {
        final Issue issue =
                new Issue(
                        id,
                        id.substring(0, id.indexOf('#')),
                        title,
                        state,
                        size,
                        List.of(),
                        null,
                        null,
                        text,
                        Worker.AGENT,
                        Risk.ORDINARY,
                        null,
                        minutes);
        issues.add(issue);
        return issue;
    }
}
