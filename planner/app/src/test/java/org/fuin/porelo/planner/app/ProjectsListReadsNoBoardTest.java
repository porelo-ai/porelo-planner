package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.contracts.planner.AnalysisTask;
import org.fuin.porelo.contracts.planner.OpenAnalysis;
import org.fuin.porelo.contracts.planner.ProjectRow;
import org.fuin.porelo.planner.analysis.AnalysisStanding;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.core.porelo.FakePoreloProjects;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What GET /projects reads of an open project: its work record and its outbox, never its board. */
class ProjectsListReadsNoBoardTest {

    private final AtomicInteger boardReads = new AtomicInteger();

    private final Projects projects =
            TestProjects.of(
                    (project, repository, branch) ->
                            new PlanningStore() {
                                @Override
                                public Board board() {
                                    boardReads.incrementAndGet();
                                    throw new UnsupportedOperationException("no board is read");
                                }

                                @Override
                                public Board refresh() {
                                    boardReads.incrementAndGet();
                                    throw new UnsupportedOperationException("no board is read");
                                }

                                @Override
                                public Optional<org.fuin.porelo.planner.store.Revision> held() {
                                    return Optional.empty();
                                }
                            });

    private final ChangesRegistry changes =
            new ChangesRegistry(
                    projects.tracker(),
                    Duration.ofHours(1),
                    Executors.newSingleThreadScheduledExecutor());

    private final PlannedProjects planned =
            new PlannedProjects(projects, changes, Duration.ofMillis(20), Duration.ofSeconds(1));

    private final ProjectRule rule = new ProjectRule(planned);

    private final FakePoreloProjects porelo = new FakePoreloProjects();

    private final ProjectFollow follow =
            new ProjectFollow(porelo, rule, Duration.ofMillis(20), Duration.ofMillis(100));

    private final ProjectsController controller =
            new ProjectsController(
                    rule,
                    planned,
                    new WorkService(projects, changes),
                    projects.tracker()::held,
                    project -> List.of(),
                    null);

    @AfterEach
    void close() {
        follow.close();
        planned.stop();
        changes.close();
        projects.forgetAll();
    }

