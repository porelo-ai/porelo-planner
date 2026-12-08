package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The signed forms against fixed values computed apart from the planner, the window and the agents'
 * tool server; the window's tests hold its own forms to the same values.
 */
class PlannerSignatureTest {

    private static final String TOKEN = "tOkEn-0123456789_abcdefghijklmnopqrstuvwxyz";

    private static final String TOOL_TOKEN = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    // Harm: a planner and a window that sign differently refuse each other, and a form that drifts
    // on one side alone is found only on the person's computer.
    @Test
    void theRequestAnswerAndProofFormsAreTheOnesTheWindowSigns() {
        final PlannerSignature.Request request =
                new PlannerSignature.Request(
                        "POST",
                        "/projects/demo/ideas?x=1",
                        "127.0.0.1:4711",
                        "application/json; charset=utf-8",
                        "{\"idea\":\"x\"}".getBytes(StandardCharsets.UTF_8),
                        1_800_000_000L,
                        count(0, 16));
        assertThat(PlannerSignature.base64(PlannerSignature.requestMac(TOKEN, request)))
                .as("the request's HMAC")
                .isEqualTo("4Vur7C18Dz3uxlbrMbxTrL7VIRRQBCRjx-CBrJxuzaE");
        assertThat(
                        PlannerSignature.base64(
                                PlannerSignature.answerMac(
                                        TOKEN,
                                        count(0, 16),
                                        201,
                                        "{\"id\":\"ST1\"}".getBytes(StandardCharsets.UTF_8))))
                .as("the answer's HMAC")
                .isEqualTo("nP2ZBcDt4afnTDrHz8reZCBadY-KOUD1Lkjil65U2Cc");
        assertThat(
                        PlannerSignature.base64(
                                PlannerSignature.answerMac(TOKEN, count(0, 16), 200, null)))
                .as("the stream opening's HMAC")
                .isEqualTo("w3qfSAGgHu79JuGttleQ9q8npIjDKswo5wYO4D-LIZw");
        assertThat(PlannerSignature.proof(TOKEN, 4711, count(0, 32)))
                .as("the proof")
                .isEqualTo("oODykTsTVjhY8BiPkAiMsEQ9--YGs0x_nHExTNHyrXk");
    }

    // Harm: the agents' tool server signs by these same values; a field moved on either side makes
    // every agent call fail on the person's computer alone.
    @Test
    void theFormsAreTheOnesTheAgentsToolServerSigns() {
        final byte[] nonce = count(100, 16);
        final PlannerSignature.Request request =
                new PlannerSignature.Request(
                        "POST",
                        "/projects/p/moves?x=1",
                        "127.0.0.1:41234",
                        "application/json",
                        "{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                        1_764_000_000L,
                        nonce);
        assertThat(PlannerSignature.requestHeader(TOOL_TOKEN, request))
                .as("the request's header")
                .isEqualTo(
                        "porelo-planner-request-1;t=1764000000;n=ZGVmZ2hpamtsbW5vcHFycw;"
                                + "s=mzk3aNeJvNxWu2bLGrFJnBzwo-0Hizqcanwo41mhO_c");
        final byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        final String answer =
                "porelo-planner-answer-1;s=C4oEI-9hOCKwI6pKOnvr0qt-xkx0KVZg0J0M6_yIcU8";
        assertThat(PlannerSignature.answerHeader(TOOL_TOKEN, nonce, 200, body))
                .as("the answer's header")
                .isEqualTo(answer);
        assertThat(PlannerSignature.proof(TOOL_TOKEN, 41_234, count(200, 32)))
                .as("the proof")
                .isEqualTo("i_GGT6A769tJy81GkQoj2SAFmcJafS8Wu8ik66-BsOA");

        assertThat(PlannerSignature.answerValid(TOOL_TOKEN, nonce, 200, body, List.of(answer)))
                .as("the planner's answer")
                .isTrue();
        assertThat(PlannerSignature.answerValid(TOOL_TOKEN, nonce, 201, body, List.of(answer)))
                .as("another status")
                .isFalse();
        assertThat(
                        PlannerSignature.answerValid(
                                TOOL_TOKEN, nonce, 200, body, List.of(answer, answer)))
                .as("two headers")
                .isFalse();
        assertThat(PlannerSignature.answerValid(TOOL_TOKEN, nonce, 200, body, List.of()))
                .as("no header")
                .isFalse();
        assertThat(
                        PlannerSignature.proofValid(
                                TOOL_TOKEN,
                                41_234,
                                count(200, 32),
                                "i_GGT6A769tJy81GkQoj2SAFmcJafS8Wu8ik66-BsOA"))
                .as("the proof")
                .isTrue();
        assertThat(PlannerSignature.proofValid(TOOL_TOKEN, 41_235, count(200, 32), null))
                .as("no proof")
                .isFalse();
        assertThat(
                        PlannerSignature.proofValid(
                                TOOL_TOKEN,
                                41_235,
                                count(200, 32),
                                "i_GGT6A769tJy81GkQoj2SAFmcJafS8Wu8ik66-BsOA"))
                .as("the proof of another port")
                .isFalse();
    }

