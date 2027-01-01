package org.fuin.porelo.planner.store.issues;

import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The comment that keeps what one run of a task added to an issue: the marker line, one line of
 * words for a person, and the entry as a JSON block. The issue's figures comments are the only
 * memory of what was added to its number fields.
 */
public final class FiguresComment {

    /** The first line of every figures comment, and of no other. */
    public static final String MARKER = "<!-- porelo:figures -->";

    private FiguresComment() {}

    /** What a comment holds, once it is known to be a figures comment. */
    public sealed interface Read {}

    /**
     * A figures comment read whole.
     *
     * @param entry what it keeps
     */
    public record Kept(FiguresEntry entry) implements Read {}

    /**
     * A comment that starts as a figures comment but cannot be read as one, such as one edited by
     * hand.
     *
     * @param fault what is wrong, in fixed words naming the comment, never its text
     */
    public record Broken(String fault) implements Read {}

    /**
     * Writes an entry as its comment.
     *
     * @param entry the entry
     * @return the comment's text
     */
    public static String write(final FiguresEntry entry) {
        final Double minutes = entry.minutes();
        final Long tokens = entry.tokens();
        final String figures =
                Stream.<@Nullable String>of(
                                minutes == null ? null : Math.round(minutes) + " minutes",
                                tokens == null ? null : tokens + " new tokens")
                        .filter(java.util.Objects::nonNull)
                        .collect(Collectors.joining(", "));
        return CommentBlock.write(
                MARKER, figures.isEmpty() ? "Work" : "Work: " + figures, entry.json());
    }

    /**
     * Reads a comment as a figures comment.
     *
     * @param comment the comment
     * @return the entry, or what is broken in it, or empty when it is no figures comment
     */
    public static Optional<Read> read(final CommentView comment) {
        return CommentBlock.read(comment.body(), MARKER).map(block -> read(comment, block));
    }

    private static Read read(final CommentView comment, final CommentBlock block) {
        final var node = block.node();
        if (node == null) {
            return new Broken(CommentBlock.name(comment, "figures") + " " + block.fault());
        }
        try {
            return new Kept(FiguresEntry.read(node));
        } catch (final IllegalArgumentException e) {
            return new Broken(
                    CommentBlock.name(comment, "figures")
                            + " holds a field or a value a run's figures cannot have");
        }
    }
}
