package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Asks the account's systemd to read its unit files again before the planner ends for a restart: an
 * update replaces the unit file beside the executable, and systemd restarts a unit from the file it
 * last read, so without the reload the new version would run under the old unit.
 */
final class UnitReload {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(UnitReload.class);

    /** What systemd sets for each process of a unit it starts. */
    static final String INVOCATION = "INVOCATION_ID";

    /** The command asked. */
    static final List<String> COMMAND = List.of("systemctl", "--user", "daemon-reload");

    /** Runs a command and answers its exit code and output. */
    interface Runner {

        /**
         * @param command the command
         * @param limit how long it may take
         * @return its result
         * @throws IOException when it cannot be started or does not end in time
         */
        Result run(List<String> command, Duration limit) throws IOException;
    }

    /**
     * What a command answered.
     *
     * @param code its exit code
     * @param output its output and error output together
     */
    record Result(int code, String output) {}

    private UnitReload() {}

    /**
     * Asks for the reload when systemd started the planner; a planner started by hand has no unit
     * to reload. A reload that fails is logged with systemctl's own words, and the restart goes on,
     * since the planner ending with the restart code is still the better of the two.
     *
     * @param environment the planner's environment
     * @param runner runs the command
     * @param limit how long the reload may take
     */
    static void ask(
            final Map<String, String> environment, final Runner runner, final Duration limit) {
        if (environment.get(INVOCATION) == null) {
            return;
        }
        try {
            final Result result = runner.run(COMMAND, limit);
            if (result.code() == 0) {
                LOG.info("Asked systemd to read the planner's unit file again before the restart.");
            } else {
                LOG.warn(
                        "systemd did not read the unit files again (systemctl exit {}: {}); the"
                                + " restart runs under the unit it read last.",
                        result.code(),
                        result.output().strip());
            }
        } catch (final IOException | RuntimeException failed) {
            LOG.warn(
                    "systemd could not be asked to read the unit files again; the restart runs"
                            + " under the unit it read last.",
                    failed);
        }
    }

    /** Runs a command as a process of its own, its output read whole. */
    static Result process(final List<String> command, final Duration limit) throws IOException {
        return process(System.getenv(), command, limit);
    }

    /** Runs a command with what it may have of the planner's environment. */
    static Result process(
            final Map<String, String> environment, final List<String> command, final Duration limit)
            throws IOException {
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(environment);
        // The collector's address and headers may hold a key, and systemctl sends no telemetry.
        builder.environment().keySet().removeIf(name -> name.startsWith("OTEL_EXPORTER_OTLP_"));
        final Process process = builder.start();
        process.getOutputStream().close();
        try {
            if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new IOException(String.join(" ", command) + " did not end within " + limit);
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException(String.join(" ", command) + " was interrupted", stopped);
        }
        final String output =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.exitValue(), output);
    }
}
