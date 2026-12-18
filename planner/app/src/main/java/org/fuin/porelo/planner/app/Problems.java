package org.fuin.porelo.planner.app;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.TypeMismatchException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers each refusal as {@code application/problem+json}: its name in the type, its words in the
 * detail and what it names in {@code parameters}, as the tracker's or the plans' problem of the
 * description holds them.
 */
@RestControllerAdvice
// A handler's ProblemDetail return type does not name the typed parameters Jackson writes, and
// a batch's refused item is read into them too.
@RegisterReflectionForBinding({
    org.fuin.porelo.planner.app.answers.ChangedItem.class,
    org.fuin.porelo.planner.app.answers.TrackerProblemParameters.class
})
public class Problems {

    private static final Logger LOG = LoggerFactory.getLogger(Problems.class);

    /** The prefix of every problem type; the window reads the name after it. */
    static final String TYPE = "urn:porelo-planner:";

    /** Reads a refusal's parameters into the record the description names; none is left out. */
    private static final JsonMapper PARAMETERS =
            JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    /** The refusals the description answers without parameters: their name says all there is. */
    private static final Set<String> WITHOUT_PARAMETERS =
            Set.of("InvalidLevel", "ProjectsNotAnswered");

    /** The most causes the line names, outermost first. */
    private static final int CAUSES = 4;

    /** The most frames of the innermost cause the line names. */
    private static final int FRAMES = 8;

    private final Projects projects;

    private final TaskHelds helds;

    /**
     * Makes the answers, which know no task's held items.
     *
     * @param projects the projects the planner plans, whose boards an ItemChanged refusal answers
     *     its items from
     */
    public Problems(final Projects projects) {
        this(projects, new TaskHelds());
    }

    /**
     * Makes the answers.
     *
     * @param projects the projects the planner plans, whose boards an ItemChanged refusal answers
     *     its items from
     * @param helds the held items of the tasks, as the place watch read them
     */
    @Autowired
    public Problems(final Projects projects, final TaskHelds helds) {
        this.projects = projects;
        this.helds = helds;
    }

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

    /**
     * Answers a batch of moves refused by its checks.
     *
     * @param refused the refusal
     * @return the problem
     */
    @ExceptionHandler(Moves.Refused.class)
    public ResponseEntity<ProblemDetail> refused(final Moves.Refused refused) {
        return problem(
                refused.name(),
                status(refused),
                String.valueOf(refused.getMessage()),
                refused.parameters());
    }

