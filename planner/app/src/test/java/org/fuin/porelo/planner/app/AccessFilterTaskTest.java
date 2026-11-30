package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A task's call in the task form, judged by a stand-in for Porelo's verifier. */
class AccessFilterTaskTest {

    private static final String BOARD = "{\"board\":1}";

    private AccessToken token;

    private JsonNode vector;

    private JsonNode sent;

    private long time;

    private byte[] nonce;

    /** What the stand-in was asked, and what it answers. */
    private final List<String> asked = new ArrayList<>();

    private final List<byte[]> forms = new ArrayList<>();

    private TaskVerifier.Verdict verdict;

    private AccessFilter filter;

    @BeforeEach
    void read() throws IOException, ReflectiveOperationException {
        vector = TaskVectors.vector();
        token = TaskVectors.token(vector.get("plannerToken").asString());
        sent = vector.get("request");
        time = Long.parseLong(sent.get("time").asString());
        nonce = HexFormat.of().parseHex(sent.get("nonceHex").asString());
        verdict = new TaskVerifier.Certified(new TaskPrincipal("walk357", "coord"));
        filter =
                new AccessFilter(
                        token,
                        Clock.fixed(Instant.ofEpochSecond(time), ZoneOffset.UTC),
                        (project, form, signature) -> {
                            asked.add(project);
                            forms.add(form);
                            assertThat(signature)
                                    .isEqualTo(
                                            Base64.getUrlDecoder()
                                                    .decode(vector.get("sshsigB64url").asString()));
                            return verdict;
                        },
                        AgentOperations.described());
    }

    /** What the filter handed on: each body and the caller it named. */
    private static final class Chain implements FilterChain {

        private final List<String> bodies = new ArrayList<>();

        private final List<Caller> callers = new ArrayList<>();

