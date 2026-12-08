package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskFollow.Followed;
import org.fuin.porelo.planner.core.TaskFollow.Standing;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offered;
import org.junit.jupiter.api.Test;

/**
 * A run followed through Porelo's own records, whose task names its container and carries the
 * task's own name beside it.
 */
class TaskNameRunTest extends WorkRunSupport {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static final String CONTAINER = "porelo-ordered_task";

    private final Map<String, Standing> standing = new HashMap<>();

    private final TaskFollow follow =
            new TaskFollow(
                    key -> true,
                    standing::get,
                    "workstation",
                    Clock.fixed(T0, java.time.ZoneOffset.UTC));

    private static TaskRecord record(
            final String container,
            final String name,
            final String key,
            final TaskRecord.End end,
            final List<NextStep.Landing> landed) {
        final TaskRecord running =
                new TaskRecord(
                        container,
                        name,
                        "example",
                        null,
                        List.of("AA1"),
                        T0,
                        end == null ? null : T0.plusSeconds(60),
                        end,
                        List.of(),
                        key);
        return end == null
                ? running
                : running.withClosing(
                        new TaskRecord.Closing(
                                new Ended("2026-01-01T00:01:00Z", true, "", "Built", 0), landed));
    }

    /** Hands each event Porelo's records show to the run, as the planner's follower does. */
    private void follow(final Fixture f, final TaskRecord... records) {
        final List<Followed> told = new ArrayList<>();
        follow.take(new TaskFollow.Seen(List.of(records)), told::add);
        told.forEach(event -> f.run.report(event.task(), event.report()));
    }

    // Harm: the place the builder's work waits at is kept under the container's name, so the gate
    // push is asked for under a name no task has and its work is never read.
    @Test
    void theGatePushKeptForABuilderNamesTheTaskNotItsContainer() {
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        standing.put(build.offer(), new Standing("OFFERED", false));

        follow(
                f,
                record(
                        CONTAINER,
                        "task",
                        build.offer(),
                        TaskRecord.End.DONE,
                        List.of(landing("feature/landed"))));

        assertThat(f.run.work("ST1").places().get("AA1").task())
                .as("the kept place is of the task's own name")
                .isEqualTo("task");
        assertThat(f.run.work("ST1").offers().getFirst().task())
                .as("the offer is bound to the task's own name")
                .isEqualTo("task");
        assertThat(f.run.work("ST1").offers().getFirst().containerId())
                .as("and its container to the container")
                .isEqualTo(CONTAINER);
    }

    // Harm: Porelo refuses a reader that names a container as the task whose landed work it
    // reads, so no reading of the work ever starts.
    @Test
    void aReaderIsOrderedToReadTheBuildersOwnNameNotItsContainer() {
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        standing.put(build.offer(), new Standing("OFFERED", false));

        follow(
                f,
                record(
                        CONTAINER,
                        "task",
                        build.offer(),
                        TaskRecord.End.DONE,
                        List.of(landing("feature/landed"))));

        final List<List<String>> reads =
                f.run.work("ST1").offers().stream()
                        .map(o -> o.arguments().readLanded())
                        .filter(names -> !names.isEmpty())
                        .toList();
        assertThat(reads)
                .as("the landed work offers one reader, which reads the task by its own name")
                .containsExactly(List.of("task"));
    }

    // Harm: the author reviews its own push when its task is known by a container name the
    // reader's order never names.
    @Test
    void aReaderIsNeverStartedUnderTheTaskWhoseWorkItReadsWhateverItsContainerIsCalled() {
        final Fixture f = new Fixture();
        final var reviewer = reviewerOffered(f);
        standing.put(reviewer.id(), new Standing("OFFERED", false));

        assertThatThrownBy(
                        () -> follow(f, record(CONTAINER, "task", reviewer.id(), null, List.of())))
                .as("the author's own task, found by its name, is refused as its reader")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("a task of its own");
    }
}
