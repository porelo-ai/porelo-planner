package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The task's signed form against fixed values computed apart from the planner and its callers. */
class PlannerSignatureTest {

    // Harm: a task's signature checked over other bytes than the task signed, so every task call
    // is refused, or one run's signature passes at the next.
    @Test
    void theTaskFormIsTheOneOfThePlannersVector() {
        final PlannerSignature.Request request =
                new PlannerSignature.Request(
                        "POST",
                        "/projects/walk357/states",
                        PlannerSignature.HOST,
                        "application/json",
                        "{\"moves\":[{\"issue\":\"porelo-planner#1\",\"to\":\"Implementing\"}]}"
                                .getBytes(StandardCharsets.UTF_8),
                        1_764_500_000L,
                        HexFormat.of().parseHex("101112131415161718191a1b1c1d1e1f"));
        final byte[] run = HexFormat.of().parseHex(TaskVector.RUN_HEX);
        final byte[] form = PlannerSignature.taskRequestBytes(request, run);
        assertThat(HexFormat.of().formatHex(form)).as("the form").isEqualTo(TaskVector.FORM_HEX);
        assertThat(TaskVector.FORM_HEX)
                .as("the run's plain SHA-256 closes the form")
                .endsWith(HexFormat.of().formatHex(PlannerSignature.sha256(run)));
        assertThat(
                        catchThrowableOfType(
                                IllegalArgumentException.class,
                                () -> PlannerSignature.taskRequestBytes(request, new byte[31])))
                .as("a run of another length")
                .isNotNull();
    }

    // Harm: a header read loosely lets one signature stand under two spellings, and a task's
    // armored signature not taken as ssh-keygen writes it.
    @Test
    void headersAreReadAndWrittenInTheirOneCanonicalForm() {
        final byte[] blob = new byte[40];
        System.arraycopy("SSHSIG".getBytes(StandardCharsets.US_ASCII), 0, blob, 0, 6);
        final String armored =
                "-----BEGIN SSH SIGNATURE-----\n"
                        + java.util.Base64.getMimeEncoder().encodeToString(blob)
                        + "\n-----END SSH SIGNATURE-----\n";
        final String task = PlannerSignature.taskHeader(5L, count(0, 16), armored);
        final PlannerSignature.Signed read = PlannerSignature.readTaskHeader(task);
        assertThat(read).as("the task's header read").isNotNull();
        assertThat(read.signature()).as("the SSHSIG blob").isEqualTo(blob);
        assertThatThrownBy(() -> PlannerSignature.taskHeader(5L, count(0, 16), "echo marker"))
                .as("no armored signature")
                .isInstanceOf(IllegalArgumentException.class);
        final String notSshsig =
                "-----BEGIN SSH SIGNATURE-----\n"
                        + java.util.Base64.getMimeEncoder().encodeToString(new byte[40])
                        + "\n-----END SSH SIGNATURE-----\n";
        assertThatThrownBy(() -> PlannerSignature.taskHeader(5L, count(0, 16), notSshsig))
                .as("an armor that holds no SSHSIG")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no SSHSIG");

        assertThat(
                        PlannerSignature.header(
                                PlannerSignature.TASK_REQUEST,
                                read.time(),
                                read.nonce(),
                                read.signature()))
                .as("written again")
                .isEqualTo(task);
        assertThat(PlannerSignature.readTaskHeader(task.replace("t=5;", "t=05;")))
                .as("a time with a leading zero")
                .isNull();
        final String head =
                "porelo-service-planner-task-request-1;t=5;n="
                        + PlannerSignature.base64(count(0, 16));
        assertThat(
                        PlannerSignature.readTaskHeader(
                                head.replace("t=5", "t=1764000000000")
                                        + ";s="
                                        + PlannerSignature.base64(blob)))
                .as("a time of thirteen digits")
                .isNull();
        assertThat(
                        PlannerSignature.readTaskHeader(
                                head + ";s=" + PlannerSignature.base64(new byte[40])))
                .as("a task's blob without the SSHSIG magic")
                .isNull();
        final byte[] tooLarge = new byte[PlannerSignature.MOST_SIGNATURE + 1];
        System.arraycopy(blob, 0, tooLarge, 0, 6);
        final byte[] largest = new byte[PlannerSignature.MOST_SIGNATURE];
        System.arraycopy(blob, 0, largest, 0, 6);
        assertThat(PlannerSignature.readTaskHeader(head + ";s=" + PlannerSignature.base64(largest)))
                .as("a task's blob of the most bytes")
                .isNotNull();
        assertThat(
                        PlannerSignature.readTaskHeader(
                                head + ";s=" + PlannerSignature.base64(tooLarge)))
                .as("a task's blob over the most bytes")
                .isNull();
        final String blobText = PlannerSignature.base64(blob);
        assertThat(
                        PlannerSignature.readTaskHeader(
                                head + ";s=" + blobText.substring(0, blobText.length() - 1) + "B"))
                .as("a task's blob in a non-canonical spelling")
                .isNull();
    }

    private static byte[] count(final int first, final int bytes) {
        final byte[] counted = new byte[bytes];
        for (int at = 0; at < bytes; at++) {
            counted[at] = (byte) (first + at);
        }
        return counted;
    }
}
