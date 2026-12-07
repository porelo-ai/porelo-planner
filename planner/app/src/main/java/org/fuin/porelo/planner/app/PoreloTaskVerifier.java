package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Has porelod judge a task's signature over its socket, so the planner keeps no verifier and no
 * certifiers of its own.
 */
final class PoreloTaskVerifier implements TaskVerifier {

    /** How long one run of Porelo may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** The most characters of Porelo's reason an answer carries. */
    static final int MOST_REASON = 300;

    /** The most bytes of a request form porelod judges. */
    static final int MOST_FORM = 4096;

    /** The service whose namespace porelod judges in. */
    private static final String SERVICE = "planner";

    private static final Set<String> REASONS =
            Set.of(
                    "notARequest",
                    "notASignature",
                    "notCertified",
                    "wrongPrincipal",
                    "notValidNow",
                    "certifierNotListed",
                    "projectNotListed",
                    "noPersonListed",
                    "notVerified");

    private static final Logger LOG = LoggerFactory.getLogger(PoreloTaskVerifier.class);

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    PoreloTaskVerifier(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Verdict verify(final String project, final byte[] form, final byte[] signature) {
        if (form.length > MOST_FORM) {
            return new Refused("The request is larger than " + MOST_FORM + " bytes");
        }
        final Base64.Encoder base64 = Base64.getEncoder();
        final Map<String, Object> answer;
        try {
            answer =
                    calls.call(
                            "VerifySignature",
                            Map.of(
                                    "service",
                                    SERVICE,
                                    "project",
                                    project,
                                    "bytes",
                                    base64.encodeToString(form),
                                    "signature",
                                    base64.encodeToString(signature)),
                            LIMIT);
        } catch (final PoreloCalls.Refusal refused) {
            return refused(refused);
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Refused(CANNOT + line(unanswered.getMessage()));
        }
        final TaskPrincipal caller = caller(answer, project);
        return caller == null
                ? new Refused("Porelo's answer names no task of the project " + project)
                : new Certified(caller);
    }

    /** Only SignatureRefused judges the signature; any other error is a check not made. */
    private static Refused refused(final PoreloCalls.Refusal refused) {
        if (refused.error().equals("SignatureRefused")) {
            final Object reason = refused.parameters().get("reason");
            final String told =
                    reason instanceof String name && REASONS.contains(name)
                            ? "Porelo refused the signature (" + name + ")"
                            : "Porelo refused the signature";
            final String detail =
                    refused.parameters().get("detail") instanceof String said ? line(said) : "";
            return new Refused(detail.isEmpty() ? told : told + ": " + detail);
        }
        if (refused.error().equals("ServiceNotSigned")) {
            // The project does not let its tasks sign for the planner: no signature of theirs can
            // hold, which is the task's refusal and not porelod failing.
            return new Refused(
                    "Porelo refused the signature (the project does not list the planner among"
                            + " the services its tasks sign for)");
        }
        if (refused.error().equals("org.varlink.service.InvalidParameter")) {
            // The planner's own fault, never the task's: said in the log for the person.
            LOG.warn("porelod refused the planner's call of its verifier as malformed");
            return new Refused(CANNOT + "porelod refused the planner's call");
        }
        final String detail =
                refused.error().equals("CheckImpossible")
                                && refused.parameters().get("detail") instanceof String said
                        ? line(said)
                        : "";
        return new Refused(CANNOT + (detail.isEmpty() ? line(refused.getMessage()) : detail));
    }

    /** The caller Porelo's answer names, only when it is exactly a task of the project. */
    private static @Nullable TaskPrincipal caller(
            final Map<String, Object> answer, final String project) {
        if (!(answer.get("principal") instanceof String principal)
                || !project.equals(answer.get("project"))
                || !(answer.get("task") instanceof String task)) {
            return null;
        }
        final TaskPrincipal caller = TaskPrincipal.of(principal);
        if (caller == null || !caller.project().equals(project) || !caller.task().equals(task)) {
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
