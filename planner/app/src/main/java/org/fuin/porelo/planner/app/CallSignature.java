package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.client.PlannerSignature;
import org.jspecify.annotations.Nullable;

/**
 * The forms a caller and the planner sign under the token, a request, an answer and a proof, as the
 * planner's client jar defines them once for the planner and its callers; this only hands them the
 * run's token.
 */
final class CallSignature {

    /** The header a signed request carries instead of the token. */
    static final String HEADER = PlannerSignature.HEADER;

    /** The header an answer to a signed request carries. */
    static final String ANSWER_HEADER = PlannerSignature.ANSWER_HEADER;

    /** The label of a request's form, and the first word of its header. */
    static final String REQUEST = PlannerSignature.REQUEST;

    /** The label of an answer's form, and the first word of its header. */
    static final String ANSWER = PlannerSignature.ANSWER;

    /** The label of a proof's form. */
    static final String PROOF = PlannerSignature.PROOF;

    /** The bytes of a nonce. */
    static final int NONCE = PlannerSignature.NONCE;

    /** The bytes of a proof's challenge. */
    static final int CHALLENGE = PlannerSignature.CHALLENGE;

    private CallSignature() {}

    /** A request header's parts, its time in seconds, its nonce and its HMAC. */
    record Signed(long time, byte[] nonce, byte[] mac) {}

    /**
     * Reads a request's header strictly: its label, a time in seconds, the nonce and the HMAC, each
     * in its canonical form.
     *
     * @param header The header's value.
     * @return Its parts, or {@code null} when it is not of that form.
     */
    static @Nullable Signed read(final String header) {
        final PlannerSignature.Signed signed = PlannerSignature.readRequestHeader(header);
        return signed == null
                ? null
                : new Signed(signed.time(), signed.nonce(), signed.signature());
    }

    /**
     * The bytes a base64url text without padding stands for, only when it is their one canonical
     * form.
     *
     * @param text The text.
     * @param bytes How many bytes it must stand for.
     * @return The bytes, or {@code null}.
     */
    static byte @Nullable [] canonical(final String text, final int bytes) {
        return PlannerSignature.canonical(text, bytes);
    }

    /**
     * The base64url text of bytes, without padding.
     *
     * @param bytes The bytes.
     * @return Their text.
     */
    static String base64(final byte[] bytes) {
        return PlannerSignature.base64(bytes);
    }

    /**
     * The header a signed request carries.
     *
     * @param time The UTC time in seconds it was signed at.
     * @param nonce Its nonce.
     * @param mac Its HMAC.
     * @return The header's value.
     */
    static String header(final long time, final byte[] nonce, final byte[] mac) {
        return PlannerSignature.header(REQUEST, time, nonce, mac);
    }

    /**
     * The HMAC of a request.
     *
     * @param token The planner's token.
     * @param method The method.
     * @param target The raw request target as sent: the path, and {@code ?} and the raw query when
     *     there is one.
     * @param host The {@code Host} header.
     * @param contentType The {@code Content-Type} header, empty when absent.
     * @param body The body's bytes as read, empty when absent.
     * @param time The UTC time in seconds.
     * @param nonce The nonce.
     * @return The HMAC.
     */
    static byte[] request(
            final AccessToken token,
            final String method,
            final String target,
            final String host,
            final String contentType,
            final byte[] body,
            final long time,
            final byte[] nonce) {
        return PlannerSignature.requestMac(
                token.text(),
                new PlannerSignature.Request(method, target, host, contentType, body, time, nonce));
    }

    /**
     * The HMAC an answer to a signed request carries.
     *
     * @param token The planner's token.
     * @param nonce The request's nonce.
     * @param status The answer's status.
     * @param body The answer's body, or {@code null} for the opening of a stream, whose events are
     *     not part of it.
     * @return The HMAC.
     */
    static byte[] answer(
            final AccessToken token,
            final byte[] nonce,
            final int status,
            final byte @Nullable [] body) {
        return PlannerSignature.answerMac(token.text(), nonce, status, body);
    }

    /**
     * The header an answer to a signed request carries.
     *
     * @param mac The answer's HMAC.
     * @return The header's value.
     */
    static String answerHeader(final byte[] mac) {
        return ANSWER + ";s=" + base64(mac);
    }

    /**
     * The proof that the planner listening on a port holds the token.
     *
     * @param token The planner's token.
     * @param port The port the planner listens on.
     * @param challenge The caller's 32 random bytes.
     * @return The HMAC.
     */
    static byte[] proof(final AccessToken token, final int port, final byte[] challenge) {
        return PlannerSignature.proofMac(token.text(), port, challenge);
    }

    /**
     * The SHA-256 of bytes.
     *
     * @param bytes The bytes.
     * @return Their digest.
     */
    static byte[] sha256(final byte[] bytes) {
        return PlannerSignature.sha256(bytes);
    }
}