        @Override
        public void doFilter(final ServletRequest request, final ServletResponse response)
                throws IOException {
            bodies.add(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            callers.add(AccessFilter.caller((HttpServletRequest) request));
            final HttpServletResponse answer = (HttpServletResponse) response;
            answer.setStatus(200);
            answer.setContentType("application/json");
            answer.getOutputStream().write(BOARD.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String header() {
        final String line = vector.get("header").asString();
        return line.substring(line.indexOf(": ") + 2);
    }

    /** The vector's request, to the method and target given, with the vector's header. */
    private MockHttpServletRequest request(final String method, final String target) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, target);
        request.addHeader("Host", sent.get("host").asString());
        request.addHeader("Content-Type", sent.get("contentType").asString());
        request.setContent(sent.get("body").asString().getBytes(StandardCharsets.UTF_8));
        request.addHeader(TaskSignature.HEADER, header());
        return request;
    }

    private MockHttpServletRequest vectorRequest() {
        return request(sent.get("method").asString(), sent.get("target").asString());
    }

    private static JsonNode problem(final MockHttpServletResponse response) throws Exception {
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        return JsonMapper.builder().build().readTree(response.getContentAsByteArray());
    }

    @Test
    void theVectorsCallIsHandedOnNamingItsTaskAndItsAnswerIsProvenUnderTheToken() throws Exception {
        // Harm: a certified task could not call, its writes would name no caller, or porelo-mcp
        // could not tell the planner's answer from a stranger's.
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(vectorRequest(), response, chain);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.bodies).containsExactly(sent.get("body").asString());
        assertThat(chain.callers).containsExactly(new Caller("task:walk357:coord"));
        assertThat(asked).as("the project judged for").containsExactly("walk357");
        assertThat(HexFormat.of().formatHex(forms.getFirst()))
                .as("the bytes judged")
                .isEqualTo(vector.get("formHex").asString());
        assertThat(response.getHeader(Signing.ANSWER_HEADER))
                .isEqualTo(
                        Signing.answer(
                                token.text(), nonce, 200, BOARD.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aSignatureTheVerifierRefusesAnswersNotCertifiedWithItsReason() throws Exception {
        // Harm: an uncertified key would write the board, or the task's agent would not learn why.
        verdict = new TaskVerifier.Refused("certificate has expired");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(vectorRequest(), response, chain);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.bodies).as("nothing handed on").isEmpty();
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo(TaskSignature.REQUEST);
        assertThat(response.getHeader(Signing.ANSWER_HEADER)).isNull();
        final JsonNode problem = problem(response);
        assertThat(problem.get("type").asString()).isEqualTo("urn:porelo-planner:NotCertified");
        assertThat(problem.get("status").asInt()).isEqualTo(401);
        assertThat(problem.at("/parameters/reason").asString())
                .isEqualTo("certificate has expired");
        assertThat(problem.at("/parameters/project").asString()).isEqualTo("walk357");
    }

    @Test
    void anOperationNotForAgentsIsRefusedBeforeItsBodyIsReadOrItsSignatureJudged()
            throws Exception {
        // Harm: a task could save the window's moves or name a repository as the person.
        final MockHttpServletRequest request = request("POST", "/projects/walk357/moves");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(problem(response).get("type").asString())
                .isEqualTo("urn:porelo-planner:NotForAgents");
        assertThat(chain.bodies).isEmpty();
        assertThat(asked).as("Porelo never asked").isEmpty();
        assertThat(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .as("the body left unread")
                .isEqualTo(sent.get("body").asString());
    }

    @Test
    void aCertificateOfAnotherProjectThanThePathsIsNotCertifiedWithoutAskingPorelo()
            throws Exception {
        // Harm: a task of one project would write the board of another.
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(request("POST", "/projects/other/states"), response, chain);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(problem(response).get("type").asString())
                .isEqualTo("urn:porelo-planner:NotCertified");
        assertThat(asked).isEmpty();
        assertThat(chain.bodies).isEmpty();
    }

    @Test
    void aSignatureWithoutACertificateIsNotCertifiedWithoutAskingPorelo() throws Exception {
        // Harm: a plain key would be judged for a project nothing proves it belongs to.
        final MockHttpServletRequest request = vectorRequest();
        request.removeHeader(TaskSignature.HEADER);
        request.addHeader(
                TaskSignature.HEADER,
                header().replace(
                                vector.get("sshsigB64url").asString(),
                                vector.at("/negative/plainKeySshsigB64url").asString()));
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new Chain());
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(problem(response).get("type").asString())
                .isEqualTo("urn:porelo-planner:NotCertified");
        assertThat(asked).isEmpty();
    }

    @Test
    void theDescriptionIsJudgedForTheCertificatesProject() throws Exception {
        // Harm: a task could not read the description its tools are made from, whose path names
        // no project.
        final MockHttpServletRequest request = request("GET", "/openapi");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(asked).containsExactly("walk357");
        assertThat(chain.callers).containsExactly(new Caller("task:walk357:coord"));
    }

    @Test
    void bothFormsOrTwoTaskSignaturesAreRefusedEmpty() throws Exception {
        // Harm: a request read under two forms could pass by the weaker one, or by either of two.
        final MockHttpServletRequest both = vectorRequest();
        both.addHeader(Signing.HEADER, "porelo-planner-request-1;t=1;n=x;s=y");
        final MockHttpServletRequest two = vectorRequest();
        two.addHeader(TaskSignature.HEADER, header());
        final MockHttpServletRequest bearer = vectorRequest();
        bearer.addHeader("Authorization", "Bearer x");
        for (final MockHttpServletRequest request : List.of(both, two, bearer)) {
            final MockHttpServletResponse response = new MockHttpServletResponse();
            final Chain chain = new Chain();
            filter.doFilter(request, response, chain);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentLength()).isZero();
            assertThat(chain.bodies).isEmpty();
        }
        assertThat(asked).isEmpty();
    }

    @Test
    void aLateOrMalformedTaskSignatureIsRefusedEmptyWithoutAskingPorelo() throws Exception {
        // Harm: a caught task request could be sent again later, and each costs a run of Porelo.
        final MockHttpServletRequest late = vectorRequest();
        late.removeHeader(TaskSignature.HEADER);
        late.addHeader(
                TaskSignature.HEADER,
                header().replace(
                                ";t=" + time + ";",
                                ";t=" + (time - AccessFilter.WINDOW - 1) + ";"));
        final MockHttpServletRequest malformed = vectorRequest();
        malformed.removeHeader(TaskSignature.HEADER);
        malformed.addHeader(TaskSignature.HEADER, header() + "=");
        for (final MockHttpServletRequest request : List.of(late, malformed)) {
            final MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, new Chain());
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentLength()).isZero();
        }
        assertThat(asked).isEmpty();
    }

