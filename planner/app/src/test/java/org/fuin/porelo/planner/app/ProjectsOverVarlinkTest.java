package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.app.answers.ProjectRow;
import org.fuin.porelo.planner.app.porelo.ProjectsOverCalls;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.Allowed;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Porelo's list as porelod serves it over its socket, taken through to GET /projects. */
class ProjectsOverVarlinkTest {

    private final List<String> opened = new CopyOnWriteArrayList<>();

    private Path runtime;

    private VarlinkServer server;

    private ProjectFollow follow;

    private PlannedProjects planned;

    private ChangesRegistry changes;

    private Projects projects;

    @BeforeEach
    void serveThreeProjects() throws IOException {
        runtime = RuntimeDirectories.create();
        final Path directory =
                Files.createDirectory(
                        runtime.resolve("porelo"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        server = new VarlinkServer(directory.resolve("porelod.sock"), TasksContract.INTERFACE);
        final Map<String, Object> reply =
                Map.of(
                        "projects",
                        List.of(
                                row("here", "", true),
                                row("free", "", false),
                                row("far", "box", false)));
        server.method(
                "Projects", Allowed.OWNER, (caller, parameters, replies) -> replies.last(reply));
        server.method(
                "WatchProjects",
                Allowed.OWNER,
                (caller, parameters, replies) -> {
                    replies.more(reply);
                    try {
                        Thread.sleep(Duration.ofSeconds(30));
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    replies.last(reply);
                });
        Thread.ofPlatform().daemon().start(server);
    }

    @AfterEach
    void close() throws IOException {
        if (follow != null) {
            follow.close();
            planned.stop();
            changes.close();
            projects.forgetAll();
        }
        server.close();
        RuntimeDirectories.delete(runtime);
    }

    private static Map<String, Object> row(
            final String name, final String host, final boolean hostedHere) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("host", host);
        row.put("hostedHere", hostedHere);
        row.put(
                "repositories",
                List.of(Map.of("name", name, "own", true, "upstream", "https://x/" + name)));
        return row;
    }

    private static void until(final BooleanSupplier done) throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("did not come within 10 s");
            }
            Thread.sleep(5);
        }
    }

    @Test
    void twoProjectsThisMachinePlansAreOpenedAndTheOneAnotherHostCarriesIsAnsweredElsewhere()
            throws Exception {
        // Harm: a project another host carries is opened here with the person's token, or one this
        // machine plans is never opened because the list did not arrive through the socket.
        projects =
                TestProjects.of(
                        (project, repository, branch) -> {
                            opened.add(project);
                            throw new StoreException.VaultLocked("x");
                        });
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        planned =
                new PlannedProjects(
                        projects, changes, Duration.ofMillis(20), Duration.ofSeconds(1));
        final ProjectRule rule = new ProjectRule(planned);
        final ProjectsController controller =
                new ProjectsController(
                        rule,
                        planned,
                        new WorkService(projects, changes),
                        projects.tracker()::held,
                        null);
        final PoreloConnection connection =
                new PoreloConnection(runtime, PrivateFiles.ofSystem(), LimitFactors.DEFAULT);
        follow =
                new ProjectFollow(
                        new ProjectsOverCalls(connection),
                        rule,
                        Duration.ofMillis(20),
                        Duration.ofMillis(100));
        follow.start();

        until(() -> listed(controller).size() == 3 && opened.size() >= 2);

        final List<String> states = new ArrayList<>();
        list(controller).forEach(r -> states.add(r.name() + " " + r.state().getValue()));
        assertThat(states)
                .as("the three in Porelo's order, two planned here, one elsewhere")
                .containsExactly("here vaultLocked", "free vaultLocked", "far elsewhere");
        assertThat(opened).as("the opens asked for").doesNotContain("far");
        final ProjectRow far = list(controller).get(2);
        assertThat(far.host()).as("the host Porelo names").isEqualTo("box");
    }

    private static List<ProjectRow> listed(final ProjectsController controller) {
        try {
            return list(controller);
        } catch (final Refusal notYet) {
            return List.of();
        }
    }

    private static List<ProjectRow> list(final ProjectsController controller) {
        return controller.getProjects(
                new org.springframework.web.context.request.ServletWebRequest(
                        new org.springframework.mock.web.MockHttpServletRequest()));
    }
}
