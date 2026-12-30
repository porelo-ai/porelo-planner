package org.fuin.porelo.planner.app;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.Takes;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lets a request through by the socket it came through, before anything else runs: every call over
 * the person's socket is the person's; over the tasks' socket only {@code GET /run} and a call
 * signed by a Porelo task whose signature Porelo certifies, for an operation open to tasks, over
 * this run's bytes. A request no socket marks is refused.
 *
 * <p>The body of the operation that takes a file goes into a file of its own, by {@link
 * AttachmentUploads}; every other body is read here.
 *
 * <p>Only the request dispatch is checked: it marks the request with an attribute no caller can
 * set, and an async or error dispatch passes only with that mark.
 */
public final class AccessFilter implements Filter {

    /** The seconds a signature's time may be off the planner's clock. */
    static final long WINDOW = 60;

    /**
     * The most of Porelo's verifications of task calls running at once: each is a process, and a
     * certificate of its own minting lets any local process ask for one, so a call beyond them is
     * answered busy at once rather than starting another.
     */
    static final int MOST_VERIFICATIONS = 4;

    /**
     * The most UTF-8 bytes one character takes: a character beyond the Basic Multilingual Plane.
     */
    static final int MOST_UTF8_CHAR = 4;

    /** The bytes a body's JSON envelope may take around the texts it carries. */
    static final int ENVELOPE = 4096;

    /**
     * The largest body of any request: the longest title and text one takes, each character in its
     * longest UTF-8 form, with their envelope. A body larger than this is refused before it is
     * read; an operation may take fewer, which its own reader checks.
     */
    static final int MOST_BODY = (Takes.TITLE + Takes.TEXT) * MOST_UTF8_CHAR + ENVELOPE;

    private static final Logger LOG = LoggerFactory.getLogger(AccessFilter.class);

    private static final String VERIFIED = AccessFilter.class.getName() + ".verified";

    /** The raw path of a project's operations: its name is the segment after it. */
    private static final String PROJECTS = "/projects/";

    /** The raw path of the run's bytes, answered on the tasks' socket without a signature. */
    static final String RUN_PATH = "/run";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PlannerRun run;

    private final Clock clock;

    private final SeenNonces nonces = new SeenNonces(WINDOW);

    private final TaskVerifier verifier;

    private final AgentOperations operations;

    private final AttachmentUploads uploads;

    private final CertifiedCalls certified;

    /** The verifications that may run at once; the person's calls never take one. */
    private final Semaphore verifications = new Semaphore(MOST_VERIFICATIONS);

    /** The mark of a verified request; a caller can set no attribute, let alone this type. */
    private record Verified() {}

    /**
     * Makes the filter on the system's clock, refusing every task's call.
     *
     * @param run The planner's run, whose bytes a task's signature names.
     */
    public AccessFilter(final PlannerRun run) {
        this(run, Clock.systemUTC());
    }

    /**
     * Makes the filter, refusing every task's call.
     *
     * @param run The planner's run, whose bytes a task's signature names.
     * @param clock The clock a signature's time is held to.
     */
    AccessFilter(final PlannerRun run, final Clock clock) {
        this(
                run,
                clock,
                TaskVerifier.none("the planner was given no verifier"),
                AgentOperations.described());
    }

    /**
     * Makes the filter of a planner whose projects take no file.
     *
     * @param run The planner's run, whose bytes a task's signature names.
     * @param clock The clock a signature's time is held to.
     * @param verifier The judge of a task's signature.
     * @param operations The operations a task may call.
     */
    AccessFilter(
            final PlannerRun run,
            final Clock clock,
            final TaskVerifier verifier,
            final AgentOperations operations) {
        this(run, clock, verifier, operations, AttachmentUploads.none(), CertifiedCalls.PASSED);
    }

