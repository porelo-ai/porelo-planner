package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Has Porelo judge a task's signature by running its executable's {@code task verify-signature}
 * command, so the planner keeps no verifier and no certifiers of its own.
 */
final class PoreloTaskVerifier implements TaskVerifier {

    /** How long one run of Porelo may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** The most characters of Porelo's reason an answer carries. */
    static final int MOST_REASON = 300;

    private static final Set<String> ANSWER = Set.of("principal", "project", "task");

    /** Porelo's exit code for a signature it does not certify. */
    static final int REFUSED = 65;

    /** Porelo's exit code for an organization listing it cannot read. */
    static final int UNREADABLE = 66;

    /** Porelo's exit code for a run of ssh-keygen that failed. */
    static final int SSH_KEYGEN = 70;

    /** Porelo's exit code for a call it cannot read: the planner's own fault. */
    static final int USAGE = 64;

    private static final Logger LOG = LoggerFactory.getLogger(PoreloTaskVerifier.class);

    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Runs a command with bytes on its standard input. */
    @FunctionalInterface
    interface Feeder {
        /**
         * @param command the executable and each argument, one element each
         * @param environment the whole environment the child gets
         * @param input what the child reads on its standard input
         * @return what it answered
         * @throws TaskRecords.Unanswered when it cannot run the command to its end
         */
        PoreloTaskRecords.Result run(
                List<String> command, Map<String, String> environment, byte[] input);
    }

    private final Path executable;

    private final Feeder feeder;

    private final Map<String, String> environment;

    private final LimitFactors limits;

    /**
     * Runs Porelo's executable as a process of its own, giving it as long as the factor {@code
     * services} says.
     *
     * @param executable the absolute path of Porelo's executable, checked
     * @param limits the factors
     */
    PoreloTaskVerifier(final Path executable, final LimitFactors limits) {
        this(
                executable,
                new PoreloTaskRecords.ProcessRunner(limits.services(LIMIT), "verify signature")
                        ::run,
                System.getenv(),
                limits);
    }

    PoreloTaskVerifier(
            final Path executable,
            final Feeder feeder,
            final Map<String, String> source,
            final LimitFactors limits) {
        if (!executable.isAbsolute()) {
            throw new IllegalArgumentException(
                    "Porelo's executable must be given by an absolute path");
        }
        this.executable = executable;
        this.feeder = feeder;
        this.environment = PoreloTaskRecords.passed(source);
        this.limits = limits;
    }

    @Override
    public Verdict verify(final String project, final byte[] form, final byte[] signature) {
        final byte[] input =
                (Base64.getEncoder().encodeToString(form)
                                + "\n"
                                + Base64.getEncoder().encodeToString(signature)
                                + "\n")
                        .getBytes(StandardCharsets.US_ASCII);
        final PoreloTaskRecords.Result result;
        try {
            result =
                    feeder.run(
                            List.of(
                                    executable.toString(),
                                    LimitFactors.OPTION,
                                    limits.line(),
                                    "task",
                                    "verify-signature",
                                    "--namespace",
                                    TaskSignature.NAMESPACE,
                                    "--project",
                                    project),
                            environment,
                            input);
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Refused(CANNOT + line(unanswered.getMessage()));
        }
        if (result.code() != 0) {
            return refused(result.code(), line(result.err()));
        }
        final TaskPrincipal caller = result.cutOff() ? null : caller(result.out(), project);
        return caller == null
                ? new Refused("Porelo's answer names no task of the project " + project)
                : new Certified(caller);
    }

    /** Porelo's refusal by its exit code, its reason given when it gave one. */
    private static Refused refused(final int code, final String reason) {
        final String told = reason.isEmpty() ? "" : ": " + reason;
        return switch (code) {
            case REFUSED ->
                    new Refused(
                            reason.isEmpty()
                                    ? "Porelo refused the signature (exit code " + code + ")"
                                    : reason);
            case UNREADABLE ->
                    new Refused(CANNOT + "the organization's listing cannot be read" + told);
            case SSH_KEYGEN -> new Refused(CANNOT + "ssh-keygen failed" + told);
            case USAGE -> {
                // The planner's own fault, never the task's: said in the log for the person.
                LOG.warn("Porelo refused the planner's call of its verifier as malformed{}", told);
                yield new Refused(CANNOT + "Porelo refused the planner's call (exit code 64)");
            }
            default -> new Refused(CANNOT + "Porelo failed with exit code " + code + told);
        };
    }

    /** The caller Porelo's answer names, only when it is exactly a task of the project. */
    private static @Nullable TaskPrincipal caller(final byte[] out, final String project) {
        final JsonNode answer;
        try {
            answer = JSON.readTree(out);
        } catch (final IOException malformed) {
            return null;
        }
        if (answer == null || !answer.isObject() || answer.size() != ANSWER.size()) {
            return null;
        }
        final JsonNode principal = answer.get("principal");
        final JsonNode named = answer.get("project");
        final JsonNode task = answer.get("task");
        if (principal == null
                || !principal.isTextual()
                || named == null
                || !named.isTextual()
                || task == null
                || !task.isTextual()) {
            return null;
        }
        final TaskPrincipal caller = TaskPrincipal.of(principal.textValue());
        if (caller == null
                || !caller.project().equals(project)
                || !named.textValue().equals(project)
                || !caller.task().equals(task.textValue())) {
            return null;
        }
        return caller;
    }

    /**
     * The first line of a text with words, free of secrets, local paths and control characters, cut
     * to {@value #MOST_REASON} characters; empty when none has words.
     */
    static String line(final @Nullable String text) {
        final String scrubbed = PoreloProgram.scrubbed(text);
        for (final String line : scrubbed.split("\\R")) {
            final String plain =
                    line.codePoints()
                            .filter(
                                    c ->
                                            !Character.isISOControl(c)
                                                    && Character.getType(c) != Character.FORMAT)
                            .collect(
                                    StringBuilder::new,
                                    StringBuilder::appendCodePoint,
                                    StringBuilder::append)
                            .toString()
                            .strip();
            if (!plain.isEmpty()) {
                return plain.length() > MOST_REASON ? plain.substring(0, MOST_REASON) : plain;
            }
        }
        return "";
    }
}
