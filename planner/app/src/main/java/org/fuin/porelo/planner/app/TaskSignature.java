package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.client.PlannerSignature;
import org.jspecify.annotations.Nullable;

/**
 * The form a Porelo task signs a request in: the window's form's fields under a label of its own,
 * signed as an OpenSSH signature with the task's certified key instead of an HMAC under the token,
 * so a task calls without ever holding the token and neither form can stand for the other. The
 * planner's client jar defines the form once for the planner and its callers.
 */
final class TaskSignature {

    /** The header a task's request carries instead of the window's. */
    static final String HEADER = PlannerSignature.TASK_HEADER;

    /** The label of a task's request form, and the first word of its header. */
    static final String REQUEST = PlannerSignature.TASK_REQUEST;

    /** The namespace the task's signature is made in, which Porelo verifies it in. */
    static final String NAMESPACE = PlannerSignature.NAMESPACE;

    /** The most bytes a signature may take. */
    static final int MOST_SIGNATURE = PlannerSignature.MOST_SIGNATURE;

    private TaskSignature() {}

    /**
     * A task's header's parts.
     *
     * @param time The UTC time in seconds it was signed at.
     * @param nonce Its nonce.
     * @param signature The SSHSIG blob, its certificate inside.
     */
    record Signed(long time, byte[] nonce, byte[] signature) {}

    /**
     * Reads a task's header strictly: its label, a time in seconds, the nonce and an SSHSIG blob,
     * each in its one canonical form, the blob at most {@value #MOST_SIGNATURE} bytes.
     *
     * @param header The header's value.
     * @return Its parts, or {@code null} when it is not of that form.
     */
    static @Nullable Signed read(final String header) {
        final PlannerSignature.Signed signed = PlannerSignature.readTaskHeader(header);
        return signed == null
                ? null
                : new Signed(signed.time(), signed.nonce(), signed.signature());
    }

    /**
     * The header a task's request carries.
     *
     * @param time The UTC time in seconds it was signed at.
     * @param nonce Its nonce.
     * @param signature The SSHSIG blob.
     * @return The header's value.
     */
    static String header(final long time, final byte[] nonce, final byte[] signature) {
        return PlannerSignature.header(REQUEST, time, nonce, signature);
    }

    /**
     * The bytes a task signs for a request.
     *
     * @param method The method.
     * @param target The raw request target as sent: the path, and {@code ?} and the raw query when
     *     there is one.
     * @param host The {@code Host} header.
     * @param contentType The {@code Content-Type} header, empty when absent.
     * @param body The body's bytes as read, empty when absent.
     * @param time The UTC time in seconds.
     * @param nonce The nonce.
     * @param token The token of the planner run called, whose run digest closes the form.
     * @return The bytes signed.
     */
    static byte[] form(
            final String method,
            final String target,
            final String host,
            final String contentType,
            final byte[] body,
            final long time,
            final byte[] nonce,
            final AccessToken token) {
        // The run's digest closes the form, never sent: a signature made for an earlier run on this
        // port fails against this run's.
        return PlannerSignature.taskRequestBytes(
                new PlannerSignature.Request(method, target, host, contentType, body, time, nonce),
                token.text());
    }
}
