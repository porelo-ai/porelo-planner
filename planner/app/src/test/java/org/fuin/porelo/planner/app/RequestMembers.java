package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The members of the request bodies as the description names them, each by its place: {@code 0} for
 * a list's element and {@code *} for a member of a free name.
 */
final class RequestMembers {

    private static final String ELEMENT = "0";

    private static final String ANY = "*";

    private static final JsonNode DESCRIPTION = read();

    private RequestMembers() {}

    private static JsonNode read() {
        try (InputStream described =
                Objects.requireNonNull(
                        RequestMembers.class
                                .getClassLoader()
                                .getResourceAsStream(DescriptionController.RESOURCE))) {
            return new ObjectMapper().readTree(described);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Every operation with a body, as {@code <method> <path>}. */
    static Set<String> operations() {
        final Set<String> operations = new TreeSet<>();
        for (final Map.Entry<String, JsonNode> path : DESCRIPTION.path("paths").properties()) {
            for (final Map.Entry<String, JsonNode> method : path.getValue().properties()) {
                final JsonNode body = method.getValue().path("requestBody");
                // A file sent as the body has no members.
                if (!body.isMissingNode()
                        && !body.path("content").has("application/octet-stream")) {
                    operations.add(method.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey());
                }
            }
        }
        return operations;
    }

    /** The members of a form's operation, those of each form it takes. */
    static Set<List<String>> of(final RequestBodiesCorpus.Form form) {
        final Set<List<String>> members = new LinkedHashSet<>();
        final JsonNode body =
                resolved(
                        DESCRIPTION
                                .path("paths")
                                .path(form.operation())
                                .path(form.method().toLowerCase(Locale.ROOT))
                                .path("requestBody"));
        walk(body.path("content").path("application/json").path("schema"), List.of(), members);
        return members;
    }

    private static JsonNode resolved(final JsonNode node) {
        JsonNode found = node;
        while (found.has("$ref")) {
            found = DESCRIPTION.at(found.path("$ref").asText().substring(1));
        }
        return found;
    }

    private static void walk(
            final JsonNode given, final List<String> at, final Set<List<String>> members) {
        final JsonNode schema = resolved(given);
        for (final String several : List.of("allOf", "oneOf", "anyOf")) {
            schema.path(several).forEach(one -> walk(one, at, members));
        }
        for (final Map.Entry<String, JsonNode> member : schema.path("properties").properties()) {
            final List<String> place = with(at, member.getKey());
            members.add(place);
            walk(member.getValue(), place, members);
        }
        if (schema.has("items")) {
            walk(schema.get("items"), with(at, ELEMENT), members);
        }
        if (schema.path("additionalProperties").isObject()) {
            walk(schema.get("additionalProperties"), with(at, ANY), members);
        }
    }

    private static List<String> with(final List<String> at, final String step) {
        final List<String> place = new ArrayList<>(at);
        place.add(step);
        return place;
    }

    /**
     * The place in a body of the object a described member stands in, or null where it has none.
     */
    static @Nullable List<Object> place(
            final tools.jackson.databind.JsonNode body, final List<String> member) {
        final List<Object> place = filled(body, member.subList(0, member.size() - 1));
        tools.jackson.databind.JsonNode node = body;
        for (final Object step : place) {
            node = step instanceof final Integer index ? node.get(index) : node.get((String) step);
            if (node == null) {
                return null;
            }
        }
        return node.isObject() ? place : null;
    }

    /** A described place with the first name a body has for each free one. */
    static List<Object> filled(
            final tools.jackson.databind.JsonNode body, final List<String> described) {
        final List<Object> place = new ArrayList<>();
        tools.jackson.databind.JsonNode node = body;
        for (final String step : described) {
            if (step.equals(ELEMENT)) {
                place.add(0);
                node = node.path(0);
            } else {
                final String name =
                        step.equals(ANY) && !node.isEmpty()
                                ? node.propertyNames().iterator().next()
                                : step;
                place.add(name);
                node = node.path(name);
            }
        }
        return place;
    }
}
