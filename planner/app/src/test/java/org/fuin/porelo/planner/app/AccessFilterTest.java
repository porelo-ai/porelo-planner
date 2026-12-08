package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AccessFilterTest {

    private static final long NOW = 1_800_000_000L;

    private static final String JSON_TYPE = "application/json; charset=utf-8";

    private static final String BODY = "{\"idea\":\"a private idea\"}";

    private static final String BOARD = "{\"board\":1}";

    private static final byte[] RUN = new byte[32];

    private final AccessFilter filter =
            new AccessFilter(
                    PlannerRun.of(RUN), Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));

    private final Logger logger = (Logger) LoggerFactory.getLogger(AccessFilter.class);

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void listen() {
        lines.start();
        logger.addAppender(lines);
    }

    @AfterEach
    void close() {
        logger.detachAppender(lines);
    }

    /** What the filter handed on, if anything: the body each request the chain saw carried. */
    private static final class Chain implements FilterChain {

        private final List<String> bodies = new ArrayList<>();

        private final Consumer<HttpServletResponse> answer;

        Chain(final Consumer<HttpServletResponse> answer) {
            this.answer = answer;
        }

        Chain() {
            this(response -> {});
        }

        @Override
        public void doFilter(final ServletRequest request, final ServletResponse response)
                throws IOException {
            bodies.add(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            answer.accept((HttpServletResponse) response);
        }
    }

    @Test
    void aCallOverThePersonsSocketIsHandedOnWithItsBodyAsThePersons() throws Exception {
        // Harm: the person's own programs could not reach their planner, or their call counted as
        // anyone's but the person's.
        final MockHttpServletRequest request = person("POST", "/projects/p/ideas", BODY);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain(AccessFilterTest::answerBoard);
        filter.doFilter(request, response, chain);
        assertThat(chain.bodies).as("the body the controller read").containsExactly(BODY);
        assertThat(response.getStatus()).as("the status").isEqualTo(200);
        assertThat(response.getContentAsString()).as("the board").isEqualTo(BOARD);
        assertThat(AccessFilter.caller(request)).as("the caller").isEqualTo(Caller.WINDOW);
        assertThat(lines.list).as("the lines of a call let through").isEmpty();
    }

    @Test
    void aCallNoSocketMarkedIsRefusedAndHandedOnNowhere() throws Exception {
        // Harm: a request that came through no socket of the planner's, such as a connector added
        // by mistake, would count as the person's.
        final MockHttpServletRequest request = person("POST", "/projects/p/ideas", BODY);
        request.removeAttribute(PlannerSocket.ATTRIBUTE);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(request, response, chain);
        assertThat(chain.bodies).as("what was handed on").isEmpty();
        assertThat(response.getStatus()).as("the status").isEqualTo(401);
        assertThat(response.getContentAsByteArray()).as("the body").isEmpty();
        assertThat(lines.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .contains("A call that came through no socket of the planner's was refused");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "no signature",
                "a bearer",
                "the person's GET on a known path",
                "a POST on the run's path",
                "the run's path with a query"
            })
    void aCallOverTheTasksSocketWithoutATasksSignatureIsRefused(final String kind)
            throws Exception {
        // Harm: a program reaching the tasks' socket acting as the person.
        final MockHttpServletRequest request =
                switch (kind) {
                    case "a POST on the run's path" -> tasks("POST", "/run", null);
                    case "the run's path with a query" -> {
                        final MockHttpServletRequest run = tasks("GET", "/run", null);
                        run.setQueryString("a=1");
                        yield run;
                    }
                    case "the person's GET on a known path" -> tasks("GET", "/health", null);
                    default -> tasks("POST", "/projects/p/ideas", BODY);
                };
        if (kind.equals("a bearer")) {
            request.addHeader("Authorization", "Bearer person");
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain(AccessFilterTest::answerBoard);
        filter.doFilter(request, response, chain);
        assertRefused(response, chain, kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {"another host", "no host", "two hosts", "a bearer"})
    void theRunsPathOverTheTasksSocketHoldsTheSameHostAndNoAuthorizationAsEveryTaskCall(
            final String kind) throws Exception {
        // Harm: the one call that needs no signature is the one a page in a browser or a proxy
        // could still make, under a host name of its own or with a person's bearer.
        final MockHttpServletRequest request = tasks("GET", "/run", null);
        switch (kind) {
            case "another host" -> {
                request.removeHeader("Host");
                request.addHeader("Host", "evil.example");
            }
            case "no host" -> request.removeHeader("Host");
            case "two hosts" -> request.addHeader("Host", "localhost");
            default -> request.addHeader("Authorization", "Bearer person");
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain(AccessFilterTest::answerBoard);
        filter.doFilter(request, response, chain);
        assertRefused(response, chain, kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {"another host", "no host", "two hosts"})
    void aCallOverThePersonsSocketHoldsTheOneHostTheDescriptionTakes(final String kind)
            throws Exception {
        // Harm: a page in a browser reaching the person's socket through a name of its own, which
        // the description says no call sends.
        final MockHttpServletRequest request = person("GET", "/health", null);
        switch (kind) {
            case "another host" -> {
                request.removeHeader("Host");
                request.addHeader("Host", "evil.example");
            }
            case "no host" -> request.removeHeader("Host");
            default -> request.addHeader("Host", "localhost");
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain(AccessFilterTest::answerBoard);
        filter.doFilter(request, response, chain);
        assertRefused(response, chain, kind);
    }

    @Test
    void aSignedCallOfTwoContentTypesIsRefusedOverTheTasksSocket() throws Exception {
        // Harm: a call whose signed content type is one header and whose handled one is another.
        final MockHttpServletRequest request = tasks("POST", "/projects/p/ideas", BODY);
        request.addHeader(TaskSignature.HEADER, "porelo-service-planner-task-request-1 x");
        request.addHeader("Content-Type", JSON_TYPE);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();

        filter.doFilter(request, response, chain);

        assertRefused(response, chain, "two content types");
    }

    @Test
    void theRunsPathPassesOverTheTasksSocketWithoutASignature() throws Exception {
        // Harm: a task could not learn the run it must sign for, so none of its calls passes.
        final MockHttpServletRequest request = tasks("GET", "/run", null);
        final Chain chain = new Chain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.bodies).as("the run's request handed on").hasSize(1);
        assertThat(lines.list).as("the lines of the run's request").isEmpty();
    }

    @Test
    void aNonceIsForgottenOnlyOnceItsTimeIsRefusedAnyway() {
        // Harm: a set that kept every nonce grows for as long as the planner runs; one that forgot
        // too early lets a caught request through again.
        final SeenNonces seen = new SeenNonces(AccessFilter.WINDOW);
        assertThat(seen.first("a", NOW, NOW)).as("a new nonce").isTrue();
        assertThat(seen.first("a", NOW, NOW + AccessFilter.WINDOW))
                .as("the same nonce at the window's end, while its time still passes")
                .isFalse();
        assertThat(seen.first("b", NOW + AccessFilter.WINDOW + 1, NOW + AccessFilter.WINDOW + 1))
                .as("another nonce after the window")
                .isTrue();
        assertThat(seen.size()).as("the nonces kept once the first one's time is refused").isOne();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "POST /projects/p/tasks/analyze/events",
                "POST /projects/p/issues/I1/comments",
                "PUT /projects/p/issues/I1/text",
                "POST /projects/p/ideas/discussion",
                "POST /projects/p/ideas",
                "POST /projects/p/ideas/",
                "POST /projects/p/tasks/a/b/result",
                "POST /projects/p%2fother/issues",
                "PUT /projects/p/ideas",
                "PUT /projects/p/tasks/analyze/result",
                "GET /projects/p/issues"
            })
    void anOrdinaryBodyLargerThanGitHubsLongestTextIsRefusedWithoutBeingHeld(final String call)
            throws Exception {
        // Harm: a stranger's large, endless or chunked body held in memory before it is checked,
        // up to the bound of a stage's result on a request that never carries more than a text.
        final String method = call.substring(0, call.indexOf(' '));
        final String path = call.substring(call.indexOf(' ') + 1);
        final long most = 267264;
        final Counted declared = new Counted(most + 1);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final Chain chain = new Chain();
        filter.doFilter(withBody(person(method, path, BODY), declared, most + 1), response, chain);
        assertTooLarge(response, chain, "a declared length past the bound of " + call);
        assertThat(declared.read)
                .as("the bytes read of a declared length past the bound of %s", call)
                .isZero();

        lines.list.clear();
        final Counted endless = new Counted(Long.MAX_VALUE);
        final MockHttpServletResponse chunked = new MockHttpServletResponse();
        final Chain chunkedChain = new Chain();
        filter.doFilter(withBody(person(method, path, BODY), endless, -1), chunked, chunkedChain);
        assertTooLarge(chunked, chunkedChain, "an endless body without a length on " + call);
        assertThat(endless.read)
                .as("the bytes read of an endless body on %s", call)
                .isEqualTo(most + 1);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "POST /projects/p/issues/I1/comments",
                "PUT /projects/p/issues/I1/text",
                "PUT /projects/p/stories/S1/text"
            })
    void theLargestTextGitHubTakesPassesWithItsJsonEnvelope(final String call) throws Exception {
        // Harm: a comment or an edit GitHub takes, refused by the access filter
        // before its parser sees it.
        final String method = call.substring(0, call.indexOf(' '));
        final String path = call.substring(call.indexOf(' ') + 1);
        // A title of 256 and a body of 65536 characters, each one in its longest UTF-8 form.
        final String largest = new String(Character.toChars(0x1F600));
        final String body =
                "{\"title\":\""
                        + largest.repeat(256)
                        + "\",\"body\":\""
                        + largest.repeat(65536)
                        + "\",\"revision\":\"r1\"}";
        final Chain chain = new Chain();
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(person(method, path, body), response, chain);
        assertThat(response.getStatus()).as("the status of %s", call).isEqualTo(200);
        assertThat(chain.bodies).as("the body handed on for %s", call).containsExactly(body);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "POST /projects/p/stories 1048576",
                "POST /projects/p/issues 1048576",
                "POST /projects/p/tasks/analyze/result 1052672",
                "POST /projects/p/issues/I1/comments 267264",
                "PUT /projects/p/issues/I1/text 267264",
                "PUT /projects/p/stories/S1/text 267264"
            })
    void aBodyPassesAtItsOperationsBoundAndIsRefusedOneByteBeyond(final String call)
            throws Exception {
        // Harm: the signing filter refuses a hand-in, a comment or an edit a forge accepts before
        // the parser sees it, or takes a body larger than its operation can carry.
        final String[] parts = call.split(" ");
        final String method = parts[0];
        final String path = parts[1];
        // Two bytes each, filling the bound exactly.
        final String body = "é".repeat(Integer.parseInt(parts[2]) / 2);
        for (final boolean declared : List.of(true, false)) {
            final Chain accepted = new Chain();
            filter.doFilter(
                    length(person(method, path, body), declared),
                    new MockHttpServletResponse(),
                    accepted);
            assertThat(accepted.bodies)
                    .as("the full body of %s, declared length %s", call, declared)
                    .containsExactly(body);
            final Chain rejected = new Chain();
            final MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(length(person(method, path, body + " "), declared), response, rejected);
            assertTooLarge(response, rejected, "one byte beyond the bound of " + call);
            lines.list.clear();
        }
    }

    private static HttpServletRequestWrapper length(
            final MockHttpServletRequest request, final boolean declared) {
        return new HttpServletRequestWrapper(request) {
            @Override
            public long getContentLengthLong() {
                return declared ? super.getContentLengthLong() : -1;
            }

            @Override
            public int getContentLength() {
                return declared ? super.getContentLength() : -1;
            }
        };
    }

    @Test
    void anAsyncOrErrorDispatchPassesOnlyAfterTheRequestWasVerifiedAndIsNotVerifiedAgain()
            throws Exception {
        // Harm: a dispatch the filter let through unchecked is a way around it; one it checked
        // again would refuse the changes stream and an error status.
        for (final DispatcherType type : List.of(DispatcherType.ASYNC, DispatcherType.ERROR)) {
            final MockHttpServletRequest bare = tasks("GET", "/projects/p/events", null);
            bare.setDispatcherType(type);
            final MockHttpServletResponse refused = new MockHttpServletResponse();
            final Chain bareChain = new Chain();
            filter.doFilter(bare, refused, bareChain);
            assertRefused(refused, bareChain, "a bare " + type + " dispatch");
            lines.list.clear();
        }

        final MockHttpServletRequest request = person("GET", "/projects/p/events", null);
        filter.doFilter(request, new MockHttpServletResponse(), new Chain());
        final Chain async = new Chain();
        request.setDispatcherType(DispatcherType.ASYNC);
        filter.doFilter(request, new MockHttpServletResponse(), async);
        assertThat(async.bodies).as("the async dispatch handed on").hasSize(1);

        final MockHttpServletResponse error = new MockHttpServletResponse();
        error.setStatus(500);
        request.setDispatcherType(DispatcherType.ERROR);
        final Chain errorChain = new Chain(AccessFilterTest::answerBoard);
        filter.doFilter(request, error, errorChain);
        assertThat(errorChain.bodies).as("the error dispatch handed on").hasSize(1);
        assertThat(lines.list).as("the lines of the dispatches of a verified request").isEmpty();
    }

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private void assertRefused(
            final MockHttpServletResponse response, final Chain chain, final String kind) {
        assertThat(chain.bodies).as("what was handed on with %s", kind).isEmpty();
        assertThat(response.getStatus()).as("the status with %s", kind).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate"))
                .as("the challenge with %s", kind)
                .isEqualTo("porelo-service-planner-task-request-1");
        assertThat(response.getContentAsByteArray())
                .as("the body with %s, which must say nothing", kind)
                .isEmpty();
        assertThat(lines.list)
                .as("the lines with %s", kind)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("A call without a valid signature was refused");
    }

    private void assertTooLarge(
            final MockHttpServletResponse response, final Chain chain, final String kind) {
        assertThat(chain.bodies).as("what was handed on with %s", kind).isEmpty();
        assertThat(response.getStatus()).as("the status with %s", kind).isEqualTo(401);
        assertThat(response.getContentAsByteArray())
                .as("the body with %s, which must say nothing", kind)
                .isEmpty();
        assertThat(lines.list)
                .as("the lines with %s", kind)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly(
                        "A call whose body is larger than its operation takes was refused");
    }

    /** A request that came through the person's socket. */
    private static MockHttpServletRequest person(
            final String method, final String target, final @Nullable String body) {
        return marked(PlannerSocket.PLANNER, method, target, body);
    }

    /** A request that came through the tasks' socket, without a signature. */
    private static MockHttpServletRequest tasks(
            final String method, final String target, final @Nullable String body) {
        return marked(PlannerSocket.TASKS, method, target, body);
    }

    private static MockHttpServletRequest marked(
            final PlannerSocket socket,
            final String method,
            final String target,
            final @Nullable String body) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, target);
        request.addHeader("Host", "localhost");
        if (body != null) {
            request.addHeader("Content-Type", JSON_TYPE);
            request.setContent(bytes(body));
        }
        request.setAttribute(PlannerSocket.ATTRIBUTE, socket);
        return request;
    }

    private static void answerBoard(final HttpServletResponse response) {
        response.setContentType("application/json");
        try {
            response.getOutputStream().write(bytes(BOARD));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The request with a body that counts the bytes read of it, and a declared length. */
    private static MockHttpServletRequest withBody(
            final MockHttpServletRequest request, final Counted body, final long length) {
        final MockHttpServletRequest copy =
                new MockHttpServletRequest(request.getMethod(), request.getRequestURI()) {
                    @Override
                    public ServletInputStream getInputStream() {
                        return body;
                    }

                    @Override
                    public long getContentLengthLong() {
                        return length;
                    }
                };
        copy.setAttribute(PlannerSocket.ATTRIBUTE, request.getAttribute(PlannerSocket.ATTRIBUTE));
        for (final String name : Collections.list(request.getHeaderNames())) {
            for (final String value : Collections.list(request.getHeaders(name))) {
                copy.addHeader(name, value);
            }
        }
        return copy;
    }

    /** A body of a given length, counting what is read of it. */
    private static final class Counted extends ServletInputStream {

        private final long length;

        private long read;

        Counted(final long length) {
            this.length = length;
        }

        @Override
        public int read() {
            if (read == length) {
                return -1;
            }
            read++;
            return 'x';
        }

        @Override
        public boolean isFinished() {
            return read == length;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(final ReadListener listener) {
            throw new UnsupportedOperationException("read blocking");
        }
    }
}
