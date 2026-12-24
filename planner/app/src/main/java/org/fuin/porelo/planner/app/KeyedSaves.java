package org.fuin.porelo.planner.app;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Makes a save its caller gave a key once: the first call goes on, a repeat gets the first one's
 * answer, and the key with other content is refused.
 *
 * <p>It stands behind the access check, around the whole call, since one call may hand several
 * groups to the queue and each is drawn and judged anew on every try: only the request as sent is
 * the same twice. It takes the key out of the body, so what reads an operation's body knows its own
 * members alone.
 */
final class KeyedSaves implements Filter {

    /** The body's member that holds the key. */
    static final String MEMBER = "requestKey";

    /**
     * Tells whether a text has the form of a key.
     *
     * @param text the text
     * @return whether it may be one
     */
    static boolean names(final String text) {
        return KEY.matcher(text).matches();
    }

    /** The call under way, on a request whose save has a key. */
    private static final String CALL = KeyedSaves.class.getName();

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    /** The operations that take a key: method, then the path below the project. */
    static final List<Pattern> OPERATIONS =
            List.of(
                    Pattern.compile(
                            "POST /(stories|issues|items|moves|states|changes|corrections)"),
                    Pattern.compile("POST /ideas/discussion"),
                    Pattern.compile("POST /issues/[^/]+/comments"),
                    Pattern.compile("PUT /fields"),
                    Pattern.compile("PUT /stories/[^/]+/(issues|text|priority)"),
                    Pattern.compile("PUT /issues/[^/]+/(worker|fields|blockedBy|text)"));

    private static final Pattern PATH = Pattern.compile("/projects/([^/]+)(/.+)");

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    // A number stays as it was written.
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();

    private final Function<String, HeldSaves> saves;

    private final Duration wait;

    /**
     * Makes the filter.
     *
     * @param saves a project's saves, which hold its keys
     * @param wait how long a repeat waits for the first call
     */
    KeyedSaves(final Function<String, HeldSaves> saves, final Duration wait) {
        this.saves = saves;
        this.wait = wait;
    }

    /**
     * The keyed call this thread serves.
     *
     * @return the call, or null when the thread serves none
     * @throws WorkRefusal when the call gave a key nothing keeps: then nothing may be sent
     */
    static KeptKeys.@Nullable Call current() {
        final @Nullable RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        final @Nullable Object call =
                attributes == null
                        ? null
                        : attributes.getAttribute(CALL, RequestAttributes.SCOPE_REQUEST);
        if (call instanceof final String project) {
            throw WorkRefusal.savesUnavailable(project, "The project keeps no keys now.", true);
        }
        return call instanceof final KeptKeys.Call keyed ? keyed : null;
    }

    @Override
    public void doFilter(
            final ServletRequest servletRequest,
            final ServletResponse servletResponse,
            final FilterChain chain)
            throws IOException, ServletException {
        final HttpServletRequest request = (HttpServletRequest) servletRequest;
        final HttpServletResponse response = (HttpServletResponse) servletResponse;
        final @Nullable String project = project(request);
        // An attached file takes no key, and its body lies in a file already.
        if (project == null && !writes(request) || AttachedFile.of(request) != null) {
            chain.doFilter(request, response);
            return;
        }
        final byte[] sent = request.getInputStream().readAllBytes();
        final @Nullable ObjectNode body;
        try {
            body = JSON.readTree(sent) instanceof final ObjectNode object ? object : null;
        } catch (final JacksonException unreadable) {
            final String text = new String(sent, StandardCharsets.UTF_8);
            if (text.contains('"' + MEMBER + '"') || text.contains("\\u")) {
                // Its own reader may be less strict than this one, and would drop a key unseen,
                // one spelled with escapes too.
                refuse(response, Refusal.work(WorkRefusal.invalidSettings()));
                return;
            }
            chain.doFilter(new AccessFilter.ReadBody(request, sent), response);
            return;
        }
        if (body == null || !body.has(MEMBER)) {
            chain.doFilter(new AccessFilter.ReadBody(request, sent), response);
            return;
        }
        if (project == null) {
            // The operation takes no key, or its path is spelled so that this filter does not
            // know it: passed on, the key would be dropped and a repeat written again.
            refuse(
                    response,
                    Refusal.work(
                            WorkRefusal.invalidSettings("This call takes no " + MEMBER + ".")));
            return;
        }
        final JsonNode key = body.remove(MEMBER);
        if (!key.isString() || !names(key.stringValue())) {
            refuse(
                    response,
                    Refusal.invalidName("The request key is invalid.", Map.of("project", project)));
            return;
        }
        final HeldSaves held = saves.apply(project);
        final @Nullable KeptKeys keys = held.keys();
        final HttpServletRequest plain =
                new AccessFilter.ReadBody(request, JSON.writeValueAsBytes(body));
        if (keys == null) {
            // Not a project the planner plans, which the operation says; it can write nothing.
            plain.setAttribute(CALL, project);
            chain.doFilter(plain, response);
            return;
        }
        try {
            keyed(plain, response, chain, held, keys, key.stringValue(), print(request, body));
        } catch (final WorkRefusal unkept) {
            refuse(response, Refusal.work(unkept));
        }
    }

