package org.fuin.porelo.planner.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The form a Porelo task signs a request in: the window's form's fields under a label of its own,
 * signed as an OpenSSH signature with the task's certified key instead of an HMAC under the token,
 * so a task calls without ever holding the token and neither form can stand for the other.
 */
final class TaskSignature {

    /** The header a task's request carries instead of the window's. */
    static final String HEADER = "Porelo-Task-Signature";

    /** The label of a task's request form, and the first word of its header. */
    static final String REQUEST = "porelo-planner-task-request-1";

    /** The namespace the task's signature is made in, which Porelo verifies it in. */
    static final String NAMESPACE = "porelo-planner";

    /**
     * The most bytes a signature may take: an SSHSIG with a task's certificate takes under a
     * thousand, so this bounds what is handed to Porelo with ample room.
     */
    static final int MOST_SIGNATURE = 8192;

    /** The magic preamble every SSHSIG blob opens with. */
    private static final byte[] MAGIC = "SSHSIG".getBytes(StandardCharsets.US_ASCII);

    private static final Pattern HEADER_FORM =
            Pattern.compile(
                    "^"
                            + REQUEST
                            + ";t=(0|[1-9][0-9]{0,11});n=([A-Za-z0-9_-]{22});s=([A-Za-z0-9_-]{1,"
                            + (MOST_SIGNATURE * 4 + 2) / 3
                            + "})$");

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
        final Matcher parts = HEADER_FORM.matcher(header);
        if (!parts.matches()) {
            return null;
        }
        final byte[] nonce = CallSignature.canonical(parts.group(2), CallSignature.NONCE);
        final byte[] signature = signature(parts.group(3));
        if (nonce == null || signature == null) {
            return null;
        }
        return new Signed(Long.parseLong(parts.group(1)), nonce, signature);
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
        return REQUEST
                + ";t="
                + time
                + ";n="
                + CallSignature.base64(nonce)
                + ";s="
                + CallSignature.base64(signature);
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
        final ByteArrayOutputStream form = new ByteArrayOutputStream();
        form.writeBytes(
                CallSignature.form(REQUEST, method, target, host, contentType, body, time, nonce));
        // Never sent: a signature made for an earlier run on this port fails against this run's.
        CallSignature.field(form, token.runDigest());
        return form.toByteArray();
    }

    /** The blob a canonical base64url text stands for, only when it opens as an SSHSIG. */
    private static byte @Nullable [] signature(final String text) {
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(text);
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
        if (decoded.length > MOST_SIGNATURE
                || decoded.length < MAGIC.length
                || !Arrays.equals(decoded, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
                || !CallSignature.base64(decoded).equals(text)) {
            return null;
        }
        return decoded;
    }
}
