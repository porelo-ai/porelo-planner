package org.fuin.porelo.planner.app;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Writes the local paths in a refusal's words relative to the base they were resolved from - the
 * home directory as {@code ~}, the state directory as {@code $XDG_STATE_HOME}, the data directory
 * that holds local projects' items as {@code $XDG_DATA_HOME} - so no absolute path, and with it no
 * account name, reaches an answer.
 */
final class LocalPaths {

    /** What a path under no known base is named instead of itself. */
    static final String OUTSIDE = "a path outside the home directory";

    /**
     * What a path's start may not follow: a word, another path or a variable that names a base, or
     * the dot of a relative path ({@code ./}, {@code ../}); a sentence's full stop or a dash right
     * before a path does not hide it.
     */
    private static final String NOT_CONTINUING = "(?<![\\w~$%/\\\\])(?<!(?:^|[\\s./\\\\])\\.)";

    /**
     * An absolute POSIX, drive or UNC path not continuing a word or another path, nor the {@code
     * //} of an address, taking along each word after a space that holds a separator, since it
     * continues a name with a space in it.
     */
    private static final Pattern ABSOLUTE =
            Pattern.compile(
                    NOT_CONTINUING
                            + "(?!(?<=:)//)(?:/|[A-Za-z]:\\\\|\\\\\\\\)[^\\s'\"]*"
                            + "(?: +[^\\s'\"/\\\\]*[/\\\\][^\\s'\"]*)*");

    /** The scheme and empty host of a file address, whose path is local. */
    private static final Pattern FILE_ADDRESS = Pattern.compile("(?i)\\bfile://(?=/)");

    /** Punctuation that ends a sentence or clause rather than the path before it. */
    private static final Pattern TRAILING = Pattern.compile("[.,;:)]+$");

    private static final Pattern UNSHOWN =
            Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Co}\\p{Cs}]");

    private final List<Base> bases;

    private record Base(Pattern start, String name) {}

    private LocalPaths(final List<Base> bases) {
        this.bases = bases;
    }

    /**
     * The bases of this platform, read from the planner's environment.
     *
     * @param environment the planner's environment
     * @return the paths' writer
     */
    static LocalPaths of(final Map<String, String> environment) {
        // In a fixed order, so a base that equals the home is named ~ on every run.
        final Map<String, String> named = new java.util.LinkedHashMap<>();
        named.put("XDG_STATE_HOME", "$XDG_STATE_HOME");
        named.put("XDG_DATA_HOME", "$XDG_DATA_HOME");
        named.put("HOME", "~");
        final List<Map.Entry<String, String>> found = new ArrayList<>();
        named.forEach(
                (variable, name) -> {
                    final String value = environment.get(variable);
                    final String plain = value == null ? null : plain(value);
                    if (plain != null) {
                        found.add(Map.entry(plain, name));
                    }
                });
        // The deepest base names a path, so a state directory under the home keeps its own name.
        found.sort(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().length()));
        final List<Base> bases = new ArrayList<>();
        for (final Map.Entry<String, String> base : found.reversed()) {
            final String end = "(?![^/\\s'\",;:)])";
            bases.add(
                    new Base(
                            Pattern.compile(NOT_CONTINUING + Pattern.quote(base.getKey()) + end),
                            base.getValue()));
        }
        return new LocalPaths(List.copyOf(bases));
    }

    /**
     * Writes the words with each path relative to its base, one under no base left unnamed, and
     * control and format characters replaced.
     *
     * @param words a check's or the system's words
     * @return the words an answer may carry
     */
    String relative(final String words) {
        // A file address names a local path; without its "//" the path is named as any other.
        String text =
                FILE_ADDRESS.matcher(UNSHOWN.matcher(words).replaceAll("?")).replaceAll("file:");
        for (final Base base : bases) {
            text = base.start().matcher(text).replaceAll(Matcher.quoteReplacement(base.name()));
        }
        return ABSOLUTE.matcher(text)
                .replaceAll(
                        path -> {
                            final Matcher trailing = TRAILING.matcher(path.group());
                            return Matcher.quoteReplacement(
                                    OUTSIDE + (trailing.find() ? trailing.group() : ""));
                        });
    }

    /**
     * A base in the form the checks print it, or null for one not worth naming: relative, or the
     * root, which every path lies under.
     */
    private static @Nullable String plain(final String value) {
        try {
            final Path path = Path.of(value);
            return path.isAbsolute() && path.getParent() != null ? path.toString() : null;
        } catch (final InvalidPathException invalid) {
            return null;
        }
    }
}