    @Test
    void anOpenProjectsCountsComeFromItsWorkRecordWithNoBoardRead() throws Exception {
        // Harm: the window's timer asks the list of projects, and each open project's count
        // loads and reads its whole board, so every listed project is read though one is shown.
        porelo.set(
                List.of(
                        new PoreloProject(
                                "alpha", new Host.None(), false, "https://example.org/alpha.git"),
                        new PoreloProject(
                                "beta", new Host.None(), false, "https://example.org/beta.git")));
        follow.start();
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (planned.state("alpha").orElse(null) != PlannedProjects.State.OPEN
                || planned.state("beta").orElse(null) != PlannedProjects.State.OPEN) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the projects did not open within 10 s");
            }
            Thread.sleep(5);
        }

        final List<ProjectRow> rows = List.of(row("alpha"), row("beta"));

        assertThat(rows)
                .as("each open project with both counts")
                .allSatisfy(
                        row -> {
                            assertThat(row.needsYou()).as("asking the person").isZero();
                            assertThat(row.atWork()).as("runs at work").isZero();
                        });
        assertThat(boardReads).as("boards read for the list").hasValue(0);
        assertThat(changes.followedNames()).as("projects polled for the list").isEmpty();
    }

    @Test
    void anOpenProjectsHeldSavesCountBesideItsWorkRecordWithNoBoardRead() throws Exception {
        // Harm: a project whose saves the store refused shows nothing for the person beside its
        // name, so the held saves wait unseen until the person opens that project's board.
        final ProjectsController counting =
                new ProjectsController(
                        rule,
                        planned,
                        new WorkService(projects, changes) {
                            @Override
                            public int itemsAskingPerson(final String project) {
                                // One item of the work record asks the person.
                                return super.itemsAskingPerson(project) + 1;
                            }
                        },
                        project ->
                                project.equals("alpha")
                                        ? held(
                                                refused("5a0c2d1e-3b4f-4a6e-8c7d-9e0f1a2b3c4d"),
                                                refused("6b1d3e2f-4c5a-4b7f-9d8e-0f1a2b3c4d5e"))
                                        : HeldSaves.NONE,
                        project -> List.of(),
                        null);
        porelo.set(
                List.of(
                        new PoreloProject(
                                "alpha", new Host.None(), false, "https://example.org/alpha.git")));
        follow.start();
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (planned.state("alpha").orElse(null) != PlannedProjects.State.OPEN) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the project did not open within 10 s");
            }
            Thread.sleep(5);
        }

        final ProjectRow alpha = row(counting, "alpha");

        assertThat(alpha.needsYou())
                .as("one item of the work record and two held-save lines")
                .isEqualTo(3);
        assertThat(boardReads).as("boards read for the list").hasValue(0);
        assertThat(changes.followedNames()).as("projects polled for the list").isEmpty();
    }

    @Test
    void anOpenProjectsRowNamesItsOpenAnalysesAndNoneWhileTheyAreNotRead() throws Exception {
        // Harm: the menu takes an analysis away that still runs, since the planner has just started
        // and has not read its analyses yet.
        final Open running =
                new Open(
                        "a-1",
                        List.of("ST1"),
                        AnalysisStanding.RUNNING,
                        java.time.Instant.EPOCH,
                        false,
                        List.of(new Task("host", "alpha", "analysis-1")),
                        "draft-1");
        final ProjectsController listing =
                new ProjectsController(
                        rule,
                        planned,
                        new WorkService(projects, changes),
                        projects.tracker()::held,
                        project -> project.equals("alpha") ? List.of(running) : null,
                        null);
        porelo.set(
                List.of(
                        new PoreloProject(
                                "alpha", new Host.None(), false, "https://example.org/alpha.git"),
                        new PoreloProject(
                                "beta", new Host.None(), false, "https://example.org/beta.git")));
        follow.start();
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (planned.state("alpha").orElse(null) != PlannedProjects.State.OPEN
                || planned.state("beta").orElse(null) != PlannedProjects.State.OPEN) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the projects did not open within 10 s");
            }
            Thread.sleep(5);
        }

        assertThat(row(listing, "alpha").analyses())
                .as("the open analysis with its task and its draft")
                .containsExactly(
                        new OpenAnalysis(
                                "a-1",
                                List.of("ST1"),
                                "RUNNING",
                                List.of(new AnalysisTask("host", "alpha", "analysis-1")),
                                "draft-1"));
        assertThat(row(listing, "beta").analyses()).as("not read yet").isNull();
    }

    /** A group the store refused, its one command moving AA1, which no other group folds with. */
    private static CommandOutbox.Group refused(final String id) {
        return new CommandOutbox.Group(
                new CommandOutbox.Source("porelo-store", ""),
                id,
                List.of(
                        new CommandOutbox.Told(
                                id + "/0",
                                "write",
                                "AA1",
                                CommandOutbox.State.REFUSED,
                                new SaveFailure("Changed", "AA1", List.of()),
                                List.of())),
                false,
                false);
    }

    /** Held saves that give the groups and take no call. */
    private static HeldSaves held(final CommandOutbox.Group... groups) {
        return new HeldSaves() {
            @Override
            public List<CommandOutbox.Group> groups() {
                return List.of(groups);
            }

            @Override
            public CommandOutcome resend(final String group) {
                throw new IllegalStateException(group);
            }

            @Override
            public void drop(final String group) {
                throw new IllegalStateException(group);
            }
        };
    }

    private ProjectRow row(final String name) {
        return row(controller, name);
    }

    private static ProjectRow row(final ProjectsController controller, final String name) {
        return java.util.Objects.requireNonNull(
                        controller.getProjects(
                                new org.springframework.web.context.request.ServletWebRequest(
                                        new org.springframework.mock.web.MockHttpServletRequest())))
                .stream()
                .filter(r -> r.name().equals(name))
                .findFirst()
                .orElseThrow();
    }
}
