package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The operations a task may call: those the description the planner was built with marks {@code
 * x-mcp: true} whose path names a project, and reading the description itself, matched by method
 * and raw path before a request's body is read.
 */
final class AgentOperations {

    /** The description itself, which a task reads to make its tools. */
    private static final String DESCRIPTION = "GET /openapi";

    /** The member that says whether an agent may call an operation as a tool. */
    private static final String MARKER = "x-mcp";

    /** The path parameter that names the project a task's certificate is held to. */
    private static final String PROJECT = "{project}";

    /** A path parameter of a template. */
    private static final Pattern PARAMETER = Pattern.compile("\\{[^/{}]+\\}");

    /**
     * What a path parameter matches in the raw path: one segment with something in it, a {@code %}
     * allowed since an issue's {@code #} is sent as {@code %23}.
     */
    private static final String SEGMENT = "[^/?#;]+";

    /** Each open operation, as its method, a space and a pattern of its raw path. */
    private final List<Pattern> open;

    private AgentOperations(final List<Pattern> open) {
        this.open = List.copyOf(open);
    }

    /**
     * The operations open to tasks by the description the planner serves.
     *
     * @return Them.
     * @throws IllegalStateException when the description is missing from the build
     */
    static AgentOperations described() {
        try (InputStream in =
                AgentOperations.class
                        .getClassLoader()
                        .getResourceAsStream(DescriptionController.RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(
                        "The planner's description is missing, so no task can be let through");
            }
            return of(new ObjectMapper().readTree(in));
        } catch (final IOException e) {
            throw new UncheckedIOException("The planner's description cannot be read", e);
        }
    }

    /**
     * The operations open to tasks by a description.
     *
     * @param description The description as a tree.
     * @return Them.
     */
    static AgentOperations of(final JsonNode description) {
        final List<Pattern> open = new ArrayList<>();
        open.add(Pattern.compile(Pattern.quote(DESCRIPTION)));
        final Iterator<Map.Entry<String, JsonNode>> paths = description.path("paths").fields();
        while (paths.hasNext()) {
            final Map.Entry<String, JsonNode> path = paths.next();
            final Iterator<Map.Entry<String, JsonNode>> items = path.getValue().fields();
            while (items.hasNext()) {
                final Map.Entry<String, JsonNode> item = items.next();
                final JsonNode marker = item.getValue().get(MARKER);
                // Only the boolean true opens an operation; a reason or anything else closes it.
                // An operation whose path names no project stays closed to tasks: a task's
                // certificate is held to its project, which such a path never names, so it would
                // read every project's items. The person's own MCP still offers it.
                if (marker != null
                        && marker.isBoolean()
                        && marker.booleanValue()
                        && path.getKey().contains(PROJECT)) {
                    open.add(
                            Pattern.compile(
                                    Pattern.quote(item.getKey().toUpperCase(Locale.ROOT) + " ")
                                            + template(path.getKey())));
                }
            }
        }
        return new AgentOperations(open);
    }

    private static String template(final String path) {
        final StringBuilder pattern = new StringBuilder();
        final Matcher parameters = PARAMETER.matcher(path);
        int at = 0;
        while (parameters.find()) {
            pattern.append(Pattern.quote(path.substring(at, parameters.start()))).append(SEGMENT);
            at = parameters.end();
        }
        return pattern.append(Pattern.quote(path.substring(at))).toString();
    }

    /**
     * Whether a task may call an operation.
     *
     * @param method The request's method.
     * @param path The raw path as sent, without its query.
     * @return Whether it is open to tasks.
     */
    boolean open(final String method, final String path) {
        final String operation = method + " " + path;
        return open.stream().anyMatch(pattern -> pattern.matcher(operation).matches());
    }
}
