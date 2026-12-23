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
import org.fuin.porelo.contracts.daemon.common.NoSuchTask;
import org.fuin.porelo.contracts.daemon.machine.LimitsRequest;
import org.fuin.porelo.contracts.daemon.machine.MachineClient;
import org.fuin.porelo.contracts.daemon.taskcontrol.ListRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.StartRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.StopRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchRequest;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The calls to porelod over its socket, against the HTTP library's stand-in. */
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

    private HttpStandIn serving() throws IOException {
        final Path directory =
                Files.createDirectory(
                        runtime.resolve("porelo"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        return HttpStandIn.at(directory.resolve("porelod.sock"));
    }

    private PoreloConnection connection() {
        return new PoreloConnection(runtime, PrivateFiles.ofSystem(), LimitFactors.DEFAULT);
    }

    @Test
    void aCallIsAnsweredOverTheDaemonsSocket() throws IOException {
        try (HttpStandIn server = serving()) {
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS,
                    (Map.of("line", "services=2.0")));

            assertThat(limits(connection()))
                    .as("what the daemon answered")
                    .isEqualTo("services=2.0");
        }
    }

    @Test
    void noSocketIsUnansweredAndNothingIsMade() {
        // Harm: a daemon that does not run read as one that holds no task; or its directory made
        // by the planner, which the daemon then finds in its way.
        assertThatThrownBy(() -> limits(connection()))
                .as("what a missing daemon is")
                .isInstanceOf(TaskRecords.Unanswered.class)
                .hasMessageContaining("Limits");
        assertThat(runtime.resolve("porelo")).as("the daemon's own directory").doesNotExist();
    }

    @Test
    void aDirectoryOthersMayOpenIsNotTalkedTo() throws IOException {
        // Harm: another account's listener answering in the daemon's place.
        try (HttpStandIn server = serving()) {
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS,
                    (Map.of("line", "")));
            Files.setPosixFilePermissions(
                    runtime.resolve("porelo"), PosixFilePermissions.fromString("rwxrwxrwx"));

            assertThatThrownBy(() -> limits(connection()))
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
        try (HttpStandIn server = serving()) {
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.taskhistory.Operation.RECORDS,
                    (Map.of("records", List.of())));
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.taskreports.Operation.REPORTS,
                    (Map.of(
                            "reports",
                            List.of(Map.of("seq", 4, "kind", "idea", "text", "t", "at", at)),
                            "last",
                            4,
                            "more",
                            false)));
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.gate.Operation.REVIEW_OPEN,
                    (Map.of(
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
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.taskcontrol.Operation.INFO,
                    Map.of(
                            "vendor",
                            "",
                            "product",
                            "",
                            "version",
                            "",
                            "url",
                            "",
                            "contracts",
                            List.of(Map.of("contract", "TaskCertificates", "version", "1.2"))));
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.taskcertificates.Operation.VERIFY_SIGNATURE,
                    (Map.of("principal", "task:one:a", "project", "one", "task", "a")));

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
            assertThat(
                            new PoreloTaskVerifier(calls)
                                    .verify(
                                            "one",
                                            new byte[] {1},
                                            new byte[] {2},
                                            AgentOperation.DESCRIPTION))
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
        try (HttpStandIn server = serving()) {
            answers(
                    server,
                    org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS,
                    (Map.of("line", "")));
            final Path socket = runtime.resolve("porelo/porelod.sock");
            Files.move(socket, runtime.resolve("porelo/other.sock"));
            Files.createSymbolicLink(socket, runtime.resolve("porelo/other.sock"));

            assertThatThrownBy(() -> limits(connection()))
                    .as("a linked socket")
                    .isInstanceOf(TaskRecords.Unanswered.class);
        }
    }

    @Test
    void aRefusalIsTheContractsOwnErrorWithItsNameAndParameters() throws IOException {
        // Harm: a refusal the planner acts on read as a daemon that does not answer.
        try (HttpStandIn server = serving()) {
            server.on(
                    Operation.STOP,
                    (asked, answering) -> answering.error("NoSuchTask", 404, Map.of("task", "a")));
            server.on(
                    Operation.LIST,
                    (asked, answering) ->
                            answering.error("LaterError", 409, Map.of("detail", "said")));

            assertThatThrownBy(
                            () ->
                                    connection()
                                            .call(
                                                    Operation.STOP,
                                                    LIMIT,
                                                    (porelod, limits) ->
                                                            new TaskControlClient(porelod)
                                                                    .stop(
                                                                            new StopRequest("a"),
                                                                            limits)))
                    .as("an error the contract names")
                    .isInstanceOfSatisfying(
                            PoreloCalls.Refusal.class,
                            ex ->
                                    assertThat(ex.answer())
                                            .isInstanceOfSatisfying(
                                                    NoSuchTask.class,
                                                    none ->
                                                            assertThat(none.task())
                                                                    .isEqualTo("a")));
            assertThatThrownBy(
                            () ->
                                    connection()
                                            .call(
                                                    Operation.LIST,
                                                    LIMIT,
                                                    (porelod, limits) ->
                                                            new TaskControlClient(porelod)
                                                                    .list(
                                                                            new ListRequest(),
                                                                            limits)))
                    .as("an error of a later porelod")
                    .isInstanceOfSatisfying(
                            PoreloCalls.Refusal.class,
                            ex ->
                                    assertThat(Map.of(ex.error(), ex.parameters()))
                                            .isEqualTo(
                                                    Map.of(
                                                            "LaterError",
                                                            Map.of("detail", "said"))));
        }
    }

    private static final StartRequest START =
            StartRequest.builder().project("one").agent("claude").steps(true).build();

    @Test
    void aStartIsPostedOnceAndGivesEachStepAndItsEnd() throws IOException {
        // Harm: a start that reaches no daemon, or whose task is never known.
        final List<StartAnswer> seen = new ArrayList<>();
        try (HttpStandIn server = serving()) {
            server.on(
                    "POST",
                    "/TaskControl/Start",
                    (asked, answering) -> {
                        answering.more(Map.of("line", "Preparing"));
                        answering.last(Map.of("container", "one-a", "exitCode", 0));
                    });

            started(seen);

            assertThat(server.received()).as("the starts asked").hasSize(1);
            assertThat(server.received().getFirst().document())
                    .as("what it asked, a member not named left out")
                    .isEqualTo(Map.of("project", "one", "agent", "claude", "steps", true));
        }
        assertThat(seen)
                .extracting(StartAnswer::line, StartAnswer::container)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Preparing", null),
                        org.assertj.core.groups.Tuple.tuple(null, "one-a"));
    }

    @Test
    void aStartWithoutAnAnswerIsUnansweredAndNeverSentAgain() throws IOException {
        // Harm: a start sent twice, so two tasks do one issue's work; or its unknown outcome read
        // as a refusal, so the task that runs is never found.
        try (HttpStandIn server = serving()) {
            server.on(Operation.START, (asked, answering) -> answering.breakOff());

            assertThatThrownBy(() -> started(new ArrayList<>()))
                    .as("a start whose connection ended after it was sent")
                    .isInstanceOf(TaskRecords.Unanswered.class)
                    .isNotInstanceOf(PoreloCalls.Refusal.class);
            assertThat(server.received()).as("the starts porelod received").hasSize(1);
        }
    }

    private void started(final List<StartAnswer> seen) {
        connection()
                .<StartAnswer>follow(
                        Operation.START,
                        (porelod, limits, more) ->
                                new TaskControlClient(porelod).start(START, limits, more),
                        seen::add);
    }

    @Test
    void aStreamGivesEachReplyAndABrokenOneIsUnanswered() throws IOException {
        // Harm: a daemon that went away in the middle read as the end of the stream.
        final List<WatchAnswer> seen = new ArrayList<>();
        final Map<String, Object> one =
                ScriptedPorelo.whole(
                        Operation.WATCH, Map.of("tasks", List.of(Map.of("name", "one"))));
        try (HttpStandIn server = serving()) {
            server.on(
                    Operation.WATCH,
                    (asked, answering) -> {
                        answering.more(one);
                        answering.breakOff();
                    });

            assertThatThrownBy(
                            () ->
                                    connection()
                                            .<WatchAnswer>follow(
                                                    Operation.WATCH,
                                                    (porelod, limits, more) ->
                                                            new TaskControlClient(porelod)
                                                                    .watch(
                                                                            new WatchRequest(),
                                                                            limits,
                                                                            more),
                                                    seen::add))
                    .as("a stream whose daemon went away")
                    .isInstanceOf(TaskRecords.Unanswered.class);
        }
        assertThat(seen)
                .as("the reply before")
                .singleElement()
                .satisfies(
                        answer ->
                                assertThat(answer.tasks())
                                        .extracting(Task::name)
                                        .containsExactly("one"));
    }

    private static String limits(final PoreloConnection connection) {
        return connection
                .call(
                        org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS,
                        LIMIT,
                        (porelod, limits) ->
                                new MachineClient(porelod).limits(new LimitsRequest(), limits))
                .line();
    }

    private static void answers(
            final HttpStandIn server,
            final ContractOperation operation,
            final Map<String, Object> answer) {
        server.on(
                operation,
                (asked, answering) -> answering.document(ScriptedPorelo.whole(operation, answer)));
    }
}
