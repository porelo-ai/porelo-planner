package org.fuin.porelo.planner.client;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The form a Porelo task signs a request in, over the planner's tasks' socket: the request's fields
 * behind a label of its own, then the digest of the planner run's bytes, signed with the task's
 * certified key as an OpenSSH signature.
 *
 * <p>A form's fields are each prefixed by their length as four bytes, big endian, so no two
 * different requests sign the same bytes.
 */
public final class PlannerSignature {

    /** The header a request signed by a task's key carries. */
    public static final String TASK_HEADER = "Porelo-Task-Signature";

    /** The label of a task's request form, and the first word of its header. */
    public static final String TASK_REQUEST = "porelo-service-planner-task-request-1";

    /** The namespace a task's SSH signature is made in. */
    public static final String NAMESPACE = "porelo-service-planner";

    /** The {@code Host} every call to the planner sends and a task signs. */
    public static final String HOST = "localhost";

    /** The bytes of a planner run, which {@code GET /run} answers on the tasks' socket. */
    public static final int RUN_BYTES = 32;

    /** The bytes of a nonce. */
    public static final int NONCE = 16;

    /**
     * The most bytes a task's signature may take: an SSHSIG with a task's certificate takes under a
     * thousand, so this bounds what is handed on with ample room.
     */
    public static final int MOST_SIGNATURE = 8192;

    private static final byte[] MAGIC = "SSHSIG".getBytes(StandardCharsets.US_ASCII);

    private static final String ARMOR_BEGIN = "-----BEGIN SSH SIGNATURE-----";

    private static final String ARMOR_END = "-----END SSH SIGNATURE-----";

    private static final Pattern TASK_HEADER_FORM =
            Pattern.compile(
                    "^"
                            + TASK_REQUEST
                            + ";t=(0|[1-9][0-9]{0,11});n=([A-Za-z0-9_-]{22});s=([A-Za-z0-9_-]{1,"
                            + (MOST_SIGNATURE * 4 + 2) / 3
                            + "})$");

    private PlannerSignature() {}

    /**
     * A request as it is signed.
     *
     * @param method The method.
     * @param target The raw request target as sent: the path, and {@code ?} and the raw query when
     *     there is one.
     * @param host The {@code Host} header.
     * @param contentType The {@code Content-Type} header, empty when absent.
     * @param body The body's bytes as sent, empty when absent.
     * @param time The UTC time in seconds it is signed at.
     * @param nonce The {@value #NONCE} bytes of its nonce.
     */
    public record Request(
            String method,
            String target,
            String host,
            String contentType,
            byte[] body,
            long time,
            byte[] nonce) {

        /** Copies the arrays, so a caller's later change cannot change what is signed. */
        public Request {
            body = body.clone();
            nonce = nonce.clone();
        }

        /**
         * The body's bytes.
         *
         * @return A copy.
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        /**
         * The nonce.
         *
         * @return A copy.
         */
        @Override
        public byte[] nonce() {
            return nonce.clone();
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return other instanceof Request that
                    && method.equals(that.method)
                    && target.equals(that.target)
                    && host.equals(that.host)
                    && contentType.equals(that.contentType)
                    && Arrays.equals(body, that.body)
                    && time == that.time
                    && Arrays.equals(nonce, that.nonce);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Long.hashCode(time) + Arrays.hashCode(nonce)) + target.hashCode();
        }

