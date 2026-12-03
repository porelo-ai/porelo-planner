package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.catalina.Context;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccessThroughServerTest {

    private static final Path RUNTIME = create();

    @DynamicPropertySource
    static void runtimeDirectory(final DynamicPropertyRegistry registry) {
        registry.add("planner.runtime-directory", RUNTIME::toString);
        registry.add("planner.log.base", RUNTIME::toString);
    }

    @AfterAll
    static void deleteRuntimeDirectory() throws IOException {
        RuntimeDirectories.delete(RUNTIME);
    }

    /** Keeps server leftovers inside the build directory, where clean removes them. */
    @Test
    void theEmbeddedServerKeepsItsBaseAndDocumentRootUnderTarget(
            @Autowired final ServletWebServerApplicationContext application) throws IOException {
        // Harm: repeated test runs fill the system's temporary directory with server leftovers.
        final Path target = Path.of("target").toRealPath();
        final TomcatWebServer server = (TomcatWebServer) application.getWebServer();
        final Path base = server.getTomcat().getServer().getCatalinaBase().toPath().toRealPath();
        assertThat(base.startsWith(target))
                .as("Tomcat's base directory %s lies under %s", base, target)
                .isTrue();
        final Context context = (Context) server.getTomcat().getHost().findChild("");
        final Path docbase = Path.of(context.getDocBase()).toRealPath();
        assertThat(docbase.startsWith(target))
                .as("Tomcat's document base %s lies under %s", docbase, target)
                .isTrue();
    }

    @Test
    void aSignedCallReachesThePlannerAndItsAnswersProveThemselves() throws Exception {
        // Harm: the owner's window could not reach its planner, or could not tell an answer or an
        // error from a stranger's.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(RUNTIME);
        final HttpResponse<String> health =
                Signing.sign(address, "GET", "/health", null, null).send();
        assertThat(health.statusCode()).as("the status of a signed call").isEqualTo(200);
        final HttpResponse<String> unknown =
                Signing.sign(address, "GET", "/nothing-here", null, null).send();
        assertThat(unknown.statusCode())
                .as("the status of a signed call on an unknown path, its proof held by send")
                .isEqualTo(404);
    }

    @Test
    void aPercentEncodedReferenceReachesTheIdCheckDecodedThroughTheServer() throws Exception {
        // Harm: the server keeping or refusing the encoded '#', so no item a tracker keeps can be
        // opened, or one that is no id passing it.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(RUNTIME);
        final HttpResponse<String> taken =
                Signing.sign(address, "GET", "/projects/alpha/stories/porelo-store%237", null, null)
                        .send();
        assertThat(taken.statusCode())
                .as("a reference taken as an id, the project then unknown: %s", taken.body())
                .isEqualTo(404);
        assertThat(taken.body()).as("the refusal's type").contains("NoSuchProject");
        final HttpResponse<String> refused =
                Signing.sign(address, "GET", "/projects/alpha/issues/porelo-store%2307", null, null)
                        .send();
        assertThat(refused.statusCode())
                .as("a reference with a leading zero refused as no id: %s", refused.body())
                .isEqualTo(400);
        assertThat(refused.body()).as("the refusal's type").contains("InvalidName");
    }

    @Test
    void theProofOverTheServerNamesThePortItListensOn() throws Exception {
        // Harm: a proof bound to no port could be relayed by a process on another port.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(RUNTIME);
        assertThat(Signing.askProof(address.port(), address.token()))
                .as("the proof's answer for the port and token of the address file")
                .isEqualTo("200 proven");
    }

    @Test
    void aCallWithoutASignatureIsRefusedOnAnyPathBeforeAnythingAnswers() throws Exception {
        // Harm: a stranger reaching an operation; the check must sit ahead of everything,
        // unknown paths included, and a bearer with the right token counts for nothing.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(RUNTIME);
        assertRefused(call("/health", null, "application/json"), "no signature on a known path");
        assertRefused(
                call("/nothing-here", null, "text/event-stream"),
                "no signature on an unknown path");
        assertRefused(
                call("/health", "Bearer " + address.token(), "application/json"),
                "the right token as a bearer");
    }

    @Test
    void theServerLogsACallThatProvedItselfAndNoOther() throws Exception {
        // Harm: the log filter not reached or placed ahead of the check, so no call has its line,
        // or a stranger's call writes one.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(RUNTIME);
        final Logger logger = (Logger) LoggerFactory.getLogger(CallLog.class);
        final List<String> lines = new CopyOnWriteArrayList<>();
        final AppenderBase<ILoggingEvent> kept =
                new AppenderBase<>() {
                    @Override
                    protected void append(final ILoggingEvent event) {
                        lines.add(event.getFormattedMessage());
                    }
                };
        kept.start();
        logger.addAppender(kept);
        try {
            call("/projects/alpha/stories", null, "application/json");
            Signing.sign(address, "GET", "/health", null, null).send();
            // The line is written once the answer is, which may reach the caller first.
            for (int tries = 0; lines.isEmpty() && tries < 500; tries++) {
                Thread.sleep(10);
            }
        } finally {
            logger.detachAppender(kept);
        }

        assertThat(lines).singleElement().asString().startsWith("Call GET /health answered 200: ");
    }

    private static void assertRefused(final HttpResponse<String> answer, final String what) {
        assertThat(answer.statusCode()).as("the status with %s", what).isEqualTo(401);
        assertThat(answer.headers().firstValue("WWW-Authenticate"))
                .as("the challenge with %s", what)
                .hasValue("porelo-planner-request-1");
        assertThat(answer.body()).as("the body with %s, which must say nothing", what).isEmpty();
        assertThat(answer.headers().firstValue("Access-Control-Allow-Origin"))
                .as("a CORS header with %s", what)
                .isEmpty();
    }

    private static HttpResponse<String> call(
            final String path, final @Nullable String authorization, final String accept)
            throws IOException, InterruptedException {
        final int port = RuntimeDirectories.read(RUNTIME).port();
        final HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Accept", accept)
                        .header("Origin", "http://example.org");
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
