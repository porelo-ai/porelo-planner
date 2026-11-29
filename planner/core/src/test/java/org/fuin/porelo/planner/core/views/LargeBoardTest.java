package org.fuin.porelo.planner.core.views;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Query;
import org.junit.jupiter.api.Test;

/** The typical questions over a board of 2,000 issues and 330 stories stay far from slow. */
class LargeBoardTest {

    private static final List<String> TYPICAL =
            List.of(
                    "SELECT id, title, state, size, story, minutesLeft FROM issues WHERE priority = 'High'"
                            + " AND size IN ('XS', 'S', 'M') AND state NOT IN ('Review', 'Finished')"
                            + " ORDER BY id",
                    "SELECT id, storyState FROM issues WHERE storyState = 'Implementing' AND priority = 'High'",
                    "SELECT issue, blocker, blockerState FROM blockers WHERE open = TRUE ORDER BY issue",
                    "SELECT repository, state, issues, minutes FROM openWork",
                    "SELECT id FROM issues WHERE behindStory = TRUE",
                    "SELECT id, title, state, minutesLeft FROM stories ORDER BY id");

    // Harm: a view that rescans the board for each issue turns a question about a large project
    // into
    // seconds of waiting; the bound is generous, so only such a scan fails it.
    @Test
    void theTypicalQuestionsAnswerWellInsideAFewHundredMilliseconds() {
        final Catalog catalog =
                ModelViews.of(
                        Fakes.large(2000, 330),
                        new WorkRun.Snapshot(
                                1,
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of()),
                        new Caller("me", true),
                        run -> "me",
                        task -> null,
                        List::of);
        for (final String text : TYPICAL) {
            final long start = System.nanoTime();
            final Answer answer = Query.answer(text, catalog);
            final long millis = (System.nanoTime() - start) / 1_000_000;

            assertThat(millis)
                    .as(text + " took " + millis + " ms, " + answer.total() + " rows")
                    .isLessThan(500);
        }
        assertThat(Query.answer("SELECT id FROM issues", catalog).total()).isEqualTo(2000);
        assertThat(Query.answer("SELECT id FROM stories", catalog).total()).isEqualTo(330);
    }

    // Harm: counting a story's duplicate ids by scanning the whole board for each of its issues is
    // quadratic; on twenty thousand issues it takes seconds where one pass takes milliseconds.
    @Test
    void theStoriesViewOfATwentyThousandIssueBoardIsBuiltInOnePass() {
        final Catalog catalog =
                ModelViews.of(
                        Fakes.large(20000, 3300),
                        new WorkRun.Snapshot(
                                1,
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of()),
                        new Caller("me", true),
                        run -> "me",
                        task -> null,
                        List::of);
        final long start = System.nanoTime();
        final Answer answer = Query.answer("SELECT id, minutesLeft FROM stories", catalog);
        final long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(answer.total()).isEqualTo(3300);
        assertThat(millis).as("stories took " + millis + " ms").isLessThan(1500);
    }

    // Harm: counting each (repository, state) pair by a scan of every issue is a product of three
    // sizes; one pass over the issues is a sum.
    @Test
    void theOpenWorkViewOfManyRepositoriesIsBuiltInOnePass() {
        final Catalog catalog =
                ModelViews.of(
                        Fakes.manyRepositories(20000, 2000),
                        new WorkRun.Snapshot(
                                1,
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of(),
                                java.util.Map.of()),
                        new Caller("me", true),
                        run -> "me",
                        task -> null,
                        List::of);
        final long start = System.nanoTime();
        final Answer answer = Query.answer("SELECT repository, issues FROM openWork", catalog);
        final long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(answer.total()).isGreaterThan(500);
        assertThat(millis).as("openWork took " + millis + " ms").isLessThan(400);
    }
}
