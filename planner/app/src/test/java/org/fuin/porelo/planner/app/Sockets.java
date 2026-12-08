package org.fuin.porelo.planner.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.client.PlannerClient;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.jspecify.annotations.Nullable;

/** Calls a planner of a test over its sockets, as a program of the account does. */
final class Sockets {

    private static final Duration DEADLINE = Duration.ofSeconds(30);

    private Sockets() {}

    /**
     * The sockets of the planner a test started in a runtime directory, waiting a moment for them
     * to be bound.
     */
    static PlannerSockets of(final Path runtime) throws Exception {
        final long own = ((Number) Files.getAttribute(runtime, "unix:uid")).longValue();
        PlannerSockets.Unreachable last = null;
        for (int tries = 0; tries < 300; tries++) {
            try {
                return PlannerSockets.find(runtime, own);
            } catch (final PlannerSockets.Unreachable missing) {
                last = missing;
                Thread.sleep(20);
            }
        }
        throw new IllegalStateException("the planner's sockets are not there", last);
    }

    /** A call over the person's socket. */
    static PlannerClient.Answer person(
            final Path runtime,
            final String method,
            final String target,
            final @Nullable String contentType,
            final @Nullable String body,
            final PlannerClient.Header... headers)
            throws Exception {
        return call(of(runtime).planner(), method, target, contentType, body, headers);
    }

    /** A call over the tasks' socket. */
    static PlannerClient.Answer tasks(
            final Path runtime,
            final String method,
            final String target,
            final @Nullable String contentType,
            final @Nullable String body,
            final PlannerClient.Header... headers)
            throws Exception {
        return call(of(runtime).tasks(), method, target, contentType, body, headers);
    }

    static PlannerClient.Answer call(
            final Path socket,
            final String method,
            final String target,
            final @Nullable String contentType,
            final @Nullable String body,
            final PlannerClient.Header... headers)
            throws Exception {
        return new PlannerClient(socket, DEADLINE)
                .call(
                        new PlannerClient.Call(
                                method,
                                target,
                                new ArrayList<>(List.of(headers)),
                                contentType,
                                body == null
                                        ? new byte[0]
                                        : body.getBytes(StandardCharsets.UTF_8)));
    }

    static String text(final PlannerClient.Answer answer) {
        return new String(answer.body(), StandardCharsets.UTF_8);
    }
}
