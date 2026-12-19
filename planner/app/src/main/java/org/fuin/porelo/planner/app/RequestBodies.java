package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Set;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a call's body strictly: bounded, one JSON object, no member twice. Each side reads its own
 * members out of it; a refusal never repeats what was sent.
 */
public final class RequestBodies {

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();

    private RequestBodies() {}

    /**
     * Reads a body of at most 65536 bytes as one JSON object.
     *
     * @param request the request
     * @return the object
     * @throws WorkRefusal {@code InvalidSettings} for a body that is larger or no JSON object
     */
    static JsonNode read(final HttpServletRequest request) {
        return read(request, 65536);
    }

    static JsonNode read(final HttpServletRequest request, final int most) {
        return object(readBytes(request, most));
    }

    static byte[] readBytes(final HttpServletRequest request, final int most) {
        try {
            if (request.getContentLengthLong() > most) {
                throw WorkRefusal.invalidSettings();
            }
            final byte[] bytes = request.getInputStream().readNBytes(most + 1);
            if (bytes.length > most) {
                throw WorkRefusal.invalidSettings();
            }
            return bytes;
        } catch (final IOException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    static JsonNode object(final byte[] bytes) {
        try {
            return checked(JSON.readTree(bytes));
        } catch (final JacksonException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /**
     * Reads a text as one JSON object.
     *
     * @param text the text
     * @return the object
     * @throws WorkRefusal {@code InvalidSettings} for a text that is no JSON object
     */
    static JsonNode object(final String text) {
        try {
            return checked(JSON.readTree(text));
        } catch (final JacksonException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    private static JsonNode checked(final @Nullable JsonNode body) {
        if (body == null || !body.isObject()) {
            throw WorkRefusal.invalidSettings();
        }
        return body;
    }

    /** Refuses a node that is no object or holds a member not allowed. */
    static void fields(final JsonNode node, final Set<String> allowed) {
        if (!node.isObject() || !allowed.containsAll(node.propertyNames())) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /** A member bound to the type the call's own body has; refused when it does not fit. */
    static <T> T bound(final JsonNode node, final Class<T> type) {
        try {
            return JSON.treeToValue(node, type);
        } catch (final JacksonException invalid) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /** A member that must be a text. */
    static String text(final JsonNode node, final String name) {
        final JsonNode value = node.path(name);
        if (!value.isString()) {
            throw WorkRefusal.invalidSettings();
        }
        return value.asString();
    }

    static JsonNode array(final JsonNode node, final String name) {
        final JsonNode value = node.path(name);
        if (!value.isArray()) {
            throw WorkRefusal.invalidSettings();
        }
        return value;
    }
}