    @Test
    void aTaskRequestSentAgainIsRefused() throws Exception {
        // Harm: a caught task move would be carried out a second time.
        filter.doFilter(vectorRequest(), new MockHttpServletResponse(), new Chain());
        final MockHttpServletResponse again = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(vectorRequest(), again, chain);
        assertThat(again.getStatus()).isEqualTo(401);
        assertThat(chain.bodies).isEmpty();
    }

    @Test
    void aWindowsCallNamesNoCaller() throws Exception {
        // Harm: the person's own writes would be named as a task's.
        final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health");
        request.addHeader("Host", "127.0.0.1:4711");
        request.addHeader(
                Signing.HEADER,
                Signing.header(
                        token.text(),
                        "GET",
                        "/health",
                        "127.0.0.1:4711",
                        "",
                        new byte[0],
                        time,
                        Signing.nonce()));
        final Chain chain = new Chain();
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.callers).containsExactly(Caller.WINDOW);
    }

    @Test
    void aTaskCallBeyondTheVerificationsInFlightIsBusyAtOnceWhileTheWindowGoesOn()
            throws Exception {
        // Harm: any local process can mint a certificate of its own and make the planner start
        // one Porelo per request, unbounded, starving the window's calls of their threads.
        final CountDownLatch entered = new CountDownLatch(AccessFilter.MOST_VERIFICATIONS);
        final CountDownLatch release = new CountDownLatch(1);
        final AccessFilter blocked =
                new AccessFilter(
                        token,
                        Clock.fixed(Instant.ofEpochSecond(time), ZoneOffset.UTC),
                        (project, form, signature) -> {
                            entered.countDown();
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return verdict;
                        },
                        AgentOperations.described());
        final List<CompletableFuture<Integer>> inFlight = new ArrayList<>();
        try {
            for (int at = 0; at < AccessFilter.MOST_VERIFICATIONS; at++) {
                inFlight.add(call(blocked, vectorRequest()));
            }
            assertThat(entered.await(10, TimeUnit.SECONDS))
                    .as("every verification in flight")
                    .isTrue();

            final MockHttpServletRequest beyond = vectorRequest();
            final MockHttpServletResponse busy = new MockHttpServletResponse();
            final CompletableFuture<Void> answered =
                    CompletableFuture.runAsync(
                            () -> {
                                try {
                                    blocked.doFilter(beyond, busy, new Chain());
                                } catch (final Exception e) {
                                    throw new IllegalStateException(e);
                                }
                            });
            answered.get(5, TimeUnit.SECONDS);
            assertThat(busy.getStatus()).as("the call beyond them").isEqualTo(503);
            assertThat(busy.getHeader("Retry-After")).isEqualTo("1");
            assertThat(busy.getHeader(Signing.ANSWER_HEADER)).isNull();
            assertThat(problem(busy).get("type").asString())
                    .isEqualTo("urn:porelo-planner:VerifierBusy");

            final MockHttpServletRequest window = new MockHttpServletRequest("GET", "/health");
            window.addHeader("Host", "127.0.0.1:4711");
            window.addHeader(
                    Signing.HEADER,
                    Signing.header(
                            token.text(),
                            "GET",
                            "/health",
                            "127.0.0.1:4711",
                            "",
                            new byte[0],
                            time,
                            Signing.nonce()));
            final MockHttpServletResponse passed = new MockHttpServletResponse();
            blocked.doFilter(window, passed, new Chain());
            assertThat(passed.getStatus()).as("the window's call meanwhile").isEqualTo(200);
        } finally {
            release.countDown();
        }
        for (final CompletableFuture<Integer> call : inFlight) {
            assertThat(call.get(10, TimeUnit.SECONDS)).as("a call in flight ends").isNotZero();
        }
    }

    /** Runs one call through a filter on a thread of its own and answers its status. */
    private static CompletableFuture<Integer> call(
            final AccessFilter on, final MockHttpServletRequest request) {
        return CompletableFuture.supplyAsync(
                () -> {
                    final MockHttpServletResponse response = new MockHttpServletResponse();
                    try {
                        on.doFilter(request, response, new Chain());
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return response.getStatus();
                },
                command -> Thread.ofVirtual().start(command));
    }
}
