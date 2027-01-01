package org.fuin.porelo.planner.store.issues;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The form of a comment the planner keeps a record in: a marker line, one line of words for a
 * person, and one JSON block.
 *
 * @param node the block's JSON, or null when it cannot be read
 * @param fault what is wrong, in words that follow the comment's name; empty when it was read
 */
record CommentBlock(@Nullable JsonNode node, String fault) {

    /** The longest comment read; a longer one was not written by the planner. */
    static final int LONGEST = 16_384;

    /** A node id as the tracker gives it; anything else is not named in a fault. */
    private static final Pattern NODE_ID = Pattern.compile("[A-Za-z0-9_=-]{1,128}");

    private static final String OPENING = "```json";

    private static final String CLOSING = "```";

    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * Writes a record as its comment.
     *
     * @param marker the kind's marker line
     * @param words the line for a person
     * @param node the record
     * @return the comment's text
     * @throws IllegalArgumentException when it would be longer than one is read
     */
    static String write(final String marker, final String words, final ObjectNode node) {
        final String json;
        try {
            // A fixed line feed, so the comment is the same on every system.
            json =
                    JSON.writer(
                                    new DefaultPrettyPrinter()
                                            .withObjectIndenter(new DefaultIndenter("  ", "\n")))
                            .writeValueAsString(node);
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException("A tree of plain values is always written", e);
        }
        final String comment = String.join("\n", marker, words, OPENING, json, CLOSING) + "\n";
        if (comment.length() > LONGEST) {
            throw new IllegalArgumentException(
                    "The comment would be longer than " + LONGEST + " characters");
        }
        return comment;
    }

    /**
     * Reads a comment's block.
     *
     * @param body the comment's text
     * @param marker the kind's marker line
     * @return the block, or what is wrong with it, or empty for a comment of another kind
     */
    static Optional<CommentBlock> read(final String body, final String marker) {
        if (!body.startsWith(marker + "\n") && !body.startsWith(marker + "\r\n")) {
            return Optional.empty();
        }
        if (body.length() > LONGEST) {
            return broken("is longer than " + LONGEST + " characters");
        }
        final List<String> lines = List.of(body.replace("\r\n", "\n").split("\n", -1));
        int close = -1;
        for (int at = 3; at < lines.size(); at++) {
            if (lines.get(at).equals(CLOSING)) {
                close = at;
                break;
            }
        }
        if (lines.size() < 4
                || !lines.get(2).equals(OPENING)
                || close < 0
                || lines.subList(close + 1, lines.size()).stream().anyMatch(l -> !l.isBlank())) {
            return broken("does not hold one JSON block after its words");
        }
        try {
            return Optional.of(
                    new CommentBlock(
                            JSON.readTree(String.join("\n", lines.subList(3, close))), ""));
        } catch (final JsonProcessingException e) {
            return broken("holds JSON that cannot be read");
        }
    }

    /**
     * Names a comment in a fault by its kind and, when it is one a tracker gives, its id.
     *
     * @param comment the comment
     * @param kind the kind, such as {@code stage}
     * @return the name, never the comment's text
     */
    static String name(final CommentView comment, final String kind) {
        final String id = comment.id();
        return NODE_ID.matcher(id).matches()
                ? "The " + kind + " comment " + id
                : "A " + kind + " comment";
    }

    /** An empty JSON object to fill. */
    static ObjectNode object() {
        return JSON.createObjectNode();
    }

    private static Optional<CommentBlock> broken(final String fault) {
        return Optional.of(new CommentBlock(null, fault));
    }
}