    private static HttpStatus status(final Moves.Refused refused) {
        return switch (refused.name()) {
            case "NoSuchStory", "NoSuchIssue", "NotUnlisted" -> HttpStatus.NOT_FOUND;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
    }

    /** Answers a refused item of a batch as the call alone would answer it. */
    static final BoardService.ItemProblems ITEMS =
            new BoardService.ItemProblems() {
                @Override
                public org.fuin.porelo.planner.app.answers.TrackerProblem refused(
                        final RuntimeException refusal) {
                    return answer(refusal);
                }

                @Override
                public org.fuin.porelo.planner.app.answers.TrackerProblem failed(
                        final StoreException failure) {
                    return answer(failure, changed -> List.of());
                }

                @Override
                public org.fuin.porelo.planner.app.answers.TrackerProblem failed(
                        final StoreException failure,
                        final Function<StoreException.Changed, List<ChangedItem>> changed) {
                    return answer(failure, changed);
                }

                @Override
                public org.fuin.porelo.planner.app.answers.TrackerProblem partlySaved(
                        final String issue,
                        final String repository,
                        final List<String> steps,
                        final org.fuin.porelo.planner.app.answers.TrackerProblem failure) {
                    return Problems.partlySaved(issue, repository, steps, failure);
                }
            };

    /**
     * Answers a refusal of one item of a batch as the generated problem record, exactly as the call
     * alone would answer it: the same name, status, words and parameters.
     *
     * @param refusal the item's refusal: a move's, a work refusal or the planner's own
     * @return the problem
     */
    static org.fuin.porelo.planner.app.answers.TrackerProblem answer(
            final RuntimeException refusal) {
        final String name;
        final HttpStatus status;
        final Map<String, ?> parameters;
        if (refusal instanceof Moves.Refused refused) {
            name = refused.name();
            status = status(refused);
            parameters = refused.parameters();
        } else if (refusal instanceof WorkRefusal work) {
            final Refusal alone = Refusal.work(work);
            name = alone.name();
            status = alone.status();
            parameters = alone.parameters();
        } else if (refusal instanceof Refusal alone) {
            name = alone.name();
            status = alone.status();
            parameters = alone.parameters();
        } else {
            throw refusal;
        }
        return new org.fuin.porelo.planner.app.answers.TrackerProblem(
                TYPE + name,
                name,
                status.value(),
                String.valueOf(refusal.getMessage()),
                PARAMETERS.convertValue(
                        parameters,
                        org.fuin.porelo.planner.app.answers.TrackerProblemParameters.class));
    }

    /**
     * Answers an item of a batch that was written in part: a step of it stands, and a later one
     * failed. The words name the steps that stand and the refusal of the one that failed.
     *
     * @param issue the item's id
     * @param repository the repository the item is kept in
     * @param steps the steps that stand, in the order written
     * @param failure the refusal of the step that failed
     * @return the problem, named PartlySaved
     */
    static org.fuin.porelo.planner.app.answers.TrackerProblem partlySaved(
            final String issue,
            final String repository,
            final List<String> steps,
            final org.fuin.porelo.planner.app.answers.TrackerProblem failure) {
        final String detail =
                "The item "
                        + issue
                        + " was saved in part ("
                        + String.join(", ", steps)
                        + "); the next step was refused as "
                        + failure.title()
                        + ": "
                        + failure.detail();
        return new org.fuin.porelo.planner.app.answers.TrackerProblem(
                TYPE + "PartlySaved",
                "PartlySaved",
                HttpStatus.BAD_GATEWAY.value(),
                detail,
                PARAMETERS.convertValue(
                        Map.of("pushed", repository, "failed", repository, "issues", issue),
                        org.fuin.porelo.planner.app.answers.TrackerProblemParameters.class));
    }

    /**
     * Answers an unreadable body without exposing parser text or unchecked path subjects.
     *
     * @param unreadable what Spring could not read
     * @param request the request, whose path names the project
     * @return the problem
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> unreadable(
            final HttpMessageNotReadableException unreadable, final WebRequest request) {
        final Object variables =
                request.getAttribute(
                        HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                        RequestAttributes.SCOPE_REQUEST);
        final Object project = variables instanceof Map<?, ?> map ? map.get("project") : null;
        if (project instanceof String name) {
            try {
                BoardController.name(name);
            } catch (final Refusal invalid) {
                return refused(invalid);
            }
        }
        final Object pattern =
                request.getAttribute(
                        HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                        RequestAttributes.SCOPE_REQUEST);
        if ("/projects/{project}/moves".equals(pattern)
                || "/projects/{project}/corrections".equals(pattern)
                || "/projects/{project}/corrections/preview".equals(pattern)) {
            // Fixed words: the parser's text would repeat whatever the body held.
            final String reason =
                    "/projects/{project}/moves".equals(pattern)
                            ? "The body is no batch of moves."
                            : "The body is no correction.";
            final Map<String, String> fields = new java.util.LinkedHashMap<>();
            fields.put("item", "");
            fields.put("from", "");
            fields.put("to", "");
            fields.put("reason", reason);
            return problem("MoveNotAllowed", HttpStatus.UNPROCESSABLE_CONTENT, reason, fields);
        }
        if ("/log/level".equals(pattern)) {
            return problem(
                    "InvalidLevel",
                    HttpStatus.BAD_REQUEST,
                    "The body is no level of ERROR, WARN, INFO and DEBUG.",
                    Map.of());
        }
        return refused(WorkRefusal.invalidSettings());
    }

    /**
     * Answers a core refusal with its typed parameters, including the reason Porelo gives for an
     * installation it cannot read, whose words pass through without replacement.
     */
    @ExceptionHandler(WorkRefusal.class)
    public ResponseEntity<ProblemDetail> refused(final WorkRefusal refusal) {
        return refused(Refusal.work(refusal));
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
        return problem(
                "Unexpected",
                HttpStatus.INTERNAL_SERVER_ERROR,
                StoreException.Fault.WORDS,
                Map.of());
    }

    /**
     * Logs one line of separate values, never the fault itself, whose trace would print each
     * message unscrubbed and span lines.
     */
    private static void logUnexpected(final Throwable fault, final WebRequest request) {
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
        chain(fault, format, values);
        LOG.error(format.toString(), values.toArray());
    }

    /**
     * Appends a fault's cause chain to a log line: each cause's class and scrubbed words, and the
     * first frames where the innermost was thrown, never a trace.
     */
    private static void chain(
            final Throwable fault, final StringBuilder format, final List<Object> values) {
        final List<Throwable> chain = new java.util.ArrayList<>();
        final java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable each = fault; each != null && seen.add(each); each = each.getCause()) {
            chain.add(each);
        }
        format.append("{}");
        for (int i = 0; i < Math.min(chain.size(), CAUSES); i++) {
            if (i > 0) {
                format.append("; caused by {}");
            }
            final Throwable cause = chain.get(i);
            values.add(
                    LogText.of(
                            simpleName(cause.getClass().getName())
                                    + ": "
                                    + PoreloProgram.scrubbed(cause.getMessage())));
        }
        final StackTraceElement[] frames = chain.getLast().getStackTrace();
        if (frames.length == 0) {
            // A trace left out, as some throwables do to save its cost, says so.
            format.append("; no frames");
            return;
        }
        format.append("; at {}");
        values.add(
                LogText.of(
                        java.util.Arrays.stream(frames)
                                .limit(FRAMES)
                                .map(
                                        frame ->
                                                simpleName(frame.getClassName())
                                                        + "."
                                                        + frame.getMethodName()
                                                        + ":"
                                                        + frame.getLineNumber())
                                .collect(java.util.stream.Collectors.joining(", "))));
    }

