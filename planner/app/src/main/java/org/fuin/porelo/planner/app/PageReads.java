package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

/** Measures complete wire answers while the plain-Java pager selects whole items. */
final class PageReads {

    private final JsonMapper json;

    private final int most;

    /**
     * Uses the HTTP mapper so escaping and the response envelope count toward the same bound.
     *
     * @param json the HTTP mapper
     * @param most the most characters a page of items holds
     */
    PageReads(final JsonMapper json, final int most) {
        this.json = json;
        this.most = most;
    }

    /** Supplies the default mapper for controllers constructed outside the application context. */
    static PageReads plain() {
        return new PageReads(JsonMapper.builder().build(), AgentReads.PAGE_CHARACTERS);
    }

    /** Reads repeated filters without splitting names at commas. */
    static AgentReads.Filters filters(
            final HttpServletRequest request, final boolean priority, final String project) {
        try {
            return new AgentReads.Filters(
                    values(request, "state"),
                    priority ? values(request, "priority") : List.of(),
                    values(request, "repository"));
        } catch (final WorkRefusal refusal) {
            throw Refusal.invalidName(
                    String.valueOf(refusal.getMessage()), Map.of("project", project));
        }
    }

    /**
     * Refuses a malformed {@code limit} or {@code after} before any board is read, naming the
     * project as a page's own refusal does.
     *
     * @param request the request
     * @param project the project's checked name
     */
    static void checkPage(final HttpServletRequest request, final String project) {
        try {
            limit(request);
            scalar(request, "after");
        } catch (final WorkRefusal refusal) {
            if (refusal.name().equals("InvalidName")) {
                throw Refusal.invalidName(
                        String.valueOf(refusal.getMessage()), named(refusal, project));
            }
            throw refusal;
        }
    }

    /**
     * Selects and serializes one page against the canonical identity of its project and selection.
     */
    <T, R> R read(
            final Board board,
            final String project,
            final String operation,
            final AgentReads.Filters filters,
            final List<String> words,
            final HttpServletRequest request,
            final List<T> items,
            final Function<AgentReads.Page<T>, R> answer) {
        final String scope =
                selection(
                        List.of(
                                project,
                                operation,
                                filters.states(),
                                filters.priorities(),
                                filters.repositories(),
                                words.stream().distinct().sorted().toList()));
        try {
            // The pager hands over an empty page or a page of one item, never a whole candidate.
            final AgentReads.Page<T> page =
                    AgentReads.page(
                            board.revision().value(),
                            scope,
                            items,
                            limit(request),
                            scalar(request, "after"),
                            candidate -> characters(answer.apply(candidate)),
                            operation.equals("stories"),
                            most);
            return answer.apply(page);
        } catch (final WorkRefusal refusal) {
            if (refusal.name().equals("InvalidName")) {
                throw Refusal.invalidName(
                        String.valueOf(refusal.getMessage()), named(refusal, project));
            }
            throw refusal;
        }
    }

    /**
     * Selects and serializes one page of rows by the size of the complete answer alone, against the
     * identity of its project and text; the cursor is tied to {@code revisionKey}.
     *
     * @param revisionKey what the cursor is tied to, the board's revision and the work generation
     * @param project the project's checked name
     * @param operation the operation's name
     * @param parts what else identifies the selection, such as the text
     * @param after the preceding page's cursor, or null
     * @param items every row of the answer
     * @param answer builds the answer of a page
     * @param <T> the row type
     * @param <R> the answer type
     * @return the answer of the page
     */
    <T, R> R readBySize(
            final String revisionKey,
            final String project,
            final String operation,
            final List<String> parts,
            final @Nullable String after,
            final List<T> items,
            final Function<AgentReads.Page<T>, R> answer) {
        final String scope = selection(List.of(project, operation, parts));
        try {
            final AgentReads.Page<T> page =
                    AgentReads.pageBySize(
                            revisionKey,
                            scope,
                            items,
                            after,
                            next ->
                                    characters(
                                            answer.apply(new AgentReads.Page<>(List.of(), next))),
                            this::characters);
            return answer.apply(page);
        } catch (final WorkRefusal refusal) {
            if (refusal.name().equals("InvalidName")) {
                throw Refusal.invalidName(
                        String.valueOf(refusal.getMessage()), named(refusal, project));
            }
            throw refusal;
        }
    }

    /**
     * Measures one value as the wire carries it: an answer holding no item or one item, or a row
     * alone. The one place the page code serializes to measure, so a page is never serialized whole
     * to find its size.
     *
     * @param value the value
     * @return its length in characters
     */
    private int characters(final Object value) {
        return json.writeValueAsString(value).length();
    }

    /**
     * Identifies a selection: the digest of its parts as the wire spells them, which a cursor is
     * tied to.
     *
     * @param parts the project, the operation and what else selects the items
     * @return the selection's digest
     */
    private String selection(final List<?> parts) {
        return digest(json.writeValueAsString(parts));
    }

    /** The project, and the part a refusal names, such as a continuation of another selection. */
    private static Map<String, String> named(final WorkRefusal refusal, final String project) {
        final Map<String, String> parameters = new java.util.LinkedHashMap<>();
        parameters.put("project", project);
        if (refusal.parameters().get("part") instanceof String part) {
            parameters.put("part", part);
        }
        return parameters;
    }

    private static String digest(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException("The page selection cannot be identified.", failure);
        }
    }

    private static int limit(final HttpServletRequest request) {
        final @Nullable String value = scalar(request, "limit");
        try {
            return value == null ? AgentReads.DEFAULT_LIMIT : Integer.parseInt(value);
        } catch (final NumberFormatException failure) {
            throw WorkRefusal.invalidPage();
        }
    }

    private static @Nullable String scalar(final HttpServletRequest request, final String key) {
        final String @Nullable [] values = request.getParameterValues(key);
        if (values == null) return null;
        if (values.length != 1 || values[0].isBlank()) throw WorkRefusal.invalidPage();
        return values[0];
    }

    private static List<String> values(final HttpServletRequest request, final String key) {
        final String @Nullable [] values = request.getParameterValues(key);
        if (values == null) return List.of();
        if (values.length > 200) throw WorkRefusal.invalidPage();
        for (final String value : values) {
            if (value.isBlank() || value.length() > 200) throw WorkRefusal.invalidPage();
            if (key.equals("repository")) {
                try {
                    Ids.name(value);
                } catch (final IllegalArgumentException failure) {
                    throw WorkRefusal.invalidPage();
                }
            }
        }
        return List.of(values);
    }
}
