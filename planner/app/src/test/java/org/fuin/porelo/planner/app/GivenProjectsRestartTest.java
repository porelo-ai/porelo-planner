package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * A project given once is served again after the planner restarts, without the window giving it
 * anew, and one removed is not.
 */
class GivenProjectsRestartTest {

    @TempDir Path dir;

    /** One planner over the fixture's environment and the state directory it keeps. */
    private static final class Planner implements AutoCloseable {

        private final Projects projects;

        private final ChangesRegistry changes;

        private final GivenProjects kept;

        private final MockMvc mvc;

        Planner(final FixtureProject project) {
            projects =
                    StoreConfiguration.fromGit(
                            StoreConfiguration.gitProjects(project.environment()));
            changes =
                    new ChangesRegistry(
                            projects,
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor());
            kept =
                    GivenProjects.kept(
                            PrivateFiles.of(project.environment()),
                            project.environment(),
                            "",
                            LimitFactors.DEFAULT);
            kept.keepEachGiven(projects);
            mvc =
                    MockMvcBuilders.standaloneSetup(
                                    new BoardController(projects, changes),
                                    new ProjectsController(projects, changes, kept))
                            .setControllerAdvice(new Problems(projects))
                            .build();
        }

        /** Opens the kept projects as the planner's start does, and waits until they are. */
        void started() throws InterruptedException {
            for (final Thread thread :
                    new GivenProjectsStart(
                                    kept,
                                    projects,
                                    changes,
                                    Duration.ofMillis(50),
                                    Duration.ofSeconds(5))
                            .start()) {
                thread.join(Duration.ofSeconds(30));
            }
        }

        MockHttpServletResponse call(
                final org.springframework.test.web.servlet.RequestBuilder request)
                throws Exception {
            return mvc.perform(request).andReturn().getResponse();
        }

        @Override
        public void close() {
            changes.close();
            projects.forgetAll();
        }
    }

    @Test
    void aProjectGivenOnceIsServedAfterARestartAndOneRemovedIsNot() throws Exception {
        // A planner restarted by the system, with no window open, must serve and poll the board
        // it served before; today every read after a restart is a 404 until the window gives the
        // project again.
        try (FixtureProject project = FixtureProject.serve(dir)) {
            try (Planner first = new Planner(project)) {
                final MockHttpServletResponse given =
                        first.call(
                                put("/projects/alpha")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(project.source()));
                assertThat(given.getStatus())
                        .as("the PUT; the planner answered %s", given.getContentAsString())
                        .isEqualTo(204);
            }
            final Path file =
                    Path.of(project.environment().get("XDG_STATE_HOME"))
                            .resolve("porelo-planner")
                            .resolve(GivenProjects.FILE);
            assertThat(Files.readString(file))
                    .as("the kept file names the project and its repository")
                    .contains("\"name\":\"alpha\"", "porelo-store.git");

            try (Planner second = new Planner(project)) {
                second.started();
                assertThat(second.changes.followedNames())
                        .as("the projects polled after a restart, before any window asks")
                        .containsExactly("alpha");
                final MockHttpServletResponse stories = second.call(get("/projects/alpha/stories"));
                assertThat(stories.getStatus())
                        .as(
                                "the stories after a restart, not given again; %s",
                                stories.getContentAsString())
                        .isEqualTo(200);
                assertThat(stories.getContentAsString())
                        .as("the story read from the project")
                        .contains(FixtureProject.STORY);

                assertThat(second.call(delete("/projects/alpha")).getStatus())
                        .as("the project removed")
                        .isEqualTo(204);
                assertThat(second.call(get("/projects/alpha/stories")).getStatus())
                        .as("the stories of a removed project")
                        .isEqualTo(404);
                final MockHttpServletResponse again = second.call(delete("/projects/alpha"));
                assertThat(again.getStatus()).as("a second removal").isEqualTo(404);
                assertThat(again.getContentAsString()).contains("NoSuchProject");
                assertThat(second.changes.followedNames())
                        .as("the projects polled after the removal")
                        .isEmpty();

                // Given again by a window that then leaves: the removal ended the planner's own
                // following, so nothing polls the project for no one.
                assertThat(
                                second.call(
                                                put("/projects/alpha")
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .content(project.source()))
                                        .getStatus())
                        .as("the project given again")
                        .isEqualTo(204);
                second.changes.subscribe("alpha").close();
                assertThat(second.changes.followedNames())
                        .as("the projects polled once the window left")
                        .isEmpty();
                assertThat(second.call(delete("/projects/alpha")).getStatus())
                        .as("the project removed again")
                        .isEqualTo(204);
            }
            assertThat(Files.readString(file))
                    .as("the kept file after the removal")
                    .doesNotContain("alpha");

            try (Planner third = new Planner(project)) {
                third.started();
                assertThat(third.call(get("/projects/alpha/stories")).getStatus())
                        .as("a removed project after a restart")
                        .isEqualTo(404);
            }
        }
    }
}
