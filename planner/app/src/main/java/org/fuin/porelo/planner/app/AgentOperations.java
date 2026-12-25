package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.jspecify.annotations.Nullable;

/**
 * The operations a task may call: those the description the planner was built with marks {@code
 * x-mcp: true} with one access whose path names a project and does not close to tasks by {@code
 * x-porelo-task}, and reading the description itself, matched by method and raw path before a
 * request's body is read. It also tells the operation that takes a file.
 */
final class AgentOperations {

    /** The description itself, which a task reads to make its tools. */
    private static final String DESCRIPTION = "GET /openapi";

    /** The member that says whether an agent may call an operation as a tool. */
    private static final String MARKER = "x-mcp";

    /** The member that closes an operation to tasks, whatever it says. */
    private static final String TASK = "x-porelo-task";

    /** The body of an operation that takes a file. */
    private static final String FILE = "application/octet-stream";

    /** The path parameter that names the project a task's certificate is held to. */
    private static final String PROJECT = "{project}";

    /** A path parameter of a template. */
    private static final Pattern PARAMETER = Pattern.compile("\\{[^/{}]+\\}");

    /**
     * What a path parameter matches in the raw path: one segment with something in it, a {@code %}
     * allowed since an issue's {@code #} is sent as {@code %23}.
     */
    private static final String SEGMENT = "[^/?#;]+";

    /** The member that says whether an operation reads or writes. */
    private static final String ACCESS = "x-mcp-access";

    /** The member that names the right of the planner's own a task's role needs. */
    private static final String RIGHT = "x-needs-right";

    /** A percent sign that begins no encoded character. */
    private static final Pattern MALFORMED = Pattern.compile("%(?![0-9A-Fa-f]{2})");

    /**
     * An encoded character that needs no encoding, or one that a path can be read differently by: a
     * control character, a slash or a backslash.
     */
    private static final Pattern DISGUISED =
            Pattern.compile(
                    "%(?:[01][0-9A-F]|7F|2[DEF]|3[0-9]|4[1-9A-F]|5[0-9AC]|5F|6[1-9A-F]|7[0-9A]|7E)",
                    Pattern.CASE_INSENSITIVE);

    /** A segment that names the path itself or the one above it. */
    private static final Pattern RELATIVE = Pattern.compile("(?:^|/)\\.{1,2}(?:/|$)");

    /**
     * One operation of the description.
     *
     * @param path its method, a space and a pattern of its raw path
     * @param parameters how many parameters its path has
     * @param open the operation, or {@code null} for one that is closed to tasks
     * @param attaches whether its body is a file
     */
    private record Described(
            Pattern path, int parameters, @Nullable AgentOperation open, boolean attaches) {}

    /**
     * Every operation, the closed ones too, so none is taken for an open one its path also fits.
     */
    private final List<Described> operations;

    private AgentOperations(final List<Described> operations) {
        this.operations = List.copyOf(operations);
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
        final List<Described> operations = new ArrayList<>();
        final Iterator<Map.Entry<String, JsonNode>> paths = description.path("paths").fields();
        while (paths.hasNext()) {
            final Map.Entry<String, JsonNode> path = paths.next();
            final int parameters = (int) PARAMETER.matcher(path.getKey()).results().count();
            final Iterator<Map.Entry<String, JsonNode>> items = path.getValue().fields();
            while (items.hasNext()) {
                final Map.Entry<String, JsonNode> item = items.next();
                operations.add(
                        new Described(
                                Pattern.compile(
                                        Pattern.quote(item.getKey().toUpperCase(Locale.ROOT) + " ")
                                                + template(path.getKey())),
                                parameters,
                                opened(path.getKey(), item.getValue()),
                                item.getValue().path("requestBody").path("content").has(FILE)));
            }
        }
        return new AgentOperations(operations);
    }

    /** The operation as a task may call it, or {@code null} where the description closes it. */
    private static @Nullable AgentOperation opened(final String path, final JsonNode operation) {
        final JsonNode marker = operation.path(MARKER);
        final String name = operation.path("operationId").asText();
        final ToolAccess access =
                switch (operation.path(ACCESS).asText()) {
                    case "read" -> ToolAccess.READ;
                    case "write" -> ToolAccess.WRITE;
                    default -> null;
                };
        // Only the boolean true opens an operation; a reason or anything else closes it. An
        // operation whose path names no project stays closed to tasks: a task's certificate is
        // held to its project, which such a path never names, so it would read every project's
        // items. The person's own MCP still offers it. One without a name or an access is closed,
        // since Porelo could not be asked for it.
        return !operation.has(TASK)
                        && marker.isBoolean()
                        && marker.booleanValue()
                        && path.contains(PROJECT)
                        && !name.isEmpty()
                        && access != null
                ? new AgentOperation(name, access, operation.path(RIGHT).asText(null))
                : null;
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
     * Every operation open to tasks.
     *
     * @return Them.
     */
    List<AgentOperation> open() {
        return operations.stream().map(Described::open).filter(Objects::nonNull).toList();
    }

    /**
     * The operation of a task's request: where a path fits several, the one with the fewest
     * parameters, as the planner serves it. A path spelled in a way that could be served as another
     * than it reads is closed.
     *
     * @param method The request's method.
     * @param path The raw path as sent, without its query.
     * @return It, or {@code null} for one that is closed to tasks.
     */
    @Nullable AgentOperation named(final String method, final String path) {
        final String asked = method + " " + path;
        if (DESCRIPTION.equals(asked)) {
            return AgentOperation.DESCRIPTION;
        }
        if (MALFORMED.matcher(path).find()
                || DISGUISED.matcher(path).find()
                || RELATIVE.matcher(path).find()) {
            return null;
        }
        final Described served = served(asked);
        return served == null ? null : served.open();
    }

    /**
     * Whether a request is one whose body is a file, which is never read into memory.
     *
     * @param method The request's method.
     * @param path The raw path as sent, without its query.
     * @return True when the description gives the operation's body as bytes.
     */
    boolean attaches(final String method, final String path) {
        final String asked = method + " " + path;
        // Asked of every call, so the few such operations are matched before all the others.
        if (operations.stream()
                .noneMatch(each -> each.attaches() && each.path().matcher(asked).matches())) {
            return false;
        }
        final Described served = served(asked);
        return served != null && served.attaches();
    }

    /** The one operation that serves a method and path, or {@code null} for none or several. */
    private @Nullable Described served(final String asked) {
        final List<Described> fitting =
                operations.stream()
                        .filter(operation -> operation.path().matcher(asked).matches())
                        .sorted(Comparator.comparingInt(Described::parameters))
                        .toList();
        if (fitting.isEmpty()
                || fitting.size() > 1
                        && fitting.get(0).parameters() == fitting.get(1).parameters()) {
            return null;
        }
        return fitting.getFirst();
    }
}
