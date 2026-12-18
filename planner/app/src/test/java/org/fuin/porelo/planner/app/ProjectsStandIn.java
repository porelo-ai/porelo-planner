package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.fuin.porelo.wire.varlink.Allowed;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkServer;
import tools.jackson.databind.json.JsonMapper;

/**
 * A porelod that lists one project this machine hosts, as the planner plans it, on a computer with
 * the Matrix homeserver.
 */
final class ProjectsStandIn implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final VarlinkServer server;

    private final CountDownLatch end = new CountDownLatch(1);

    private ProjectsStandIn(final VarlinkServer server) {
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
        final VarlinkServer server =
                new VarlinkServer(directory.resolve("porelod.sock"), TasksContract.INTERFACE);
        final ProjectsStandIn standIn = new ProjectsStandIn(server);
        standIn.register(server, name, source);
        Thread.ofPlatform().daemon().start(server);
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
    static ProjectsStandIn on(final VarlinkServer server, final String name, final String source) {
        final ProjectsStandIn standIn = new ProjectsStandIn(server);
        standIn.register(server, name, source);
        return standIn;
    }

    private void register(final VarlinkServer on, final String name, final String source) {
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
        on.method("Projects", Allowed.OWNER, (caller, parameters, replies) -> replies.last(reply));
        on.method(
                "Installation",
                Allowed.OWNER,
                (caller, parameters, replies) ->
                        replies.last(
                                Map.of(
                                        "kind",
                                        "local",
                                        "features",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "matrix",
                                                        "state",
                                                        "installed",
                                                        "before",
                                                        false,
                                                        "missing",
                                                        List.of(),
                                                        "holders",
                                                        List.of())))));
        on.method(
                "WatchProjects",
                Allowed.OWNER,
                (caller, parameters, replies) -> {
                    replies.more(reply);
                    try {
                        if (!end.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("end was not counted down within 30 s");
                        }
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    replies.last(reply);
                });
    }

    @Override
    public void close() throws IOException {
        end.countDown();
        server.close();
    }
}