    // Harm: a task's signature checked over other bytes than the task signed, so every task call
    // is refused, or one run's signature passes at the next.
    @Test
    void theTaskFormIsTheOneOfThePlannersVector() {
        final PlannerSignature.Request request =
                new PlannerSignature.Request(
                        "POST",
                        "/projects/walk357/states",
                        PlannerClient.HOST,
                        "application/json",
                        "{\"moves\":[{\"issue\":\"porelo-planner#1\",\"to\":\"Implementing\"}]}"
                                .getBytes(StandardCharsets.UTF_8),
                        1_764_500_000L,
                        HexFormat.of().parseHex("101112131415161718191a1b1c1d1e1f"));
        final byte[] run = HexFormat.of().parseHex(VectorToken.RUN_HEX);
        final byte[] form = PlannerSignature.taskRequestBytes(request, run);
        assertThat(HexFormat.of().formatHex(form)).as("the form").isEqualTo(VectorToken.FORM_HEX);
        assertThat(VectorToken.FORM_HEX)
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
        final String header =
                "porelo-planner-request-1;t=1764000000;n=ZGVmZ2hpamtsbW5vcHFycw;"
                        + "s=mzk3aNeJvNxWu2bLGrFJnBzwo-0Hizqcanwo41mhO_c";
        final PlannerSignature.Signed signed = PlannerSignature.readRequestHeader(header);
        assertThat(signed).as("the header read").isNotNull();
        assertThat(
                        PlannerSignature.header(
                                PlannerSignature.REQUEST,
                                signed.time(),
                                signed.nonce(),
                                signed.signature()))
                .as("written again")
                .isEqualTo(header);
        assertThat(
                        PlannerSignature.readRequestHeader(
                                header.replace("t=1764000000", "t=01764000000")))
                .as("a time with a leading zero")
                .isNull();
        assertThat(PlannerSignature.readRequestHeader(header.replace("ycw;", "ycx;")))
                .as("a nonce in a non-canonical spelling")
                .isNull();
        assertThat(PlannerSignature.readTaskHeader(header))
                .as("a token's header as a task's")
                .isNull();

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

        final String head =
                "porelo-service-planner-task-request-1;t=5;n="
                        + PlannerSignature.base64(count(0, 16));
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
        assertThat(PlannerSignature.readRequestHeader(header.replace("O_c", "O_d")))
                .as("a MAC in a non-canonical spelling")
                .isNull();
        assertThat(
                        PlannerSignature.readRequestHeader(
                                header.replace("t=1764000000", "t=1764000000000")))
                .as("a time of thirteen digits")
                .isNull();
        assertThat(
                        PlannerSignature.readRequestHeader(
                                header.replace("t=1764000000", "t=176400000000")))
                .as("a time of twelve digits")
                .isNotNull();
    }

    private static byte[] count(final int first, final int bytes) {
        final byte[] counted = new byte[bytes];
        for (int at = 0; at < bytes; at++) {
            counted[at] = (byte) (first + at);
        }
        return counted;
    }
}
