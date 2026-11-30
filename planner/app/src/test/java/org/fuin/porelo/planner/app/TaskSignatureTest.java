package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
    void theFormIsTheVectorsBytes() throws IOException, ReflectiveOperationException {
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
                                                                request.get("nonceHex").asString()),
                                                TaskVectors.token(
                                                        vector.get("plannerToken").asString()))))
                .as("the signed bytes")
                .isEqualTo(vector.get("formHex").asString());
        assertThat(TaskSignature.REQUEST).isEqualTo(vector.get("label").asString());
        assertThat(TaskSignature.NAMESPACE).isEqualTo(vector.get("namespace").asString());
    }

    @Test
    void theRunFieldIsTheVectorsDigestOfThePlannersToken()
            throws IOException, ReflectiveOperationException {
        // Harm: a run field the signer computes otherwise binds no signature to a run, or refuses
        // every task call after the planner's next start.
        final JsonNode vector = vector();
        assertThat(
                        HexFormat.of()
                                .formatHex(
                                        TaskVectors.token(vector.get("plannerToken").asString())
                                                .runDigest()))
                .isEqualTo(vector.get("runDigestHex").asString());
        assertThat(
                        HexFormat.of()
                                .formatHex(
                                        TaskVectors.token(
                                                        vector.at("/otherRun/plannerToken")
                                                                .asString())
                                                .runDigest()))
                .isEqualTo(vector.at("/otherRun/runDigestHex").asString());
    }

    @Test
    void anotherRunsTokenMakesAnotherForm() throws IOException, ReflectiveOperationException {
        // Harm: a request signed for a planner run that ended would pass a later run on the same
        // port within the time window, a replay its nonce cache no longer holds.
        final JsonNode vector = vector();
        final JsonNode request = vector.get("request");
        final byte[] body = request.get("body").asString().getBytes(StandardCharsets.UTF_8);
        final byte[] other =
                TaskSignature.form(
                        request.get("method").asString(),
                        request.get("target").asString(),
                        request.get("host").asString(),
                        request.get("contentType").asString(),
                        body,
                        Long.parseLong(request.get("time").asString()),
                        HexFormat.of().parseHex(request.get("nonceHex").asString()),
                        TaskVectors.token(vector.at("/otherRun/plannerToken").asString()));
        assertThat(HexFormat.of().formatHex(other))
                .isEqualTo(vector.at("/otherRun/formHex").asString())
                .isNotEqualTo(vector.get("formHex").asString());
    }

    @Test
    @Tag("linux")
    void aSignatureMadeForAnotherRunIsRefusedBySshKeygen(@TempDir final Path dir) throws Exception {
        // Harm: the planner hands Porelo the bytes of its own run; a signature made for another
        // run must fail there, or the run field binds nothing. ssh-keygen is what Porelo runs.
        final JsonNode vector = vector();
        final Path signers =
                Files.writeString(
                        dir.resolve("allowed_signers"),
                        vector.get("allowedSigners").asString() + "\n");
        final byte[] form = HexFormat.of().parseHex(vector.get("formHex").asString());
        assertThat(verify(dir, signers, form, vector.get("sshsigArmored").asString()))
                .as("the vector's own signature over its run's form")
                .isZero();
        final byte[] otherSignature =
                Base64.getUrlDecoder().decode(vector.at("/otherRun/sshsigB64url").asString());
        assertThat(verify(dir, signers, form, armored(otherSignature)))
                .as("another run's signature over this run's form")
                .isNotZero();
    }

    private static String armored(final byte[] blob) {
        return "-----BEGIN SSH SIGNATURE-----\n"
                + Base64.getMimeEncoder(70, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(blob)
                + "\n-----END SSH SIGNATURE-----\n";
    }

    private static int verify(
            final Path dir, final Path signers, final byte[] form, final String signature)
            throws IOException, InterruptedException {
        final Path sig = Files.writeString(dir.resolve("form.sig"), signature);
        final Process process =
                new ProcessBuilder(
                                "ssh-keygen",
                                "-Y",
                                "verify",
                                "-f",
                                signers.toString(),
                                "-I",
                                "task:walk357:coord",
                                "-n",
                                TaskSignature.NAMESPACE,
                                "-s",
                                sig.toString(),
                                "-Overify-time=" + vector().get("verifyTime").asString())
                        .redirectErrorStream(true)
                        .start();
        try (var in = process.getOutputStream()) {
            in.write(form);
        }
        process.getInputStream().readAllBytes();
        return process.waitFor();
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
