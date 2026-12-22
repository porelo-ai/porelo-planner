package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.fuin.porelo.contracts.daemon.projects.Operation;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import tools.jackson.databind.json.JsonMapper;

/**
 * A porelod that lists one project this machine hosts, as the planner plans it, on a computer with
 * the Matrix homeserver.
 */
final class ProjectsStandIn implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpStandIn server;

    private final CountDownLatch end = new CountDownLatch(1);

    private ProjectsStandIn(final HttpStandIn server) {
        this.server = server;
    }

    /**
     * Serves porelod's project list under the runtime directory.
     *
     * @param runtime the planner's runtime directory
     * @param name the project's name
     * @param source the JSON naming the project's own repository
     * @return the stand-in, serving
     * @throws IOException when the socket cannot be made
     */
    static ProjectsStandIn serve(final Path runtime, final String name, final String source)
            throws IOException {
        final Path directory = runtime.resolve("porelo");
        if (!Files.exists(directory)) {
            Files.createDirectory(
                    directory,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rwx------")));
        }
        final HttpStandIn server = HttpStandIn.at(directory.resolve("porelod.sock"));
        final ProjectsStandIn standIn = new ProjectsStandIn(server);
        standIn.register(server, name, source);
        return standIn;
    }

    /**
     * Adds the project list to a porelod stand-in of a test's own.
     *
     * @param server the stand-in
     * @param name the project's name
     * @param source the JSON naming the project's own repository
     * @return the handle that ends the followed list
     */
    static ProjectsStandIn on(final HttpStandIn server, final String name, final String source) {
        final ProjectsStandIn standIn = new ProjectsStandIn(server);
        standIn.register(server, name, source);
        return standIn;
    }

    private void register(final HttpStandIn on, final String name, final String source) {
        final Map<String, Object> reply =
                Map.of(
                        "projects",
                        List.of(
                                Map.of(
                                        "name",
                                        name,
                                        "host",
                                        "",
                                        "hostedHere",
                                        true,
                                        "repositories",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        name,
                                                        "own",
                                                        true,
                                                        "upstream",
                                                        JSON.readTree(source)
                                                                .path("repository")
                                                                .asString())))));
        on.on(
                org.fuin.porelo.contracts.daemon.taskcontrol.Operation.PROJECTS,
                (asked, answering) ->
                        answering.document(
                                ScriptedPorelo.whole(
                                        org.fuin.porelo.contracts.daemon.taskcontrol.Operation
                                                .PROJECTS,
                                        reply)));
        on.on(
                org.fuin.porelo.contracts.daemon.machine.Operation.INSTALLATION,
                (asked, answering) ->
                        answering.document(
                                ScriptedPorelo.whole(
                                        org.fuin.porelo.contracts.daemon.machine.Operation
                                                .INSTALLATION,
                                        Map.of(
                                                "kind",
                                                "local",
                                                "features",
                                                List.of(
                                                        Map.of(
                                                                "name",
                                                                "matrix",
                                                                "state",
                                                                "installed"))))));
        on.on(
                Operation.WATCH_PROJECTS,
                (asked, answering) -> {
                    final Map<String, Object> listed =
                            ScriptedPorelo.whole(Operation.WATCH_PROJECTS, reply);
                    answering.more(listed);
                    try {
                        if (!end.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("end was not counted down within 30 s");
                        }
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    answering.last(listed);
                });
    }

    @Override
    public void close() throws IOException {
        end.countDown();
        server.close();
    }
}
