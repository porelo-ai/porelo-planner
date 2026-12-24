package org.fuin.porelo.planner.app;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.FaultWords;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Answers each refusal as {@code application/problem+json}: its name in the type, its words in the
 * detail and what it names in {@code parameters}, as the tracker's or the plans' problem of the
 * description holds them. It holds what both sides answer alike: the planner's own refusals, the
 * core's, a body nobody can read and a fault nobody foresaw.
 */
public abstract class RefusalAnswers {

    /** Marks a request of which a group is written, or may be. */
    private static final String WROTE = RefusalAnswers.class.getName() + ".wrote";

    /** Holds the address of a file the request uploaded, which no text links yet. */
    private static final String UPLOADED = RefusalAnswers.class.getName() + ".uploaded";

    /** The prefix of every problem type; the window reads the name after it. */
    static final String TYPE = "urn:porelo-planner:";

    /** The refusals the description answers without parameters: their name says all there is. */
    private static final Set<String> WITHOUT_PARAMETERS =
            Set.of("InvalidLevel", "ProjectsNotAnswered");

    /** Logs under the name of the class that is served, whatever part answers. */
    private final Logger log = LoggerFactory.getLogger(getClass());

    /** Makes the answers. */
    RefusalAnswers() {}

    /**
     * Answers a refusal of the planner's own.
     *
     * @param refusal the refusal
     * @return the problem
     */
    @ExceptionHandler(Refusal.class)
    public ResponseEntity<ProblemDetail> refused(final Refusal refusal) {
        return problem(
                refusal.name(),
                refusal.status(),
                String.valueOf(refusal.getMessage()),
                refusal.parameters());
    }

    /** Notes on the request this thread serves that a group of it is written, or may be. */
    static void wrote() {
        final @Nullable RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            attributes.setAttribute(WROTE, true, RequestAttributes.SCOPE_REQUEST);
        }
    }

    /**
     * Notes on the request this thread serves that it uploaded a file, so whatever refuses the rest
     * of the call names where the file lies.
     */
    static void uploaded(final String address) {
        final @Nullable RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            attributes.setAttribute(UPLOADED, address, RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** A refusal's parameters, with the file the call uploaded before it was refused. */
    private static Map<String, ?> withUploaded(final Map<String, ?> parameters) {
        final @Nullable RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        final Object address =
                attributes == null
                        ? null
                        : attributes.getAttribute(UPLOADED, RequestAttributes.SCOPE_REQUEST);
        if (address == null) {
            return parameters;
        }
        final Map<String, Object> all = new java.util.LinkedHashMap<>(parameters);
        all.put("uploaded", address);
        return all;
    }

    /**
     * A refusal as its whole call stands: one that says nothing was saved is told otherwise where
     * an earlier group of the same call is written, or may be.
     *
     * @param refusal the refusal
     * @return the refusal to answer
     */
    private static WorkRefusal whole(final WorkRefusal refusal) {
        final @Nullable RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!Boolean.TRUE.equals(refusal.parameters().get("nothingSaved"))
                || attributes == null
                || attributes.getAttribute(WROTE, RequestAttributes.SCOPE_REQUEST) == null) {
            return refusal;
        }
        return WorkRefusal.savesUnavailable(
                String.valueOf(refusal.parameters().get("project")),
                String.valueOf(refusal.parameters().get("reason")),
                false);
    }

    /**
     * Answers a core refusal with its typed parameters, including the reason Porelo gives for an
     * installation it cannot read, whose words pass through without replacement.
     */
    @ExceptionHandler(WorkRefusal.class)
    public ResponseEntity<ProblemDetail> refused(final WorkRefusal refusal) {
        return refused(Refusal.work(whole(refusal)));
    }

    /**
     * Answers a fault no other handler names: one ERROR line in the planner's log names the call,
     * the cause chain with each message scrubbed and where the innermost cause was thrown, and the
     * caller gets fixed words alone. A fault Spring answers itself is handed back to it.
     *
     * @param fault the fault
     * @param request the request, whose method and path pattern the line names
     * @return the problem, or none when the answer has begun already, as a stream's has
     */
    @ExceptionHandler(RuntimeException.class)
    public @Nullable ResponseEntity<ProblemDetail> unexpected(
            final RuntimeException fault, final WebRequest request) {
        if (fault instanceof ErrorResponse || fault instanceof TypeMismatchException) {
            // Spring's own answer, such as 400 for a parameter of the wrong type.
            throw fault;
        }
        logUnexpected(fault, request);
        final jakarta.servlet.http.HttpServletResponse response =
                request instanceof ServletWebRequest servlet ? servlet.getResponse() : null;
        if (response != null && response.isCommitted()) {
            // A stream's answer has begun; no problem can follow it.
            return null;
        }
        return problem("Unexpected", HttpStatus.INTERNAL_SERVER_ERROR, FaultWords.TEXT, Map.of());
    }

    /**
     * Logs one line of separate values, never the fault itself, whose trace would print each
     * message unscrubbed and span lines.
     */
    private void logUnexpected(final Throwable fault, final WebRequest request) {
        final List<Object> values = new java.util.ArrayList<>();
        values.add(
                LogText.of(
                        request instanceof ServletWebRequest servlet
                                ? servlet.getHttpMethod().name()
                                : "?"));
        final Object pattern =
                request.getAttribute(
                        HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                        RequestAttributes.SCOPE_REQUEST);
        // The pattern, never the raw path, which may carry what the call sent.
        values.add(LogText.of(pattern instanceof String text ? text : "?"));
        final StringBuilder format = new StringBuilder("A call to {} {} failed unexpectedly: ");
        UnforeseenLog.chain(fault, format, values);
        log.error(format.toString(), values.toArray());
    }

    /** Answers one refusal, logged by its kind. */
    final ResponseEntity<ProblemDetail> problem(
            final String name,
            final HttpStatus status,
            final String detail,
            final Map<String, ?> parameters) {
        // Its kind alone: the detail may repeat what the call carried. A board that loads is no
        // refusal of the call, and an agent asks again every few seconds while it loads; nor is a
        // list Porelo has not given yet, which the screen asks for again every second after a
        // start.
        if ("BoardLoading".equals(name) || "ProjectsNotAnswered".equals(name)) {
            log.debug("Answered a call to ask again: {} ({})", name, status.value());
        } else {
            log.info("Refused a call: {} ({})", name, status.value());
        }
        CallOutcome.refused(name);
        final ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE + name));
        problem.setTitle(name);
        // Refused path text must not enter Spring's default instance URI.
        problem.setInstance(URI.create("/"));
        if (!WITHOUT_PARAMETERS.contains(name)) {
            problem.setProperty("parameters", AnswerJson.document(withUploaded(parameters)));
        }
        return ResponseEntity.status(status).body(problem);
    }
}