        @Override
        public String toString() {
            return "Request[" + method + " " + target + " t=" + time + "]";
        }
    }

    /**
     * A signed header's parts: its time in seconds, its nonce and its task's SSHSIG blob.
     *
     * @param time The UTC time in seconds it was signed at.
     * @param nonce Its nonce.
     * @param signature Its signature's bytes.
     */
    public record Signed(long time, byte[] nonce, byte[] signature) {

        /** Copies the arrays. */
        public Signed {
            nonce = nonce.clone();
            signature = signature.clone();
        }

        /**
         * The nonce.
         *
         * @return A copy.
         */
        @Override
        public byte[] nonce() {
            return nonce.clone();
        }

        /**
         * The signature's bytes.
         *
         * @return A copy.
         */
        @Override
        public byte[] signature() {
            return signature.clone();
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return other instanceof Signed that
                    && time == that.time
                    && Arrays.equals(nonce, that.nonce)
                    && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(time) + Arrays.hashCode(nonce);
        }

        @Override
        public String toString() {
            return "Signed[t=" + time + "]";
        }
    }

    /**
     * The bytes a task's key signs for a request over the tasks' socket: the seven fields of a
     * request's form under {@value #TASK_REQUEST}, its host {@link #HOST}, then as the eighth the
     * SHA-256 of the run's {@value #RUN_BYTES} bytes, so a signature made for one planner run fails
     * at the next.
     *
     * @param request The request.
     * @param run The {@value #RUN_BYTES} bytes {@code GET /run} answered.
     * @return The bytes to sign, in the namespace {@value #NAMESPACE}.
     * @throws IllegalArgumentException When {@code run} is not {@value #RUN_BYTES} bytes, or the
     *     request's host is not {@link #HOST}.
     */
    public static byte[] taskRequestBytes(final Request request, final byte[] run) {
        if (run.length != RUN_BYTES) {
            throw new IllegalArgumentException("a run is " + RUN_BYTES + " bytes");
        }
        if (!HOST.equals(request.host())) {
            throw new IllegalArgumentException("a task signs for the host " + HOST + " alone");
        }
        final ByteArrayOutputStream form = new ByteArrayOutputStream();
        form.writeBytes(form(TASK_REQUEST, request));
        field(form, sha256(run));
        return form.toByteArray();
    }

    /**
     * The {@value #TASK_HEADER} header of a request signed by a task's key.
     *
     * @param time The UTC time in seconds, as signed.
     * @param nonce The nonce, as signed.
     * @param armoredSshsig The signature as {@code ssh-keygen -Y sign} writes it.
     * @return The header's value.
     * @throws IllegalArgumentException When the signature is no armored SSHSIG.
     */
    public static String taskHeader(
            final long time, final byte[] nonce, final String armoredSshsig) {
        return header(TASK_REQUEST, time, nonce, sshsig(armoredSshsig));
    }

    // The planner's side, and the parts both sides share.

    /**
     * Reads a {@value #TASK_HEADER} header strictly: its label, a time in seconds, the nonce and an
     * SSHSIG blob, each in its one canonical form, the blob at most {@value #MOST_SIGNATURE} bytes.
     *
     * @param header The header's value.
     * @return Its parts, or {@code null} when it is not of that form.
     */
    public static @Nullable Signed readTaskHeader(final String header) {
        final Matcher parts = TASK_HEADER_FORM.matcher(header);
        if (!parts.matches()) {
            return null;
        }
        final byte[] nonce = canonical(parts.group(2), NONCE);
        final byte[] signature = sshsigBlob(parts.group(3));
        if (nonce == null || signature == null) {
            return null;
        }
        return new Signed(Long.parseLong(parts.group(1)), nonce, signature);
    }

    /**
     * The header of a request signed by a task's key.
     *
     * @param label {@value #TASK_REQUEST}.
     * @param time The UTC time in seconds it was signed at.
     * @param nonce Its nonce.
     * @param signature Its SSHSIG blob.
     * @return The header's value.
     */
    public static String header(
            final String label, final long time, final byte[] nonce, final byte[] signature) {
        return label + ";t=" + time + ";n=" + base64(nonce) + ";s=" + base64(signature);
    }

    /**
     * The blob of an armored SSHSIG.
     *
     * @param armored The signature as {@code ssh-keygen -Y sign} writes it.
     * @return Its bytes.
     * @throws IllegalArgumentException When it is no armored SSHSIG.
     */
    public static byte[] sshsig(final String armored) {
        final String text = armored.strip();
        if (!text.startsWith(ARMOR_BEGIN) || !text.endsWith(ARMOR_END)) {
            throw new IllegalArgumentException("the signature is no armored SSH signature");
        }
        final String inner =
                text.substring(ARMOR_BEGIN.length(), text.length() - ARMOR_END.length())
                        .replaceAll("\\s", "");
        final byte[] blob;
        try {
            blob = Base64.getDecoder().decode(inner);
        } catch (final IllegalArgumentException malformed) {
            throw new IllegalArgumentException("the signature's armor holds no base64", malformed);
        }
        if (!opensAsSshsig(blob)) {
            throw new IllegalArgumentException("the signature is no SSHSIG");
        }
        return blob;
    }

    /**
     * The bytes a base64url text without padding stands for, only when it is their one canonical
     * form.
     *
     * @param text The text.
     * @param bytes How many bytes it must stand for.
     * @return The bytes, or {@code null}.
     */
    public static byte @Nullable [] canonical(final String text, final int bytes) {
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(text);
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
        if (decoded.length != bytes || !base64(decoded).equals(text)) {
            return null;
        }
        return decoded;
    }

    /**
     * The base64url text of bytes, without padding.
     *
     * @param bytes The bytes.
     * @return Their text.
     */
    public static String base64(final byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * The SHA-256 of bytes.
     *
     * @param bytes The bytes.
     * @return Their digest.
     */
    public static byte[] sha256(final byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** The bytes a request is signed over under a label. */
    private static byte[] form(final String label, final Request request) {
        final ByteArrayOutputStream form = labeled(label);
        field(form, request.method().getBytes(StandardCharsets.UTF_8));
        field(form, request.target().getBytes(StandardCharsets.UTF_8));
        field(form, request.host().getBytes(StandardCharsets.UTF_8));
        field(form, request.contentType().getBytes(StandardCharsets.UTF_8));
        field(form, sha256(request.body()));
        field(form, Long.toString(request.time()).getBytes(StandardCharsets.US_ASCII));
        field(form, request.nonce());
        return form.toByteArray();
    }

    /** The blob a canonical base64url text stands for, only when it opens as an SSHSIG. */
    private static byte @Nullable [] sshsigBlob(final String text) {
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(text);
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
        if (decoded.length > MOST_SIGNATURE
                || !opensAsSshsig(decoded)
                || !base64(decoded).equals(text)) {
            return null;
        }
        return decoded;
    }

    private static boolean opensAsSshsig(final byte[] blob) {
        return blob.length >= MAGIC.length
                && Arrays.equals(blob, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
    }

    private static ByteArrayOutputStream labeled(final String label) {
        final ByteArrayOutputStream form = new ByteArrayOutputStream();
        form.writeBytes(label.getBytes(StandardCharsets.US_ASCII));
        form.write(0);
        return form;
    }

    /** Writes one field: its length as four bytes, big endian, then its bytes. */
    private static void field(final ByteArrayOutputStream form, final byte[] bytes) {
        form.write(bytes.length >>> 24 & 0xff);
        form.write(bytes.length >>> 16 & 0xff);
        form.write(bytes.length >>> 8 & 0xff);
        form.write(bytes.length & 0xff);
        form.writeBytes(bytes);
    }
}
