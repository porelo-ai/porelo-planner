package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** The task's principal read from the certificate inside the vector's real SSHSIG. */
class TaskCertificateTest {

    private static byte[] decoded(final String field) throws Exception {
        return Base64.getUrlDecoder().decode(TaskVectors.vector().at(field).asString());
    }

    @Test
    void theVectorsCertificateNamesItsOneTask() throws Exception {
        // Harm: a task whose certificate is not read is judged for no project, and GET /openapi,
        // whose path names none, could never be read by a task.
        assertThat(TaskCertificate.caller(decoded("/sshsigB64url")))
                .as("the vector's caller")
                .isEqualTo(new TaskPrincipal("walk357", "coord"));
    }

    @Test
    void aSignatureWithoutACertificateNamesNoCaller() throws Exception {
        // Harm: a plain key names no principal anyone certified; read as a caller it would be
        // judged against a project it never proved it belongs to.
        assertThat(TaskCertificate.caller(decoded("/negative/plainKeySshsigB64url")))
                .as("a plain key's signature")
                .isNull();
    }

    @Test
    void aCutOrChangedBlobNamesNoCaller() throws Exception {
        // Harm: a malformed blob read past its end would throw out of the filter as a fault, or
        // read a principal from bytes no certificate holds.
        final byte[] blob = decoded("/sshsigB64url");
        for (int length = 0; length < 200; length++) {
            assertThat(TaskCertificate.caller(Arrays.copyOf(blob, length)))
                    .as("the blob cut at %d bytes", length)
                    .isNull();
        }
        final byte[] version = blob.clone();
        version[9] = 2;
        assertThat(TaskCertificate.caller(version)).as("another SSHSIG version").isNull();
    }
}