    /**
     * Makes the filter.
     *
     * @param run The planner's run, whose bytes a task's signature names.
     * @param clock The clock a signature's time is held to.
     * @param verifier The judge of a task's signature.
     * @param operations The operations a task may call, and which takes a file.
     * @param uploads Takes the body of the operation that takes a file.
     * @param certified Sees each task's call once it is certified.
     */
    AccessFilter(
            final PlannerRun run,
            final Clock clock,
            final TaskVerifier verifier,
            final AgentOperations operations,
            final AttachmentUploads uploads,
            final CertifiedCalls certified) {
        this.uploads = uploads;
        this.certified = certified;
        this.run = run;
        this.clock = clock;
        this.verifier = verifier;
        this.operations = operations;
    }

    /**
     * Who made a request, as the filter verified it.
     *
     * @param request The request.
     * @return The task Porelo certified, or {@link Caller#WINDOW} for the person's own request.
     */
    static Caller caller(final HttpServletRequest request) {
        return request.getAttribute(Caller.ATTRIBUTE) instanceof final Caller caller
                ? caller
                : Caller.WINDOW;
    }

    @Override
    public void doFilter(
            final ServletRequest servletRequest,
            final ServletResponse servletResponse,
            final FilterChain chain)
            throws IOException, ServletException {
        final HttpServletRequest request = (HttpServletRequest) servletRequest;
        final HttpServletResponse response = (HttpServletResponse) servletResponse;
        if (request.getDispatcherType() != DispatcherType.REQUEST) {
            dispatched(request, response, chain);
            return;
        }
        final PlannerSocket socket = PlannerSocket.of(request);
        final boolean attaches = operations.attaches(request.getMethod(), request.getRequestURI());
        if (attaches && (socket != PlannerSocket.PLANNER || !oneHost(request))) {
            // Refused with its body unread, which a kept connection would have to take in first.
            AttachmentUploads.closes(response);
        }
        if (socket == null) {
            LOG.warn("A call that came through no socket of the planner's was refused");
            refuse(response);
            return;
        }
        // The description's one Host for every call, and no bearer over the tasks' socket, before
        // the run's path is let through unsigned.
        if (!oneHost(request)
                || socket == PlannerSocket.TASKS && request.getHeader("Authorization") != null) {
            refuse(response);
            return;
        }
        if (socket == PlannerSocket.TASKS) {
            if (isRun(request)) {
                pass(request, response, chain, new byte[0]);
                return;
            }
            final List<String> tasks = all(request, TaskSignature.HEADER);
            if (tasks.isEmpty()) {
                refuse(response);
                return;
            }
            task(request, response, chain, tasks);
            return;
        }
        if (attaches) {
            request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);
            uploads.take(
                    request,
                    response,
                    String.valueOf(project(request.getRequestURI())),
                    () -> pass(request, response, chain, new byte[0]));
            return;
        }
        // The person's: read no more than its operation takes.
        final int most = MOST_BODY;
        if (request.getContentLengthLong() > most) {
            tooLarge(response);
            return;
        }
        final byte[] body = request.getInputStream().readNBytes(most + 1);
        if (body.length > most) {
            tooLarge(response);
            return;
        }
        request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);
        pass(request, response, chain, body);
    }

    /** Whether a request names the one Host the description takes, once. */
    private static boolean oneHost(final HttpServletRequest request) {
        final List<String> hosts = all(request, "Host");
        return hosts.size() == 1 && PlannerSignature.HOST.equals(hosts.getFirst());
    }

    /** Hands a verified request on with the body the filter read. */
    private static void pass(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain,
            final byte[] body)
            throws IOException, ServletException {
        request.setAttribute(VERIFIED, new Verified());
        chain.doFilter(new ReadBody(request, body), response);
    }

    /** Exactly {@code GET} on the raw path {@value #RUN_PATH}, without a query. */
    private static boolean isRun(final HttpServletRequest request) {
        return "GET".equals(request.getMethod())
                && RUN_PATH.equals(request.getRequestURI())
                && request.getQueryString() == null;
    }

    /**
     * Lets a task's request through only when its one header is well formed and in time, its
     * operation is open to tasks, its certificate names one task of the project in the path, Porelo
     * certifies the signature over the request as read for that project, and its nonce is new.
     */
    private void task(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain,
            final List<String> tasks)
            throws IOException, ServletException {
        final List<String> hosts = all(request, "Host");
        final List<String> types = all(request, "Content-Type");
        if (tasks.size() != 1 || types.size() > 1) {
            refuse(response);
            return;
        }
        final TaskSignature.Signed signed = TaskSignature.read(tasks.getFirst());
        if (signed == null) {
            refuse(response);
            return;
        }
        final long now = clock.millis() / 1000;
        if (Math.abs(now - signed.time()) > WINDOW) {
            refuse(response);
            return;
        }
        // Before the body is read: an operation closed to tasks costs neither a read nor Porelo.
        final AgentOperation operation =
                operations.named(request.getMethod(), request.getRequestURI());
        if (operation == null) {
            LOG.info("A task's call of an operation not offered to agents was refused");
            problem(
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "NotForAgents",
                    "Only the person's window calls this operation, never a task.",
                    Map.of());
            return;
        }
        final String project = project(request.getRequestURI());
        final TaskPrincipal named = TaskCertificate.caller(signed.signature());
        if (named == null) {
            notCertified(
                    response,
                    project,
                    "The signature's key is no certificate naming exactly one task");
            return;
        }
        if (project != null && !project.equals(named.project())) {
            notCertified(response, project, "The certificate names a task of another project");
            return;
        }
        final int most = MOST_BODY;
        if (request.getContentLengthLong() > most) {
            refuse(response);
            return;
        }
        final byte[] body = request.getInputStream().readNBytes(most + 1);
        if (body.length > most) {
            refuse(response);
            return;
        }
        final String query = request.getQueryString();
        final byte[] form =
                TaskSignature.form(
                        request.getMethod(),
                        request.getRequestURI() + (query == null ? "" : "?" + query),
                        hosts.getFirst(),
                        types.isEmpty() ? "" : types.getFirst(),
                        body,
                        signed.time(),
                        signed.nonce(),
                        run);
        // Never waited for: a request's thread that waited would be as lost to the window.
        if (!verifications.tryAcquire()) {
            LOG.info("A task's call was refused: Porelo is verifying as many calls as it may");
            response.setHeader("Retry-After", "1");
            problem(
                    response,
                    HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "VerifierBusy",
                    "Porelo is verifying as many task calls as it may at once; try again.",
                    Map.of());
            return;
        }
        final TaskVerifier.Verdict verdict;
        try {
            verdict = verifier.verify(named.project(), form, signed.signature(), operation);
        } finally {
            verifications.release();
        }
        if (verdict instanceof final TaskVerifier.Refused refused) {
            notCertified(response, named.project(), refused.reason());
            return;
        }
        if (verdict instanceof final TaskVerifier.NotGranted refused) {
            LOG.info(
                    "The task {} was refused {}: its grant does not allow it",
                    LogText.of(named.name()),
                    refused.operation());
            problem(
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "OperationNotGranted",
                    "The task may not call "
                            + refused.operation()
                            + ": its grant does not allow it.",
                    Map.of("operation", refused.operation()));
            return;
        }
        final TaskPrincipal caller = ((TaskVerifier.Certified) verdict).caller();
        if (!caller.equals(named)) {
            notCertified(
                    response,
                    named.project(),
                    "Porelo certified another task than the certificate names");
            return;
        }
        // Taken only once Porelo certified the signature, so no stranger can fill the set.
        if (!nonces.first(PlannerSignature.base64(signed.nonce()), signed.time(), now)) {
            refuse(response);
            return;
        }
        final Caller.Assistant assistant;
        try {
            assistant = certified.judge(caller, operation, request.getRequestURI());
        } catch (final Refusal refused) {
            LOG.info(
                    "A call of the task {} was refused as {}",
                    LogText.of(caller.name()),
                    refused.name());
            problem(
                    response,
                    refused.status().value(),
                    refused.name(),
                    String.valueOf(refused.getMessage()),
                    refused.parameters());
            return;
        }
        request.setAttribute(Caller.ATTRIBUTE, new Caller(caller.name(), assistant));
        pass(request, response, chain, body);
    }

    /** The project a raw path names, or {@code null} for a path outside every project. */
    private static @Nullable String project(final String path) {
        if (!path.startsWith(PROJECTS)) {
            return null;
        }
        final int end = path.indexOf('/', PROJECTS.length());
        return path.substring(PROJECTS.length(), end < 0 ? path.length() : end);
    }

    private static void notCertified(
            final HttpServletResponse response, final @Nullable String project, final String reason)
            throws IOException {
        // Porelo's reason is free of secrets and local paths, and says what the person can mend.
        LOG.info("A task's call was refused as not certified: {}", LogText.of(reason));
        response.setHeader("WWW-Authenticate", TaskSignature.REQUEST);
        final Map<String, String> parameters = new LinkedHashMap<>();
        if (project != null) {
            parameters.put("project", project);
        }
        parameters.put("reason", reason);
        problem(
                response,
                HttpServletResponse.SC_UNAUTHORIZED,
                "NotCertified",
                "Porelo does not certify the task's signature: " + reason,
                parameters);
    }

    /** Answers a refusal ahead of every controller as a problem, with no proof of its own. */
    static void problem(
            final HttpServletResponse response,
            final int status,
            final String name,
            final String detail,
            final Map<String, ?> parameters)
            throws IOException {
        CallOutcome.refused(name);
        final Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", RefusalAnswers.TYPE + name);
        problem.put("title", name);
        problem.put("status", status);
        problem.put("detail", detail);
        if (!parameters.isEmpty()) {
            problem.put("parameters", parameters);
        }
        final byte[] bytes = JSON.writeValueAsBytes(problem);
        // Set, never sendError: that would hand the call on to Spring's error page.
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    /** An async or error dispatch of a request the filter verified, and nothing else. */
    private static void dispatched(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain)
            throws IOException, ServletException {
        if (!(request.getAttribute(VERIFIED) instanceof Verified)) {
            refuse(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private static List<String> all(final HttpServletRequest request, final String name) {
        return Collections.list(request.getHeaders(name));
    }

    /** Refuses the person's body larger than any operation takes, before more of it is read. */
    private static void tooLarge(final HttpServletResponse response) {
        LOG.info("A call whose body is larger than any operation takes was refused");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentLength(0);
    }

    private static void refuse(final HttpServletResponse response) {
        // Only that it happened: what a refused call carried is the caller's, and a loop of
        // refusals must not fill the log with it.
        LOG.info("A call without a valid signature was refused");
        // Set, never sendError: that would hand the call on to Spring's error page.
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader("WWW-Authenticate", TaskSignature.REQUEST);
        response.setContentLength(0);
    }

    /** The request with the body the filter read in its place. */
    static final class ReadBody extends HttpServletRequestWrapper {

        private final byte[] body;

        private final ByteArrayInputStream in;

        private final ServletInputStream stream;

        ReadBody(final HttpServletRequest request, final byte[] body) {
            super(request);
            this.body = body;
            this.in = new ByteArrayInputStream(body);
            this.stream =
                    new ServletInputStream() {
                        @Override
                        public int read() {
                            return in.read();
                        }

                        @Override
                        public int read(final byte[] bytes, final int offset, final int length) {
                            return in.read(bytes, offset, length);
                        }

                        @Override
                        public boolean isFinished() {
                            return in.available() == 0;
                        }

                        @Override
                        public boolean isReady() {
                            return true;
                        }

                        @Override
                        public void setReadListener(final ReadListener listener) {
                            throw new UnsupportedOperationException(
                                    "the planner reads its bodies blocking");
                        }
                    };
        }

        @Override
        public ServletInputStream getInputStream() {
            return stream;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public BufferedReader getReader() {
            final String encoding = getCharacterEncoding();
            return new BufferedReader(
                    new InputStreamReader(
                            new ByteArrayInputStream(body),
                            encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding)));
        }
    }
}