    private void keyed(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain,
            final HeldSaves held,
            final KeptKeys keys,
            final String key,
            final String print)
            throws IOException, ServletException {
        final long until = System.nanoTime() + wait.toNanos();
        while (true) {
            switch (keys.take(key, AccessFilter.caller(request).name(), print)) {
                case KeptKeys.Taken.Free free -> {
                    made(request, response, chain, held, free.call());
                    return;
                }
                case KeptKeys.Taken.Answered answered -> {
                    again(response, answered.kept());
                    return;
                }
                case KeptKeys.Taken.Reused _ -> {
                    refuse(
                            response,
                            new Refusal(
                                    "RequestKeyReused",
                                    HttpStatus.CONFLICT,
                                    "The key was used for another save.",
                                    Map.of(MEMBER, key)));
                    return;
                }
                case KeptKeys.Taken.Left _ -> {
                    refuse(
                            response,
                            new Refusal(
                                    "RequestKeyReused",
                                    HttpStatus.CONFLICT,
                                    "The key was used before and its answer is no longer kept; read"
                                            + " the board before sending again.",
                                    Map.of(MEMBER, key)));
                    return;
                }
                case KeptKeys.Taken.Untold _ -> {
                    refuse(
                            response,
                            busy(
                                    "The save was taken before, and its answer is not known; read"
                                            + " its state by its key."));
                    return;
                }
                case KeptKeys.Taken.Running running -> {
                    if (!ended(running.ended(), until)) {
                        refuse(response, busy("The save still runs; read its state by its key."));
                        return;
                    }
                    // Ended: answered as it was, or free again when it wrote nothing.
                }
            }
        }
    }

    private static void made(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain chain,
            final HeldSaves held,
            final KeptKeys.Call call)
            throws IOException, ServletException {
        final ContentCachingResponseWrapper answer = new ContentCachingResponseWrapper(response);
        request.setAttribute(CALL, call);
        boolean told = false;
        try {
            chain.doFilter(request, answer);
            told = true;
        } finally {
            request.removeAttribute(CALL);
            final @Nullable String type = answer.getContentType();
            call.ends(
                    told ? answer.getStatus() : HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    type == null ? "" : type,
                    told ? new String(answer.getContentAsByteArray(), StandardCharsets.UTF_8) : "",
                    group ->
                            held.written(group).isPresent()
                                    || held.working(group).isPresent()
                                    || held.groups().stream()
                                            .anyMatch(each -> each.id().equals(group)));
        }
        answer.copyBodyToResponse();
    }

    /** Waits for the first call, and tells whether it ended in time. */
    private static boolean ended(final CompletableFuture<Void> call, final long until) {
        try {
            call.get(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
            return true;
        } catch (final TimeoutException running) {
            return false;
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final ExecutionException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Refusal busy(final String why) {
        return new Refusal("Busy", HttpStatus.SERVICE_UNAVAILABLE, why, Map.of("repository", ""));
    }

    private static void again(final HttpServletResponse response, final KeptKeys.Kept kept)
            throws IOException {
        response.setStatus(kept.status());
        if (!kept.type().isEmpty()) {
            response.setContentType(kept.type());
        }
        final byte[] body = kept.body().getBytes(StandardCharsets.UTF_8);
        if (body.length > 0) {
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
        }
    }

    private static void refuse(final HttpServletResponse response, final Refusal refusal)
            throws IOException {
        final Map<String, Object> named = new LinkedHashMap<>();
        refusal.parameters()
                .forEach(
                        (name, value) ->
                                named.put(
                                        name,
                                        value instanceof Boolean ? value : String.valueOf(value)));
        AccessFilter.problem(
                response,
                refusal.status().value(),
                refusal.name(),
                String.valueOf(refusal.getMessage()),
                named);
    }

    /** Whether a request may change something of a project, however its path is spelled. */
    private static boolean writes(final HttpServletRequest request) {
        return !request.getMethod().equals("GET") && !request.getMethod().equals("HEAD");
    }

    /** The project of an operation that takes a key, or null for any other request. */
    private static @Nullable String project(final HttpServletRequest request) {
        final Matcher path = PATH.matcher(request.getRequestURI());
        if (!path.matches()) {
            return null;
        }
        final String operation = request.getMethod() + " " + path.group(2);
        return OPERATIONS.stream().anyMatch(each -> each.matcher(operation).matches())
                ? path.group(1)
                : null;
    }

    /** The digest of an operation and its content, the order of an object's members aside. */
    private static String print(final HttpServletRequest request, final JsonNode body) {
        final StringBuilder text =
                new StringBuilder(request.getMethod())
                        .append(' ')
                        .append(request.getRequestURI())
                        .append('\n');
        sorted(body, text);
        return KeptKeys.digest(text.toString());
    }

    private static void sorted(final JsonNode node, final StringBuilder into) {
        if (node.isObject()) {
            into.append('{');
            for (final String name : new TreeSet<>(node.propertyNames())) {
                into.append(JSON.writeValueAsString(name)).append(':');
                sorted(node.get(name), into);
                into.append(',');
            }
            into.append('}');
        } else if (node.isArray()) {
            into.append('[');
            node.values()
                    .forEach(
                            each -> {
                                sorted(each, into);
                                into.append(',');
                            });
            into.append(']');
        } else {
            into.append(node);
        }
    }
}
