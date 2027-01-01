package org.fuin.porelo.planner.store.issues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.StageEntry;
import org.jspecify.annotations.Nullable;

/**
 * The comment that holds one stage of an issue: the marker line, one line of words for a person,
 * and its context as a JSON block. The comments are the course of the work a person reads; neither
 * the board nor any sum reads them.
 */
public final class StageComment {

    /** The first line of every stage comment, and of no other. */
    public static final String MARKER = "<!-- porelo:stage -->";

    /** The longest stage comment read; a longer one was not written by the planner. */
    public static final int LONGEST = CommentBlock.LONGEST;

    /** The stage context fields, in the order they are written. */
    private static final List<String> FIELDS =
            List.of("key", "stage", "result", "actor", "model", "effort");

    /** What an older comment may hold beside its context; it is left alone and not read. */
    private static final Set<String> IGNORED = Set.of("wall_min", "vm_min", "tokens", "base");

    private static final int MOST_TOKEN_KINDS = 32;

    /** The largest token count JSON carries exactly. */
    private static final long MOST_TOKENS = 9_007_199_254_740_991L;

    private static final Pattern WORD = Pattern.compile("[a-z][a-z_-]{0,31}");

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._-]{0,127}");

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:/-]{1,256}");

    private static final Pattern TOKEN_KIND = Pattern.compile("[a-z][a-z0-9_]{0,63}");

    private StageComment() {}

    /** What a comment holds, once it is known to be a stage comment. */
    public sealed interface Read {}

    /**
     * A stage comment read whole.
     *
     * @param entry the stage context, with its figures ignored
     * @param end when it ended: the comment's {@code createdAt}
     */
    public record Stage(StageEntry entry, Instant end) implements Read {}

    /**
     * A comment that starts as a stage comment but cannot be read as one, such as one edited by
     * hand.
     *
     * @param fault what is wrong, in fixed words naming the comment, never its text
     */
    public record Broken(String fault) implements Read {}

    /**
     * Writes a stage as its comment.
     *
     * @param entry the stage
     * @return the comment's text
     * @throws IllegalArgumentException when a value cannot be carried by a comment
     */
    public static String write(final StageEntry entry) {
        checked(entry);
        final ObjectNode node = CommentBlock.object();
        node.put("key", entry.key());
        node.put("stage", entry.stage());
        node.put("result", entry.result());
        node.put("actor", entry.actor());
        node.put("model", entry.model());
        node.put("effort", entry.effort());
        return CommentBlock.write(MARKER, entry.stage() + ": " + entry.result(), node);
    }

    /**
     * Reads a comment as a stage comment.
     *
     * @param comment the comment
     * @return the stage, or what is broken in it, or empty when it is no stage comment
     */
    public static Optional<Read> read(final CommentView comment) {
        return CommentBlock.read(comment.body(), MARKER).map(block -> read(comment, block));
    }

    private static Read read(final CommentView comment, final CommentBlock block) {
        final JsonNode node = block.node();
        if (node == null) {
            return broken(comment, block.fault());
        }
        final StageEntry entry = entry(node);
        return entry == null
                ? broken(comment, "holds a field or a value a stage cannot have")
                : new Stage(entry, comment.createdAt());
    }

    private static Broken broken(final CommentView comment, final String what) {
        return new Broken(
                CommentBlock.name(comment, "stage") + " " + what + "; it is not read as a stage");
    }

    /** The stage a JSON block holds, or null when a field or a value is not one a stage has. */
    private static @Nullable StageEntry entry(final JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        final Set<String> names = new HashSet<>();
        node.properties().forEach(field -> names.add(field.getKey()));
        names.removeAll(IGNORED);
        if (!names.equals(new HashSet<>(FIELDS))) {
            return null;
        }
        final String key = text(node.get("key"));
        final String stage = text(node.get("stage"));
        final String result = text(node.get("result"));
        final String actor = text(node.get("actor"));
        final JsonNode model = node.get("model");
        final JsonNode effort = node.get("effort");
        if (key == null
                || stage == null
                || result == null
                || actor == null
                || !model.isNull() && !model.isTextual()
                || !effort.isNull() && !effort.isTextual()) {
            return null;
        }
        final StageEntry entry;
        try {
            entry =
                    new StageEntry(
                            key,
                            stage,
                            result,
                            actor,
                            model.isNull() ? null : model.asText(),
                            effort.isNull() ? null : effort.asText(),
                            0,
                            0,
                            Map.of());
            checked(entry);
        } catch (final IllegalArgumentException e) {
            return null;
        }
        return entry;
    }

    private static @Nullable String text(final @Nullable JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    /** Refuses a value the comment's shape cannot carry. */
    private static void checked(final StageEntry entry) {
        final @Nullable String model = entry.model();
        final @Nullable String effort = entry.effort();
        final boolean plain =
                KEY.matcher(entry.key()).matches()
                        && WORD.matcher(entry.stage()).matches()
                        && WORD.matcher(entry.result()).matches()
                        && WORD.matcher(entry.actor()).matches()
                        && (model == null || NAME.matcher(model).matches())
                        && (effort == null || NAME.matcher(effort).matches())
                        && entry.tokens().size() <= MOST_TOKEN_KINDS;
        if (!plain) {
            throw new IllegalArgumentException(
                    "A stage names a key, kind, result, actor, model, effort or token kind the"
                            + " stage comment cannot carry");
        }
        entry.tokens()
                .forEach(
                        (kind, count) -> {
                            if (!TOKEN_KIND.matcher(kind).matches() || count > MOST_TOKENS) {
                                throw new IllegalArgumentException(
                                        "A stage names a token kind or count the stage comment"
                                                + " cannot carry");
                            }
                        });
    }
}
