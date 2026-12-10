package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.Allowed;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.fuin.porelo.wire.varlink.VarlinkServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The calls to porelod over its socket, against a Varlink server of the wire's own. */
class PoreloConnectionTest {

    private static final Duration LIMIT = Duration.ofSeconds(5);

    private Path runtime;

    @BeforeEach
    void runtimeDirectory() throws IOException {
        runtime = RuntimeDirectories.create();
    }

    @AfterEach
    void delete() throws IOException {
        RuntimeDirectories.delete(runtime);
    }

    private VarlinkServer serving() throws IOException {
        final Path directory =
                Files.createDirectory(
                        runtime.resolve("porelo"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        return new VarlinkServer(directory.resolve("porelod.sock"), TasksContract.INTERFACE);
    }

    private static void start(final VarlinkServer server) {
        Thread.ofPlatform().daemon().start(server);
    }

    private PoreloConnection connection() {
        return new PoreloConnection(runtime, PrivateFiles.ofSystem(), LimitFactors.DEFAULT);
    }

    @Test
    void aCallIsAnsweredOverTheDaemonsSocket() throws IOException {
        try (VarlinkServer server = serving()) {
            server.method(
                    "Limits",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> replies.last(Map.of("line", "services=2.0")));
            start(server);

            assertThat(connection().call("Limits", Map.of(), LIMIT))
                    .as("what the daemon answered")
                    .containsEntry("line", "services=2.0");
        }
    }

    @Test
    void noSocketIsUnansweredAndNothingIsMade() {
        // Harm: a daemon that does not run read as one that holds no task; or its directory made
        // by the planner, which the daemon then finds in its way.
        assertThatThrownBy(() -> connection().call("Limits", Map.of(), LIMIT))
                .as("what a missing daemon is")
                .isInstanceOf(TaskRecords.Unanswered.class)
                .hasMessageContaining("Limits");
        assertThat(runtime.resolve("porelo")).as("the daemon's own directory").doesNotExist();
    }

    @Test
    void aDirectoryOthersMayOpenIsNotTalkedTo() throws IOException {
        // Harm: another account's listener answering in the daemon's place.
        try (VarlinkServer server = serving()) {
            server.method(
                    "Limits",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> replies.last(Map.of("line", "")));
            start(server);
            Files.setPosixFilePermissions(
                    runtime.resolve("porelo"), PosixFilePermissions.fromString("rwxrwxrwx"));

            assertThatThrownBy(() -> connection().call("Limits", Map.of(), LIMIT))
                    .as("a directory others may change")
                    .isInstanceOf(TaskRecords.Unanswered.class);
        }
    }

    @Test
    void eachReadIsMadeOverTheSocketAndGoesOnOnceTheDaemonIsBack() throws Exception {
        // Harm: a reader that works over a fake and not over the wire, natively above all; or a
        // daemon that was away read as a project without tasks.
        final PoreloConnection calls = connection();
        final PoreloTaskRecords records = new PoreloTaskRecords(calls, LimitFactors.DEFAULT);
        assertThatThrownBy(() -> records.since("one", Instant.EPOCH))
                .as("before the daemon runs")
                .isInstanceOf(TaskRecords.Unanswered.class);
        final String at = "2026-11-25T08:00:00Z";
        try (VarlinkServer server = serving()) {
            server.method(
                    "Records",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> replies.last(Map.of("records", List.of())));
            server.method(
                    "Reports",
                    Allowed.OWNER,
                    (caller, parameters, replies) ->
                            replies.last(
                                    Map.of(
                                            "reports",
                                            List.of(
                                                    Map.of(
                                                            "seq", 4, "kind", "idea", "text", "t",
                                                            "at", at)),
                                            "last",
                                            4,
                                            "more",
                                            false)));
            server.method(
                    "ReviewOpen",
                    Allowed.OWNER,
                    (caller, parameters, replies) ->
                            replies.last(
                                    Map.of(
                                            "head",
                                            "a".repeat(40),
                                            "decision",
                                            "OPEN",
                                            "decisionSince",
                                            at,
                                            "points",
                                            List.of(),
                                            "findings",
                                            0,
                                            "held",
                                            0,
                                            "complete",
                                            true,
                                            "version",
                                            "c".repeat(64))));
            server.method(
                    "VerifySignature",
                    Allowed.OWNER,
                    (caller, parameters, replies) ->
                            replies.last(
                                    Map.of(
                                            "principal",
                                            "task:one:a",
                                            "project",
                                            "one",
                                            "task",
                                            "a")));
            start(server);

            assertThat(records.since("one", Instant.EPOCH)).as("the records").isEmpty();
            assertThat(new PoreloTaskReports(calls).after("a", 3).last())
                    .as("the reports")
                    .isEqualTo(4);
            assertThat(
                            new PoreloReviewOpen(calls)
                                    .open("one", RunPlace.gate(null, "a"), null)
                                    .complete())
                    .as("the review")
                    .isTrue();
            assertThat(new PoreloTaskVerifier(calls).verify("one", new byte[] {1}, new byte[] {2}))
                    .as("the signature")
                    .isEqualTo(new TaskVerifier.Certified(new TaskPrincipal("one", "a")));
        }
        assertThatThrownBy(() -> records.since("one", Instant.EPOCH))
                .as("once the daemon is gone")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }

    @Test
    void aSocketThatIsALinkIsNotTalkedTo() throws IOException {
        // Harm: a link that leads to a listener outside the checked directory.
        try (VarlinkServer server = serving()) {
            server.method(
                    "Limits",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> replies.last(Map.of("line", "")));
            start(server);
            final Path socket = runtime.resolve("porelo/porelod.sock");
            Files.move(socket, runtime.resolve("porelo/other.sock"));
            Files.createSymbolicLink(socket, runtime.resolve("porelo/other.sock"));

            assertThatThrownBy(() -> connection().call("Limits", Map.of(), LIMIT))
                    .as("a linked socket")
                    .isInstanceOf(TaskRecords.Unanswered.class);
        }
    }

    @Test
    void aRefusalCarriesItsShortNameAndAnotherInterfacesErrorItsWholeOne() throws IOException {
        // Harm: a refusal the planner acts on read as a daemon that does not answer.
        try (VarlinkServer server = serving()) {
            server.method(
                    "ReviewOpen",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> {
                        throw new VarlinkException(
                                TasksContract.INTERFACE + ".NoPullRequest", Map.of());
                    });
            server.method(
                    "Records",
                    Allowed.OWNER,
                    (caller, parameters, replies) -> {
                        throw new VarlinkException(
                                "org.varlink.service.InvalidParameter",
                                Map.of("parameter", "since"));
                    });
            start(server);

            assertThatThrownBy(() -> connection().call("ReviewOpen", Map.of(), LIMIT))
                    .as("Porelo's own error")
                    .isInstanceOfSatisfying(
                            PoreloCalls.Refusal.class,
                            ex -> assertThat(ex.error()).as("its name").isEqualTo("NoPullRequest"));
            assertThatThrownBy(() -> connection().call("Records", Map.of(), LIMIT))
                    .as("an error of the protocol")
                    .isInstanceOfSatisfying(
                            PoreloCalls.Refusal.class,
                            ex ->
                                    assertThat(ex.error())
                                            .as("its name")
                                            .isEqualTo("org.varlink.service.InvalidParameter"));
        }
    }

    @Test
    void aStreamGivesEachReplyAndABrokenOneIsUnanswered() throws IOException {
        // Harm: a daemon that went away in the middle read as the end of the stream.
        final List<Object> seen = new ArrayList<>();
        final VarlinkServer server = serving();
        server.method(
                "Watch",
                Allowed.OWNER,
                (caller, parameters, replies) -> {
                    replies.more(Map.of("tasks", List.of("one")));
                    server.close();
                });
        start(server);

        assertThatThrownBy(
                        () ->
                                connection()
                                        .follow(
                                                "Watch",
                                                Map.of(),
                                                reply -> seen.add(reply.get("tasks"))))
                .as("a stream whose daemon went away")
                .isInstanceOf(TaskRecords.Unanswered.class);
        assertThat(seen).as("the reply before").containsExactly(List.of("one"));
    }
}
