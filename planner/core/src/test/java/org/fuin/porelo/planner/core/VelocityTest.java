package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The velocity read from the minutes the board's finished issues hold. */
class VelocityTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Implementing", "Review", "Finished", "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), "Review");

    private final List<Issue> issues = new ArrayList<>();

    // Harm: an estimate is made on figures of work that is not done, was given up, took no time or
    // was done elsewhere.
    @Test
    void onlyAFinishedIssueOfTheRepositoryAndSizeWithMinutesGivesASample() {
        issue("EX1", "own", "M", "Review", 10.0);
        issue("EX2", "own", "M", "Rejected", 10.0);
        issue("EX3", "other", "M", "Finished", 20.0);
        issue("EX4", "own", "S", "Finished", 30.0);
        issue("EX5", "own", "M", "Finished", 0.0);
        issue("EX6", "own", "M", "Finished", null);
        issue("EX7", "own", null, "Finished", 10.0);

        assertThat(Velocity.samples(board()))
                .as("the two finished issues with a size and minutes, each under its repository")
                .isEqualTo(
                        Map.of(
                                "other", Map.of("M", List.of(20.0)),
                                "own", Map.of("S", List.of(30.0))));
    }

    // Harm: the median and the 80th percentile are read by place from samples in the board's order,
    // so they name the minutes of an arbitrary issue.
    @Test
    void theSamplesOfASizeStandInAscendingOrderWhateverTheBoardsOrder() {
        issue("EX1", "own", "M", "Finished", 120.0);
        issue("EX2", "own", "M", "Finished", 60.0);
        issue("EX3", "own", "M", "Finished", 90.0);

        assertThat(Velocity.samples(board()).get("own").get("M"))
                .as("sorted minutes")
                .containsExactly(60.0, 90.0, 120.0);
    }

    // Harm: an issue whose tokens nobody could read counts as one that cost nothing, and an agent
    // estimates too few.
    @Test
    void theTokensOfFinishedIssuesAreSampledAndAnUnknownOneIsNoSample() {
        issue("EX1", "own", "M", "Finished", 10.0);
        issue("EX2", "own", "M", "Finished", null);
        issue("EX3", "own", "M", "Rejected", 10.0);
        issue("EX4", "own", "M", "Finished", 10.0);
        issues.set(0, issues.get(0).withTokens(5000.0));
        issues.set(1, issues.get(1).withTokens(3000.0));
        issues.set(2, issues.get(2).withTokens(1.0));

        assertThat(Velocity.tokens(board()))
                .as("the two finished issues with known tokens, with or without minutes")
                .isEqualTo(Map.of("own", Map.of("M", List.of(3000.0, 5000.0))));
    }

    private void issue(
            final String id,
            final String repository,
            final @Nullable String size,
            final String state,
            final @Nullable Double minutes) {
        issues.add(
                new Issue(
                        id,
                        repository,
                        id,
                        state,
                        size,
                        List.of(),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        null,
                        minutes));
    }

    private Board board() {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                List.of(),
                issues,
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("own", "other")));
    }

    // A p80 from the wrong rank would promise a size sooner than most issues of it were done.
    @Test
    void theEightiethPercentileIsTheNearestRankAndTheMedianIsUnchanged() {
        assertThat(Velocity.p80(List.of(5.0))).isEqualTo(5.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0))).isEqualTo(4.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0, 5.0))).isEqualTo(4.0);
        assertThat(Velocity.p80(List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0)))
                .isEqualTo(8.0);
        assertThat(Velocity.median(List.of(1.0, 2.0, 3.0, 4.0))).isEqualTo(2.5);
    }

    // A repository's few samples must not stand for its size: two issues promise nothing, so the
    // project's figures answer, named as the project's.
    @Test
    void aRepositoryWithTwoSamplesTakesTheProjectsFiguresOfItsSize() {
        // The repository with the larger minutes comes first, so the pooled list must be sorted.
        final Map<String, Map<String, List<Double>>> samples = new java.util.LinkedHashMap<>();
        samples.put("own", Map.of("S", List.of(50.0, 60.0)));
        samples.put("other", Map.of("S", List.of(10.0, 20.0, 30.0, 40.0)));

        final Velocity.Figures figures = Velocity.figures(samples, "own", "S");

        assertThat(figures.source())
                .as("where the figures come from")
                .isEqualTo(Velocity.Source.PROJECT);
        assertThat(figures.own()).as("the repository's own samples").isEqualTo(2);
        assertThat(figures.project()).as("the project's samples").isEqualTo(6);
        assertThat(figures.median()).as("the project's median").isEqualTo(35.0);
        assertThat(figures.p80()).as("the project's 80th percentile").isEqualTo(50.0);
        assertThat(Velocity.figures(samples, "third", "S"))
                .as("a repository with none of the size")
                .isEqualTo(new Velocity.Figures(Velocity.Source.PROJECT, 0, 6, 35.0, 50.0));
        assertThat(Velocity.figures(Map.of(), "own", "S"))
                .as("nothing measured")
                .isEqualTo(new Velocity.Figures(Velocity.Source.NONE, 0, 0, null, null));
    }

    // Five samples are enough for a repository's own figures, which then stand for it.
    @Test
    void aRepositoryWithFiveSamplesKeepsItsOwnFigures() {
        final var samples =
                Map.of(
                        "own", Map.of("S", List.of(1.0, 2.0, 3.0, 4.0, 5.0)),
                        "other", Map.of("S", List.of(100.0)));

        final Velocity.Figures figures = Velocity.figures(samples, "own", "S");

        assertThat(figures.source()).isEqualTo(Velocity.Source.REPOSITORY);
        assertThat(figures.median()).isEqualTo(3.0);
        assertThat(figures.p80()).isEqualTo(4.0);
        assertThat(figures.project()).isEqualTo(6);
    }

    // Fewer than five in the whole project answer no figure at all rather than a guess.
    @Test
    void aSizeWithFourSamplesInTheProjectHasNoFigures() {
        final var samples =
                Map.of(
                        "own",
                        Map.of("S", List.of(1.0, 2.0)),
                        "other",
                        Map.of("S", List.of(3.0, 4.0)));

        final Velocity.Figures own = Velocity.figures(samples, "own", "S");
        final Velocity.Figures project = Velocity.figures(samples, null, "S");

        assertThat(own.source()).isEqualTo(Velocity.Source.NONE);
        assertThat(own.median()).as("no median").isNull();
        assertThat(own.p80()).as("no p80").isNull();
        assertThat(own.own()).isEqualTo(2);
        assertThat(project.source()).as("the project's own row").isEqualTo(Velocity.Source.NONE);
        assertThat(project.project()).isEqualTo(4);
    }

    // The project's own figures pool every repository's samples of the size.
    @Test
    void theProjectsFiguresPoolEveryRepository() {
        final var samples =
                Map.of(
                        "own", Map.of("S", List.of(10.0, 20.0, 30.0)),
                        "other", Map.of("S", List.of(40.0, 50.0), "M", List.of(99.0)));

        final Velocity.Figures project = Velocity.figures(samples, null, "S");

        assertThat(project.source()).isEqualTo(Velocity.Source.PROJECT);
        assertThat(project.median()).isEqualTo(30.0);
        assertThat(project.own()).as("no repository of its own").isEqualTo(5);
    }
}
