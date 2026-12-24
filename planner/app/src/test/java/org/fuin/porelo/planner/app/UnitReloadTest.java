package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.RestartWatch;
import org.junit.jupiter.api.Test;

/** How the planner has systemd read its unit file again before it ends for a restart. */
class UnitReloadTest {

    private static final Map<String, String> UNDER_SYSTEMD =
            Map.of(UnitReload.INVOCATION, "0123456789abcdef0123456789abcdef");

    // Harm: after an update the planner restarts into the new version under the old unit file,
    // and systemctl warns of a changed unit until a person reloads it by hand.
    @Test
    void underSystemdTheUnitFilesAreReadAgainBeforeThePlannerCloses() {
        final List<String> steps = new CopyOnWriteArrayList<>();
        final AtomicInteger code = new AtomicInteger(-1);

        PoreloConfiguration.endForRestart(
                () ->
                        UnitReload.ask(
                                UNDER_SYSTEMD,
                                (command, limit) -> {
                                    steps.add(String.join(" ", command));
                                    return new UnitReload.Result(0, "");
                                },
                                Duration.ofSeconds(10)),
                () -> {
                    steps.add("close");
                    return RestartWatch.EXIT_CODE;
                },
                Duration.ofSeconds(10),
                halt -> steps.add("halt"),
                exit -> {
                    steps.add("exit");
                    code.set(exit);
                });

        assertThat(steps)
                .as("the reload asked of the account's systemd, then the close and the exit")
                .containsExactly("systemctl --user daemon-reload", "close", "exit");
        assertThat(code.get()).as("the exit code systemd restarts on").isEqualTo(3);
    }

    // Harm: a planner started by hand asks the account's systemd to reload for a unit it does not
    // run in.
    @Test
    void aPlannerStartedByHandAsksNoReload() {
        final List<List<String>> asked = new CopyOnWriteArrayList<>();

        UnitReload.ask(
                Map.of(),
                (command, limit) -> {
                    asked.add(command);
                    return new UnitReload.Result(0, "");
                },
                Duration.ofSeconds(10));

        assertThat(asked).as("commands asked without systemd's invocation id").isEmpty();
    }

    // Harm: a reload that fails or cannot start keeps the planner from its restart, so the update
    // never runs.
    @Test
    void aReloadThatFailsOrCannotStartStillEndsThePlannerWithTheRestartCode() {
        for (final UnitReload.Runner runner :
                List.<UnitReload.Runner>of(
                        (command, limit) -> new UnitReload.Result(1, "Failed to connect to bus"),
                        (command, limit) -> {
                            throw new IOException("systemctl: not found");
                        })) {
            final AtomicInteger code = new AtomicInteger(-1);

            PoreloConfiguration.endForRestart(
                    () -> UnitReload.ask(UNDER_SYSTEMD, runner, Duration.ofSeconds(10)),
                    () -> RestartWatch.EXIT_CODE,
                    Duration.ofSeconds(10),
                    halt -> code.set(100 + halt),
                    code::set);

            assertThat(code.get()).as("the exit after a failed reload").isEqualTo(3);
        }
    }

    // Harm: a key in the collector's address or headers reaches systemctl; or systemctl loses what
    // it finds the account's systemd by.
    @Test
    void systemctlNeverGetsTheCollectorsAddressNorItsHeaders() throws IOException {
        final UnitReload.Result result =
                UnitReload.process(
                        Map.of(
                                "XDG_RUNTIME_DIR", "/run/user/marker",
                                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://user:MARK@127.0.0.1:9",
                                "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://127.0.0.1:9/?MARK",
                                "OTEL_EXPORTER_OTLP_HEADERS", "key=MARK"),
                        List.of("/usr/bin/env"),
                        Duration.ofSeconds(10));

        assertThat(result.code()).as("the exit code").isZero();
        assertThat(result.output().lines())
                .as("the environment it runs in")
                .contains("XDG_RUNTIME_DIR=/run/user/marker")
                .noneMatch(line -> line.contains("MARK") || line.startsWith("OTEL_EXPORTER_OTLP_"));
    }
}
