package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.contracts.planner.MovesQueued;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.git.DefaultFile;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The reading states the guard of a task's moves judges by, as the planner reads them from a
 * project's own rules file through its work rules.
 */
class ReadingRulesFileTest {

    private static final Caller TASK = new Caller("task:alpha:coord");

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(
                            List.of(
                                    "Backlog",
                                    "Implementing",
                                    "Reading",
                                    "Review",
                                    "Reworking",
                                    "Done"),
                            List.of(),
                            List.of("Done")),
                    List.of(),
                    List.of(
                            new Issue(
                                    "AB1", "alpha", "AB1", "Reading", null, List.of(), null, null,
                                    "")),
                    ProjectRepository.named(List.of("alpha")));

    /** The carried rules with their code reading taken by a role that does not read. */
    private static final String NO_READING =
            FileRules.CARRIED.replace("role: reader", "role: author");

    private final AtomicReference<DefaultFile> file =
            new AtomicReference<>(file(FileRules.CARRIED));

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return BOARD;
                }

                @Override
                public Board refresh() {
                    return BOARD;
                }

                @Override
                public Tracker tracker() {
                    return Tracker.adapter("github", "GitHub");
                }
            };

    private final Projects projects =
            new Projects(
                    new TrackerProjects(
                            (project, repository, branch) ->
                                    new TrackerProjects.Opened(store, file::get),
                            ProjectFiles.inMemory(),
                            new RunnerQueues(),
                            TrackerTells.atOnce()),
                    StoreConfiguration::rules,
                    new WorkRecord(Map.of(), true),
                    PlanVelocities.NONE,
                    Installation.READY,
                    UUID.randomUUID().toString(),
                    FeatureHolder.none(),
                    null,
                    Projects.WAIT);

    @AfterEach
    void close() {
        projects.forgetAll();
    }

    private static DefaultFile file(final String text) {
        return new DefaultFile(List.of("alpha"), text, null, true);
    }

    private void open() {
        projects.put("alpha", "git@example.org:a/alpha.git", null);
        projects.work("alpha");
    }

    /** A read of the board, with which the rules file is read again. */
    private void read() {
        projects.boardRead("alpha", BOARD);
    }

    private @Nullable Refusal taskMovesOutOfReading() {
        return PersonOnly.of(
                TASK, BOARD, projects.tracker().readingStates("alpha"), "AB1", "Review", List.of());
    }

    @Test
    void aChangeOfTheProjectsRulesFileChangesTheStatesTheGuardJudgesBy() {
        // Harm: the guard judges by rules the project no longer has, so a reading the person
        // added is passed, or one taken away still holds the work.
        open();
        assertThat(projects.tracker().readingStates("alpha"))
                .as("the carried rules read in Reading")
                .containsExactly("Reading");
        assertThat(taskMovesOutOfReading()).as("refused while Reading reads").isNotNull();

        file.set(file(NO_READING));
        assertThat(projects.tracker().readingStates("alpha"))
                .as("not known for a file not read yet")
                .isNull();
        assertThat(taskMovesOutOfReading()).as("refused while not known").isNotNull();

        read();
        assertThat(projects.tracker().readingStates("alpha"))
                .as("no rule reads any more")
                .isEmpty();
        assertThat(taskMovesOutOfReading()).as("the move goes on").isNull();
    }

    @Test
    void aRulesFileThatCannotBeReadAnyMoreKeepsTheStatesLastRead() {
        // Harm: a broken rules file empties the reading states, so a task passes its reading.
        open();

        file.set(file("work: [ unclosed"));
        read();

        assertThat(projects.tracker().readingStates("alpha"))
                .as("the states of the last good file")
                .containsExactly("Reading");
        assertThat(taskMovesOutOfReading()).as("refused").isNotNull();
    }

    @Test
    void aFaultInTheReadingRuleLeavesTheStatesUnknown() {
        // Harm: a reading rule dropped for a fault no longer counts, so a task passes it.
        file.set(file(FileRules.CARRIED.replace("role: reader", "role: nobody")));
        open();
        read();

        assertThat(projects.tracker().readingStates("alpha"))
                .as("no good file was read, so they are not known")
                .isNull();
        assertThat(taskMovesOutOfReading()).as("refused, failing closed").isNotNull();
    }

    @Test
    void aTasksMoveIsRefusedByTheServiceWhileTheStatesAreNotKnown() {
        // Harm: a task moves its work on while the planner cannot tell whether it stands in a
        // reading, as while the vault is locked and the rules file could not be checked.
        file.set(new DefaultFile(List.of("alpha"), FileRules.CARRIED, null, false));
        open();
        read();
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        try {
            final MovesQueued saved =
                    BoardService.of(
                                    projects.tracker(),
                                    changes,
                                    CommandQueues.DIRECT,
                                    Problems.ITEMS,
                                    CallBudget.DEFAULT)
                            .moveIssues(
                                    "alpha",
                                    List.of(new MoveIssues.Ask("AB1", "Review", null)),
                                    TASK);

            assertThat(projects.tracker().readingStates("alpha"))
                    .as("not known from an unchecked file")
                    .isNull();
            assertThat(saved.save()).as("nothing queued").isNull();
            assertThat(saved.items())
                    .as("the one move")
                    .singleElement()
                    .satisfies(
                            result ->
                                    assertThat(result.refusal().title())
                                            .as("refused")
                                            .isEqualTo("PersonOnly"));
        } finally {
            changes.close();
        }
    }
}
