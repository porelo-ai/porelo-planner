package org.fuin.porelo.planner.store.git;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The command line and environment of one {@code git} call that can never prompt, run a hook, a
 * filter or a protocol other than HTTPS and SSH, whatever the caller's environment holds.
 *
 * @param arguments the command line, {@code git} first
 * @param environment the whole environment the call runs with
 */
public record GitCall(List<String> arguments, Map<String, String> environment) {

    /** The configuration every call gets, ahead of its own arguments. */
    static final List<String> SAFE_CONFIG =
            List.of(
                    "-c", "core.hooksPath=/dev/null",
                    "-c", "core.fsmonitor=false",
                    "-c", "protocol.allow=never",
                    "-c", "protocol.https.allow=always",
                    "-c", "protocol.ssh.allow=always",
                    "-c", "credential.interactive=never");

    /**
     * The Git variables of the person's environment that are kept: which configuration files apply.
     */
    private static final List<String> KEPT =
            List.of("GIT_CONFIG_GLOBAL", "GIT_CONFIG_SYSTEM", "GIT_CONFIG_NOSYSTEM");

    /**
     * What names the trace a program goes on with: never the one the planner itself was started in,
     * only its own step's, which is set as the program starts.
     */
    private static final Set<String> TRACE = Set.of("TRACEPARENT", "TRACESTATE");

    /** How the variables begin that say where telemetry is sent and with which headers. */
    private static final String COLLECTOR = "OTEL_EXPORTER_OTLP_";

    /** Copies the lists. */
    public GitCall {
        arguments = List.copyOf(arguments);
        environment = Map.copyOf(environment);
    }

    /**
     * Makes a call.
     *
     * @param inherited the planner's own environment
     * @param connectTimeout how long ssh waits for a host
     * @param arguments the call's arguments after {@code git} and the safe configuration
     * @return the call
     */
    public static GitCall of(
            final Map<String, String> inherited,
            final Duration connectTimeout,
            final List<String> arguments) {
        final List<String> line = new ArrayList<>();
        line.add("git");
        line.addAll(SAFE_CONFIG);
        line.addAll(arguments);
        return new GitCall(line, environment(inherited, connectTimeout));
    }

    /**
     * Makes a call that reaches a central, carrying the login Porelo lends for it, if any.
     *
     * @param inherited the planner's own environment
     * @param connectTimeout how long ssh waits for a host
     * @param login the login lent, {@link LentLogin#NONE} for none
     * @param url the central the call reaches
     * @param arguments the call's arguments after {@code git} and the safe configuration
     * @return the call
     * @throws GitFailure when Porelo's executable was refused and the central is https
     */
    static GitCall reaching(
            final Map<String, String> inherited,
            final Duration connectTimeout,
            final LentLogin login,
            final CloneUrl url,
            final List<String> arguments) {
        final List<String> lent = login.config(url);
        final GitCall call = of(inherited, connectTimeout, arguments);
        if (lent.isEmpty()) {
            return call;
        }
        final List<String> line = new ArrayList<>(call.arguments());
        line.addAll(line.size() - arguments.size(), lent);
        final Map<String, String> variables = new TreeMap<>(call.environment());
        // Trace2 reads its targets before any -c, so only these switch off a target the person's
        // configuration names.
        variables.put("GIT_TRACE2", "0");
        variables.put("GIT_TRACE2_EVENT", "0");
        variables.put("GIT_TRACE2_PERF", "0");
        return new GitCall(line, variables);
    }

    /**
     * Makes a call that works on an index file of its own, as a save builds its commit.
     *
     * @param inherited the planner's own environment
     * @param connectTimeout how long ssh waits for a host
     * @param index the index file, never the clone's own
     * @param arguments the call's arguments after {@code git} and the safe configuration
     * @return the call
     */
    public static GitCall withIndex(
            final Map<String, String> inherited,
            final Duration connectTimeout,
            final java.nio.file.Path index,
            final List<String> arguments) {
        final GitCall call = of(inherited, connectTimeout, arguments);
        final Map<String, String> variables = new TreeMap<>(call.environment());
        // Set after the person's GIT_ variables are gone, so only this one names an index.
        variables.put("GIT_INDEX_FILE", index.toString());
        return new GitCall(call.arguments(), variables);
    }

    /**
     * Takes out of a program's environment what it must not get from the planner's: the trace the
     * planner was started in, and the collector's settings, each of which may hold a key. Where
     * they named an address the program's telemetry is switched off, since it would otherwise send
     * to the default one.
     *
     * @param environment the environment, changed in place
     */
    static void withoutTelemetry(final Map<String, String> environment) {
        environment.keySet().removeAll(TRACE);
        final boolean addressed =
                environment.entrySet().stream()
                        .anyMatch(
                                each ->
                                        each.getKey().startsWith(COLLECTOR)
                                                && each.getKey().endsWith("ENDPOINT")
                                                && !each.getValue().isBlank());
        environment.keySet().removeIf(name -> name.startsWith(COLLECTOR));
        if (addressed) {
            environment.put("OTEL_SDK_DISABLED", "true");
        }
    }

    private static Map<String, String> environment(
            final Map<String, String> inherited, final Duration connectTimeout) {
        final Map<String, String> variables = new TreeMap<>(inherited);
        withoutTelemetry(variables);
        // Any other GIT_ variable can point Git at another repository, program or configuration.
        variables
                .keySet()
                .removeIf(
                        name -> {
                            final String upper = name.toUpperCase(Locale.ROOT);
                            return upper.startsWith("GIT_") && !KEPT.contains(name)
                                    || upper.equals("SSH_ASKPASS")
                                    || upper.equals("SSH_ASKPASS_REQUIRE")
                                    || upper.equals("GCM_INTERACTIVE")
                                    || upper.equals("LC_ALL")
                                    || upper.equals("LANGUAGE");
                        });
        variables.put("GIT_TERMINAL_PROMPT", "0");
        // Set, not unset: an unset GIT_ASKPASS lets core.askPass from the person's configuration
        // open a dialog.
        variables.put("GIT_ASKPASS", "/bin/false");
        variables.put("SSH_ASKPASS_REQUIRE", "never");
        variables.put("GCM_INTERACTIVE", "never");
        variables.put("GIT_EDITOR", ":");
        variables.put(
                "GIT_SSH_COMMAND",
                "ssh -o BatchMode=yes -o ConnectTimeout="
                        + Math.max(1, connectTimeout.toSeconds()));
        // Git's messages in English, so a refused login is told from an unreachable host.
        variables.put("LC_ALL", "C");
        variables.put("LANGUAGE", "C");
        return variables;
    }
}
