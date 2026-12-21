package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.app.answers.ProjectRow;
import org.fuin.porelo.planner.core.porelo.FakePoreloProjects;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.Host;
import org.fuin.porelo.planner.core.porelo.PoreloProjects.PoreloProject;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** What the planner plans of Porelo's list with no window, and what GET /projects says of it. */
class ProjectsListTest {

    private final FakePoreloProjects porelo = new FakePoreloProjects();

    private final Projects projects =
            TestProjects.of(
                    (project, repository, branch) -> {
                        throw new org.fuin.porelo.planner.store.StoreException.VaultLocked("x");
                    });

    private final ChangesRegistry changes =
            new ChangesRegistry(
                    projects.tracker(),
                    Duration.ofHours(1),
                    Executors.newSingleThreadScheduledExecutor());

    private final PlannedProjects planned =
            new PlannedProjects(projects, changes, Duration.ofMillis(20), Duration.ofSeconds(1));

    private final ProjectRule rule = new ProjectRule(planned);

    private final ProjectFollow follow =
            new ProjectFollow(porelo, rule, Duration.ofMillis(20), Duration.ofMillis(100));

    private final ProjectsController controller =
            new ProjectsController(
                    rule,
                    planned,
                    new WorkService(projects, changes),
                    projects.tracker()::held,
                    null);

    @AfterEach
    void close() {
        follow.close();
        planned.stop();
        changes.close();
        projects.forgetAll();
    }

    private static PoreloProject project(final String name, final Host host, final boolean here) {
        return new PoreloProject(name, host, here, "https://example.org/" + name + ".git");
    }

    private void until(final java.util.function.BooleanSupplier done) throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("did not come within 10 s");
            }
            Thread.sleep(5);
        }
    }

    private Optional<ProjectRow> row(final String name) {
        return list(controller).stream().filter(r -> r.name().equals(name)).findFirst();
    }

    @Test
    void everyProjectPoreloListsIsAnsweredWithItsStateAndNoOtherFields() throws Exception {
        porelo.set(
                List.of(
                        project("here", new Host.None(), false),
                        project("far", new Host.Named("box"), false),
                        project("later", new Host.Unknown(), false)));
        follow.start();
        until(() -> listed(controller).size() == 3);
        // The list names a project before its first opening ended.
        until(() -> row("here").orElseThrow().state() != ProjectRow.StateEnum.OPENING);

        assertThat(row("here").orElseThrow().state())
                .as("a project planned here, its vault locked in this fixture")
                .isEqualTo(ProjectRow.StateEnum.fromValue("vaultLocked"));
        final ProjectRow far = row("far").orElseThrow();
        assertThat(far.state())
                .as("another host carries it")
                .isEqualTo(ProjectRow.StateEnum.fromValue("elsewhere"));
        assertThat(far.host()).as("that host's name").isEqualTo("box");
        assertThat(far.needsYou()).as("no count elsewhere").isNull();
        final ProjectRow later = row("later").orElseThrow();
        assertThat(later.state())
                .as("the host is not said")
                .isEqualTo(ProjectRow.StateEnum.fromValue("unknown"));
        assertThat(later.host()).as("no host is made up").isNull();
        assertThat(projects.known("far")).as("a project elsewhere is never opened").isFalse();
    }

    @Test
    void aPersonWithNoProjectIsAnsweredAnEmptyListOncePoreloSaidSo() throws Exception {
        porelo.set(List.of());
        follow.start();
        until(() -> answered(controller));

        assertThat(list(controller)).as("Porelo answered and lists none").isEmpty();
    }

    @Test
    void aListFollowedAfterPoreloStoppedAnsweringIsTakenAgain() throws Exception {
        porelo.answering(false);
        follow.start();
        Thread.sleep(100);
        assertThatThrownBy(() -> list(controller))
                .as(
                        "no list is answered while Porelo has never answered, so no one reads it as empty")
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> {
                            assertThat(refusal.name())
                                    .as("its own name")
                                    .isEqualTo("ProjectsNotAnswered");
                            assertThat(refusal.status())
                                    .as("service unavailable")
                                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                            assertThat(new Problems(projects.tracker()).refused(refusal).getBody())
                                    .as("the description gives this refusal no parameters")
                                    .extracting(problem -> problem.getProperties())
                                    .isNull();
                        });

        porelo.set(List.of(project("here", new Host.None(), true)));
        porelo.answering(true);
        until(() -> listed(controller).size() == 1);

        assertThat(porelo.watchers()).as("one watch stands, not one per try").isEqualTo(1);
    }

    @Test
    void aProjectListedWithoutARepositoryIsAnsweredAsNeedingOneAndIsNeverOpened() throws Exception {
        porelo.set(
                List.of(
                        new PoreloProject("default", new Host.None(), true, ""),
                        project("x", new Host.None(), false)));
        follow.start();
        until(() -> listed(controller).size() == 2);
        until(
                () ->
                        row("x").orElseThrow().state()
                                == ProjectRow.StateEnum.fromValue("vaultLocked"));

        final ProjectRow none = row("default").orElseThrow();
        assertThat(none.state().getValue())
                .as("not planned, since it needs a repository")
                .isEqualTo("noRepository");
        assertThat(none.needsYou()).as("no count").isNull();
        assertThat(none.atWork()).as("no runs").isNull();
        assertThat(none.host()).as("no host").isNull();
        assertThat(planned.state("default")).as("not planned, so not tried again").isEmpty();
        assertThat(projects.known("default")).as("never opened").isFalse();
    }

    @Test
    void aProjectAHostTakesOverIsNoLongerPlannedHere() throws Exception {
        porelo.set(List.of(project("here", new Host.None(), true)));
        follow.start();
        until(() -> planned.state("here").isPresent());

        porelo.set(List.of(project("here", new Host.Named("box"), false)));
        until(() -> planned.state("here").isEmpty());

        assertThat(row("here").orElseThrow().state())
                .as("it is now another host's")
                .isEqualTo(ProjectRow.StateEnum.fromValue("elsewhere"));
    }

    @Test
    void aReadThatFailsOrIsLostAfterProjectsAreOpenClosesNothing() throws Exception {
        // Harm: a daemon restart or a bad reply reads as an empty list and closes every project
        // the person is working in.
        porelo.set(List.of(project("here", new Host.None(), true)));
        follow.start();
        until(() -> planned.state("here").isPresent());

        porelo.answering(false);
        until(() -> porelo.watchers() == 0);
        Thread.sleep(200);

        assertThat(planned.state("here")).as("still planned after the loss").isPresent();
        assertThat(list(controller))
                .as("still listed after the loss")
                .extracting(ProjectRow::name)
                .containsExactly("here");

        porelo.answering(true);
        until(() -> porelo.watchers() == 1);
        assertThat(planned.state("here")).as("planned after porelod answers again").isPresent();
    }

    private static boolean answered(final ProjectsController controller) {
        try {
            list(controller);
            return true;
        } catch (final Refusal notYet) {
            return false;
        }
    }

    private static List<ProjectRow> listed(final ProjectsController controller) {
        return answered(controller) ? list(controller) : List.of();
    }

    private static List<ProjectRow> list(final ProjectsController controller) {
        return controller.getProjects(
                new org.springframework.web.context.request.ServletWebRequest(
                        new org.springframework.mock.web.MockHttpServletRequest()));
    }
}
