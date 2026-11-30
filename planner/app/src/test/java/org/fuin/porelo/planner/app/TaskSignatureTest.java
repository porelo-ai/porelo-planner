package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The task form against the vector a real task certificate signed, the one the agents' tool server
 * and Porelo's signer hold their own forms to.
 */
class TaskSignatureTest {

    private static JsonNode vector() throws IOException {
        try (InputStream in =
                TaskSignatureTest.class.getResourceAsStream("/task-request/vector.json")) {
            assertThat(in).as("the vector").isNotNull();
            return JsonMapper.builder().build().readTree(in);
        }
    }

    private static String headerValue(final JsonNode vector) {
        final String line = vector.get("header").asString();
        final String name = TaskSignature.HEADER + ": ";
        assertThat(line).as("the vector's header line").startsWith(name);
        return line.substring(name.length());
    }

    @Test
    void theFormIsTheVectorsBytes() throws IOException {
        // Harm: a planner that builds other bytes than the task's signer refuses every task call
        // as not certified, found only once a real task calls.
        final JsonNode vector = vector();
        final JsonNode request = vector.get("request");
        final byte[] body = request.get("body").asString().getBytes(StandardCharsets.UTF_8);
        assertThat(HexFormat.of().formatHex(CallSignature.sha256(body)))
                .as("the body's digest")
                .isEqualTo(request.get("bodySha256Hex").asString());
        assertThat(
                        HexFormat.of()
                                .formatHex(
                                        TaskSignature.form(
                                                request.get("method").asString(),
                                                request.get("target").asString(),
                                                request.get("host").asString(),
                                                request.get("contentType").asString(),
                                                body,
                                                Long.parseLong(request.get("time").asString()),
                                                HexFormat.of()
                                                        .parseHex(
                                                                request.get("nonceHex")
                                                                        .asString()))))
                .as("the signed bytes")
                .isEqualTo(vector.get("formHex").asString());
        assertThat(TaskSignature.REQUEST).isEqualTo(vector.get("label").asString());
        assertThat(TaskSignature.NAMESPACE).isEqualTo(vector.get("namespace").asString());
    }

    @Test
    void theHeaderReadsAsTheVectorsTimeNonceAndSignature() throws IOException {
        // Harm: a header read otherwise than the signer writes it is refused, or a signature cut on
        // reading is handed to Porelo and refused there with a misleading reason.
        final JsonNode vector = vector();
        final TaskSignature.Signed signed = TaskSignature.read(headerValue(vector));
        assertThat(signed).as("the vector's header is read").isNotNull();
        assertThat(signed.time())
                .isEqualTo(Long.parseLong(vector.get("request").get("time").asString()));
        assertThat(HexFormat.of().formatHex(signed.nonce()))
                .isEqualTo(vector.get("request").get("nonceHex").asString());
        assertThat(signed.signature())
                .isEqualTo(Base64.getUrlDecoder().decode(vector.get("sshsigB64url").asString()));
        assertThat(TaskSignature.header(signed.time(), signed.nonce(), signed.signature()))
                .as("the header written again")
                .isEqualTo(headerValue(vector));
    }

    @Test
    void aHeaderOfAnyOtherShapeIsNotRead() throws IOException {
        // Harm: a second spelling of one signature lets one signed request pass as a new one, and
        // the window's form read as a task's lets a stolen HMAC stand for a certified task.
        final String value = headerValue(vector());
        final String signature = value.substring(value.indexOf(";s=") + 3);
        assertThat(TaskSignature.read(value + "=")).as("padded").isNull();
        assertThat(TaskSignature.read(value.replace(";t=1764500000;", ";t=01764500000;")))
                .as("a leading zero")
                .isNull();
        assertThat(TaskSignature.read(value.replace("porelo-planner-task-request-1", "x")))
                .as("another label")
                .isNull();
        assertThat(
                        TaskSignature.read(
                                CallSignature.REQUEST
                                        + value.substring(TaskSignature.REQUEST.length())))
                .as("the window's label")
                .isNull();
        assertThat(TaskSignature.read(value.replace(signature, signature.replace('_', '/'))))
                .as("plain base64")
                .isNull();
        assertThat(
                        TaskSignature.read(
                                value.replace(
                                        signature,
                                        CallSignature.base64(
                                                "NOTSIG-anything"
                                                        .getBytes(StandardCharsets.US_ASCII)))))
                .as("no SSHSIG")
                .isNull();
        assertThat(
                        TaskSignature.read(
                                value.replace(signature, sshsig(TaskSignature.MOST_SIGNATURE))))
                .as("as long as a signature may be")
                .isNotNull();
        assertThat(
                        TaskSignature.read(
                                value.replace(signature, sshsig(TaskSignature.MOST_SIGNATURE + 1))))
                .as("too long")
                .isNull();
    }

    /** Bytes of the given length that open as an SSHSIG, in base64url. */
    private static String sshsig(final int bytes) {
        final byte[] made = new byte[bytes];
        final byte[] magic = "SSHSIG".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, made, 0, magic.length);
        return CallSignature.base64(made);
    }
}
