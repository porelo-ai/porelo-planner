package org.fuin.porelo.planner.app;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Reads the caller a task's SSHSIG names: the one principal of the OpenSSH user certificate it was
 * made with. It proves nothing by itself; it only tells the planner which project to have Porelo
 * judge the signature for, before Porelo is asked.
 */
final class TaskCertificate {

    /** The SSHSIG version this reads. */
    private static final int VERSION = 1;

    /** The type number of a user certificate, as against a host certificate. */
    private static final int USER = 1;

    /**
     * How many length-prefixed fields each certificate type carries for its public key, between its
     * nonce and its serial number.
     */
    private static final Map<String, Integer> KEY_FIELDS =
            Map.of(
                    "ssh-ed25519-cert-v01@openssh.com", 1,
                    "sk-ssh-ed25519-cert-v01@openssh.com", 2,
                    "ecdsa-sha2-nistp256-cert-v01@openssh.com", 2,
                    "ecdsa-sha2-nistp384-cert-v01@openssh.com", 2,
                    "ecdsa-sha2-nistp521-cert-v01@openssh.com", 2,
                    "sk-ecdsa-sha2-nistp256-cert-v01@openssh.com", 3,
                    "ssh-rsa-cert-v01@openssh.com", 2,
                    "ssh-dss-cert-v01@openssh.com", 4);

    private TaskCertificate() {}

    /**
     * The caller a signature's certificate names.
     *
     * @param sshsig The SSHSIG blob.
     * @return The caller, or {@code null} when the blob is malformed, its key is no user
     *     certificate, or it names not exactly one principal, a task's.
     */
    static @Nullable TaskPrincipal caller(final byte[] sshsig) {
        final List<String> principals = principals(sshsig);
        if (principals == null || principals.size() != 1) {
            return null;
        }
        return TaskPrincipal.of(principals.getFirst());
    }

    private static @Nullable List<String> principals(final byte[] sshsig) {
        final ByteBuffer blob = ByteBuffer.wrap(sshsig);
        final byte[] magic = new byte[6];
        if (blob.remaining() < magic.length + 4) {
            return null;
        }
        blob.get(magic);
        if (!"SSHSIG".equals(new String(magic, StandardCharsets.US_ASCII))
                || blob.getInt() != VERSION) {
            return null;
        }
        final byte[] key = field(blob);
        return key == null ? null : certificate(ByteBuffer.wrap(key));
    }

    private static @Nullable List<String> certificate(final ByteBuffer key) {
        final byte[] type = field(key);
        if (type == null) {
            return null;
        }
        final Integer fields = KEY_FIELDS.get(new String(type, StandardCharsets.US_ASCII));
        if (fields == null) {
            return null;
        }
        // The nonce, then the key's own fields.
        for (int at = 0; at <= fields; at++) {
            if (field(key) == null) {
                return null;
            }
        }
        if (key.remaining() < Long.BYTES + Integer.BYTES) {
            return null;
        }
        key.getLong();
        if (key.getInt() != USER || field(key) == null) {
            return null;
        }
        final byte[] packed = field(key);
        if (packed == null) {
            return null;
        }
        final ByteBuffer principals = ByteBuffer.wrap(packed);
        final List<String> names = new ArrayList<>();
        while (principals.hasRemaining()) {
            final byte[] name = field(principals);
            if (name == null) {
                return null;
            }
            names.add(new String(name, StandardCharsets.UTF_8));
        }
        return names;
    }

    /** The next length-prefixed field, or {@code null} when the bytes left do not hold it. */
    private static byte @Nullable [] field(final ByteBuffer bytes) {
        if (bytes.remaining() < Integer.BYTES) {
            return null;
        }
        final int length = bytes.getInt();
        if (length < 0 || length > bytes.remaining()) {
            return null;
        }
        final byte[] field = new byte[length];
        bytes.get(field);
        return field;
    }
}
