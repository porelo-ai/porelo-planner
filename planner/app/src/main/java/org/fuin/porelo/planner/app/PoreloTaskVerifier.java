package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.common.CheckImpossible;
import org.fuin.porelo.contracts.daemon.taskcertificates.Operation;
import org.fuin.porelo.contracts.daemon.taskcertificates.RequestKind;
import org.fuin.porelo.contracts.daemon.taskcertificates.ServiceNotSigned;
import org.fuin.porelo.contracts.daemon.taskcertificates.SignatureRefused;
import org.fuin.porelo.contracts.daemon.taskcertificates.TaskCertificatesClient;
import org.fuin.porelo.contracts.daemon.taskcertificates.ToolNotGranted;
import org.fuin.porelo.contracts.daemon.taskcertificates.VerifySignatureAnswer;
import org.fuin.porelo.contracts.daemon.taskcertificates.VerifySignatureRequest;
import org.fuin.porelo.planner.app.porelo.ServedContracts;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.git.ScrubbedText;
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

    private final ServedContracts contracts;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    PoreloTaskVerifier(final PoreloCalls calls) {
        this.calls = calls;
        this.contracts = new ServedContracts(calls);
    }

    @Override
    public Verdict verify(
            final String project,
            final byte[] form,
            final byte[] signature,
            final AgentOperation operation) {
        if (form.length > MOST_FORM) {
            return new Refused("The request is larger than " + MOST_FORM + " bytes");
        }
        final Base64.Encoder base64 = Base64.getEncoder();
        final VerifySignatureRequest request =
                new VerifySignatureRequest(
                        SERVICE,
                        project,
                        base64.encodeToString(form),
                        base64.encodeToString(signature),
                        operation.name(),
                        operation.name() == null ? RequestKind.NONE : RequestKind.TOOL,
                        operation.access());
        final VerifySignatureAnswer answer;
        try {
            // An older Porelo drops the operation and answers for the signature alone.
            if (!contracts.from("TaskCertificates", 1, 2)) {
                return new Refused(
                        CANNOT + "this computer's Porelo does not judge what a task may call");
            }
            answer =
                    calls.call(
                            Operation.VERIFY_SIGNATURE,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskCertificatesClient(porelod)
                                            .verifySignature(request, limits));
        } catch (final PoreloCalls.Refusal refused) {
            return refused(refused, operation);
        } catch (final TaskRecords.Unanswered unanswered) {
            return new Refused(CANNOT + line(unanswered.getMessage()));
        }
        final TaskPrincipal caller = caller(answer, project);
        return caller == null
                ? new Refused("Porelo's answer names no task of the project " + project)
                : new Certified(caller);
    }

    /**
     * Only SignatureRefused judges the signature and only ToolNotGranted the grant; any other error
     * is a check not made.
     */
    private static Verdict refused(
            final PoreloCalls.Refusal refused, final AgentOperation operation) {
        if (refused.answer() instanceof ToolNotGranted && operation.name() != null) {
            return new NotGranted(operation.name());
        }
        if (refused.answer() instanceof SignatureRefused judged) {
            final String told =
                    REASONS.contains(judged.reason())
                            ? "Porelo refused the signature (" + judged.reason() + ")"
                            : "Porelo refused the signature";
            final String detail = line(judged.detail());
            return new Refused(detail.isEmpty() ? told : told + ": " + detail);
        }
        if (refused.answer() instanceof ServiceNotSigned) {
            // The project does not let its tasks sign for the planner: no signature of theirs can
            // hold, which is the task's refusal and not porelod failing.
            return new Refused(
                    "Porelo refused the signature (the project does not list the planner among"
                            + " the services its tasks sign for)");
        }
        if ("InvalidParameter".equals(refused.error())) {
            // The planner's own fault, never the task's: said in the log for the person.
            LOG.warn("porelod refused the planner's call of its verifier as malformed");
            return new Refused(CANNOT + "porelod refused the planner's call");
        }
        final String detail =
                refused.answer() instanceof CheckImpossible impossible
                        ? line(impossible.detail())
                        : "";
        return new Refused(CANNOT + (detail.isEmpty() ? line(refused.getMessage()) : detail));
    }

    /** The caller Porelo's answer names, only when it is exactly a task of the project. */
    private static @Nullable TaskPrincipal caller(
            final VerifySignatureAnswer answer, final String project) {
        if (!project.equals(answer.project())) {
            return null;
        }
        final TaskPrincipal caller = TaskPrincipal.of(answer.principal());
        if (caller == null
                || !caller.project().equals(project)
                || !caller.task().equals(answer.task())) {
            return null;
        }
        return caller;
    }

    /**
     * The first line of a text with words, free of secrets, local paths and control characters, cut
     * to {@value #MOST_REASON} characters; empty when none has words.
     */
    static String line(final @Nullable String text) {
        final String scrubbed = ScrubbedText.of(text);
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