    /**
     * Logs a fault of the planner's own that the store caught, as {@link #unexpected} logs one no
     * handler names: one ERROR line with the fault's cause chain and where it was thrown.
     */
    private static void logFault(final StoreException.Fault fault) {
        final List<Object> values = new java.util.ArrayList<>();
        values.add(LogText.of(fault.subject()));
        final StringBuilder format = new StringBuilder("A call about {} failed in the planner: ");
        final Throwable cause = fault.getCause();
        chain(cause != null ? cause : fault, format, values);
        LOG.error(format.toString(), values.toArray());
    }

    /** A class's name without its package, an inner or a hidden class's name kept whole. */
    private static String simpleName(final String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    /**
     * Answers a refusal of the store.
     *
     * @param refusal the store's refusal, whose words are already free of secrets and local paths
     * @param request the request, whose path names the project an ItemChanged refusal reads
     * @return the problem
     */
    @ExceptionHandler(StoreException.class)
    public ResponseEntity<ProblemDetail> refused(
            final StoreException refusal, final WebRequest request) {
        warnOfTheStore(refusal, refusal.subject(), String.valueOf(refusal.getMessage()));
        final Described described = described(refusal, changed -> items(changed, request));
        final ResponseEntity<ProblemDetail> answer =
                problem(
                        described.name(),
                        described.status(),
                        described.detail(),
                        switch (refusal) {
                            case StoreException.Loading loading ->
                                    loading(loading, project(request));
                            case StoreException.VaultLocked any -> vaultLocked(project(request));
                            default -> described.parameters();
                        });
        if (refusal instanceof StoreException.Loading) {
            // The read goes on behind the answer, so the caller is told when to ask again.
            return ResponseEntity.status(answer.getStatusCode())
                    .header(org.springframework.http.HttpHeaders.RETRY_AFTER, RETRY_AFTER)
                    .body(answer.getBody());
        }
        if (refusal instanceof StoreException.Busy busy && busy.until() != null) {
            // The whole seconds until the planner sends the save itself, at least one.
            final java.time.Duration left =
                    java.time.Duration.between(
                            java.time.Instant.now(),
                            java.util.Objects.requireNonNull(busy.until()));
            final long seconds = Math.max(1, left.getSeconds() + (left.getNano() > 0 ? 1 : 0));
            return ResponseEntity.status(answer.getStatusCode())
                    .header(
                            org.springframework.http.HttpHeaders.RETRY_AFTER,
                            String.valueOf(seconds))
                    .body(answer.getBody());
        }
        if (refusal instanceof StoreException.VaultLocked) {
            // The same seconds as the body's, so a caller reading either is told the same.
            return ResponseEntity.status(answer.getStatusCode())
                    .header(
                            org.springframework.http.HttpHeaders.RETRY_AFTER,
                            String.valueOf(VAULT_RETRY_AFTER))
                    .body(answer.getBody());
        }
        return answer;
    }

    /** The seconds a caller answered BoardLoading waits before it asks again. */
    static final String RETRY_AFTER = "2";

    /**
     * The seconds a caller answered VaultLocked waits before it asks again: about as long as the
     * planner takes to notice an unlock by itself.
     */
    static final int VAULT_RETRY_AFTER = 30;

    /**
     * The parameters of a VaultLocked answer: the project, when the call named one, and the seconds
     * to wait.
     *
     * @param project the project the call named, or null where it cannot be named
     * @return the parameters
     */
    static Map<String, Object> vaultLocked(final @Nullable String project) {
        final Map<String, Object> parameters = new java.util.LinkedHashMap<>();
        if (project != null) {
            parameters.put("project", project);
        }
        parameters.put("retryAfter", VAULT_RETRY_AFTER);
        return parameters;
    }

    /**
     * The parameters of a BoardLoading answer: the project, how far the read has come and what it
     * reads from.
     *
     * @param loading the refusal
     * @param project the project the call named, or null where it cannot be named
     * @return the parameters
     */
    static Map<String, Object> loading(
            final StoreException.Loading loading, final @Nullable String project) {
        final org.fuin.porelo.planner.store.ReadProgress progress = loading.progress();
        final Map<String, Object> parameters = new java.util.LinkedHashMap<>();
        if (project != null) {
            parameters.put("project", project);
        }
        parameters.put("read", progress.read());
        final Integer total = progress.total();
        if (total != null) {
            parameters.put("total", total);
        }
        parameters.put("since", progress.since().toString());
        parameters.put("from", progress.from());
        return parameters;
    }

    /** The project the call's path names, or null where it names none. */
    private static @Nullable String project(final WebRequest request) {
        final Object variables =
                request.getAttribute(
                        HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                        RequestAttributes.SCOPE_REQUEST);
        final Object project = variables instanceof Map<?, ?> map ? map.get("project") : null;
        return project instanceof String name ? name : null;
    }

    /**
     * Answers a refusal of the store for one item of a batch, exactly as the call alone would
     * answer it: the same name, status, words and parameters.
     *
     * @param refusal the store's refusal, whose words are already free of secrets and local paths
     * @param items the items an ItemChanged refusal answers, as the board holds them now
     * @return the problem
     */
    static org.fuin.porelo.planner.app.answers.TrackerProblem answer(
            final StoreException refusal,
            final Function<StoreException.Changed, List<ChangedItem>> items) {
        warnOfTheStore(refusal, refusal.subject(), String.valueOf(refusal.getMessage()));
        final Described described = described(refusal, items);
        return new org.fuin.porelo.planner.app.answers.TrackerProblem(
                TYPE + described.name(),
                described.name(),
                described.status().value(),
                described.detail(),
                PARAMETERS.convertValue(
                        described.parameters(),
                        org.fuin.porelo.planner.app.answers.TrackerProblemParameters.class));
    }

    /** A store's refusal as the answer names it. */
    private record Described(
            String name, HttpStatus status, String detail, Map<String, ?> parameters) {}

    private static Described described(
            final StoreException refusal,
            final Function<StoreException.Changed, List<ChangedItem>> items) {
        final String detail = String.valueOf(refusal.getMessage());
        final String subject = refusal.subject();
        return switch (refusal) {
            case StoreException.NoSuchStory any ->
                    new Described(
                            "NoSuchStory", HttpStatus.NOT_FOUND, detail, Map.of("story", subject));
            case StoreException.NoSuchIssue any ->
                    new Described(
                            "NoSuchIssue", HttpStatus.NOT_FOUND, detail, Map.of("issue", subject));
            case StoreException.WorkflowMissing any ->
                    new Described(
                            "WorkflowMissing",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            Map.of("repository", subject));
            case StoreException.CredentialRefused any ->
                    new Described(
                            "CredentialRefused",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            Map.of("repository", subject));
            case StoreException.VaultLocked any ->
                    new Described("VaultLocked", HttpStatus.SERVICE_UNAVAILABLE, detail, Map.of());
            case StoreException.NoForgeAccess refusedAccess ->
                    new Described(
                            "NoForgeAccess",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            forgeAccess(subject, refusedAccess.right()));
            case StoreException.Unreachable any ->
                    new Described(
                            "Unreachable",
                            HttpStatus.GATEWAY_TIMEOUT,
                            detail,
                            Map.of("repository", subject));
            case StoreException.Unreadable any ->
                    new Described(
                            "Unreadable",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            Map.of("repository", subject));
            case StoreException.ItemsDirectoryRefused refused ->
                    new Described(
                            "ItemsDirectoryRefused",
                            HttpStatus.CONFLICT,
                            detail,
                            itemsDirectory(refused));
            case StoreException.StaleRevision any ->
                    // No call is checked against a revision; one that still reaches a caller is a
                    // save that kept losing to another, which a retry answers.
                    new Described(
                            "Busy",
                            HttpStatus.SERVICE_UNAVAILABLE,
                            "The project is busy with another save; try again.",
                            Map.of("repository", ""));
            case StoreException.Changed changed ->
                    new Described(
                            "ItemChanged",
                            HttpStatus.CONFLICT,
                            "An item the write changes changed since it was read.",
                            Map.of("changed", changed.ids(), "items", items.apply(changed)));
            case StoreException.BasisIncomplete incomplete ->
                    new Described(
                            "BasisIncomplete",
                            HttpStatus.CONFLICT,
                            "The write names no version for an item it changes.",
                            Map.of("missing", incomplete.missing()));
            case StoreException.NotSavable any ->
                    new Described(
                            "MoveNotAllowed",
                            HttpStatus.UNPROCESSABLE_CONTENT,
                            detail,
                            Map.of("item", subject, "from", "", "to", "", "reason", detail));
            case StoreException.InStory held ->
                    new Described(
                            "IssueInStory",
                            HttpStatus.CONFLICT,
                            "The issue belongs to another story; an issue has one story.",
                            Map.of("issue", subject, "story", held.story(), "field", held.field()));
            case StoreException.Busy busy ->
                    busy.until() == null
                            ? new Described(
                                    "Busy",
                                    HttpStatus.SERVICE_UNAVAILABLE,
                                    "The project is busy with another save; try again.",
                                    Map.of("repository", subject))
                            : new Described(
                                    "Busy",
                                    HttpStatus.SERVICE_UNAVAILABLE,
                                    detail,
                                    Map.of(
                                            "repository",
                                            subject,
                                            "until",
                                            java.util.Objects.requireNonNull(busy.until())
                                                    .toString()));
            case StoreException.Loading loading ->
                    new Described(
                            "BoardLoading",
                            HttpStatus.SERVICE_UNAVAILABLE,
                            detail,
                            loading(loading, null));
            case StoreException.PartlySaved partly ->
                    new Described(
                            "PartlySaved",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            partly.issues().isEmpty()
                                    ? Map.of(
                                            "pushed",
                                            String.join(",", partly.pushed()),
                                            "failed",
                                            subject)
                                    : Map.of(
                                            "pushed",
                                            String.join(",", partly.pushed()),
                                            "failed",
                                            subject,
                                            "issues",
                                            String.join(",", partly.issues())));
            case StoreException.LabelsNotKept dropped ->
                    new Described(
                            "LabelsNotKept",
                            HttpStatus.BAD_GATEWAY,
                            detail,
                            Map.of("repository", subject, "item", dropped.item()));
            case StoreException.Fault any ->
                    new Described(
                            "Unexpected",
                            HttpStatus.INTERNAL_SERVER_ERROR,
                            StoreException.Fault.WORDS,
                            Map.of());
        };
    }

    /**
     * The changed targets as the project's board holds them now; a call whose project cannot be
     * named answers each as gone.
     */
    private List<org.fuin.porelo.planner.app.answers.ChangedItem> items(
            final StoreException.Changed changed, final WebRequest request) {
        final Object variables =
                request.getAttribute(
                        HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                        RequestAttributes.SCOPE_REQUEST);
        final Object project = variables instanceof Map<?, ?> map ? map.get("project") : null;
        if (project instanceof String name) {
            try {
                return BoardController.changed(
                        helds.in(BoardController.name(name)),
                        projects.work(BoardController.name(name)),
                        changed.ids());
            } catch (final RuntimeException unreadable) {
                // The refusal stands; only the items it would show cannot be read now.
                LOG.info(
                        "The changed items could not be read: {}", unreadable.getClass().getName());
            }
        }
        return changed.ids().stream()
                .map(
                        id ->
                                new org.fuin.porelo.planner.app.answers.ChangedItem(
                                        id, true, null, null, null))
                .toList();
    }

    /** A store that could not be read or saved to is worth a warning, with its own words. */
    private static void warnOfTheStore(
            final StoreException refusal, final String subject, final String detail) {
        switch (refusal) {
            case StoreException.WorkflowMissing any -> warn("has no workflow", subject, detail);
            case StoreException.CredentialRefused any -> warn("refused the login", subject, detail);
            case StoreException.NoForgeAccess any ->
                    warn("refused the forge access", subject, detail);
            case StoreException.Unreachable any -> warn("could not be reached", subject, detail);
            case StoreException.Unreadable any -> warn("could not be read", subject, detail);
            case StoreException.PartlySaved partly -> {
                final Throwable cause = partly.getCause();
                if (cause == null) {
                    warn("was not pushed", subject, detail);
                } else {
                    // What failed while the save was out, such as a fault of the planner's own.
                    final List<Object> values = new java.util.ArrayList<>();
                    values.add(LogText.of(subject));
                    values.add(LogText.of(detail));
                    final StringBuilder format =
                            new StringBuilder("Repository {} was not pushed: {}; caused by ");
                    chain(cause, format, values);
                    LOG.warn(format.toString(), values.toArray());
                }
            }
            case StoreException.Fault fault -> logFault(fault);
            default -> {
                // A refusal of the window's call, logged by its kind alone.
            }
        }
    }

    private static void warn(final String what, final String subject, final String detail) {
        LOG.warn("Repository {} {}: {}", LogText.of(subject), what, LogText.of(detail));
    }

    private static ResponseEntity<ProblemDetail> problem(
            final String name,
            final HttpStatus status,
            final String detail,
            final Map<String, ?> parameters) {
        // Its kind alone: the detail may repeat what the call carried. A board that loads is no
        // refusal of the call, and an agent asks again every few seconds while it loads; nor is a
        // list Porelo has not given yet, which the screen asks for again every second after a
        // start.
        if ("BoardLoading".equals(name) || "ProjectsNotAnswered".equals(name)) {
            LOG.debug("Answered a call to ask again: {} ({})", name, status.value());
        } else {
            LOG.info("Refused a call: {} ({})", name, status.value());
        }
        final ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE + name));
        problem.setTitle(name);
        // Refused path text must not enter Spring's default instance URI.
        problem.setInstance(URI.create("/"));
        if (!WITHOUT_PARAMETERS.contains(name)) {
            problem.setProperty("parameters", parameters);
        }
        return ResponseEntity.status(status).body(problem);
    }

    /**
     * The directory an ItemsDirectoryRefused refusal names, absolute: the person's own choice,
     * named to them over the person's socket; none where it names none or a text outside the rule a
     * directory follows, so no refusal carries what a body or a file put there.
     *
     * @param refused the refusal
     * @return the parameters
     */
    static Map<String, Object> itemsDirectory(final StoreException.ItemsDirectoryRefused refused) {
        final String directory = refused.directory();
        return directory == null || ItemsDirectories.shapeFault(directory) != null
                ? Map.of()
                : Map.of("directory", directory);
    }

    private static Map<String, Object> forgeAccess(
            final String address, final @Nullable String right) {
        return right == null
                ? Map.of("address", address)
                : Map.of("address", address, "right", right);
    }
}
