package org.fuin.porelo.planner.store.git;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A program's text - Git's, or one about a run of Porelo - without the secrets and the local paths
 * it may hold, so it can be logged or shown.
 */
public final class ScrubbedText {

    /**
     * User info in a URL, or before an scp-like host, up to its last {@code @} before the host,
     * whatever it holds short of a blank, so a slash, a quote or an {@code @} in a password goes
     * too; a query; and the token forms forges hand out, which Git may echo in an error.
     */
    private static final Pattern SECRET =
            Pattern.compile(
                    "(?<=://)\\S*@(?=[A-Za-z0-9\\[])"
                            + "|(?<![\\w.~/-])[\\w.~-]+:(?!//)\\S*@(?=[^\\s'\"@/]+:)"
                            + "|(?<=[\\w/.~-])\\?[^\\s'\"]*=[^\\s'\"]*"
                            + "|\\b(?:gh[pousr]_|github_pat_|glpat-)[A-Za-z0-9_-]+");

    /**
     * An authorization header with its scheme, if it names one, and every credential after it to
     * the line's end, since a Digest header carries its response in its last field.
     */
    private static final Pattern AUTHORIZATION =
            Pattern.compile(
                    "(?<header>(?i:(?:proxy-)?authorization):[ \\t]*)"
                            + "(?<scheme>\\S+)(?<credentials>[ \\t]+[^\\r\\n]*)?");

    /** A local path in quotes, taken whole, blanks and all: Git quotes the paths it names. */
    private static final Pattern QUOTED_PATH =
            Pattern.compile("(['\"])(?:file://|~/|/|[A-Za-z]:[\\\\/]|\\\\\\\\)[^'\"\\r\\n]*\\1");

    /**
     * A Windows path not in quotes, a drive's or a share's with either separator: a blank in an
     * account's name does not end it, so it runs to the line's end, or to the {@code ': } that
     * closes the path in Git's own messages.
     */
    private static final Pattern WINDOWS_PATH =
            Pattern.compile(
                    "(?<![\\w/.~:-])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|//(?=[^\\s'\"/]+/))"
                            + "(?:(?!': )[^\\r\\n])*");

    /** A file URL, or a path from the home directory. */
    private static final Pattern HOME_PATH =
            Pattern.compile("file://[^\\s'\"]*|(?<![\\w/.~-])~/[^\\s'\"]+");

    /** An absolute Unix path not in quotes; never a URL's path after its host. */
    private static final Pattern UNIX_PATH = Pattern.compile("(?<![\\w/.~-])/(?!/)[^\\s'\"]+");

    private ScrubbedText() {}

    /**
     * Takes every secret form and every local path Git may echo out of a text.
     *
     * @param text the text, if any
     * @return the text with each secret replaced by {@code ***} and each local path by {@code
     *     <path>}
     */
    public static String of(final @Nullable String text) {
        // Secrets first: a path taken out of a URL could take its '@' and leave its password.
        return UNIX_PATH.matcher(withoutLocalPaths(withoutSecrets(text))).replaceAll("<path>");
    }

    /**
     * Takes every local path out of a text but an unquoted absolute Unix one, which in a planning
     * index's fault is a pointer to a field, such as {@code /size}: a quoted path, a Windows path,
     * a file URL and a path from the home directory.
     *
     * @param text the text
     * @return the text with each such path replaced by {@code <path>}
     */
    private static String withoutLocalPaths(final String text) {
        final String unquoted = QUOTED_PATH.matcher(text).replaceAll("$1<path>$1");
        final String noWindows = WINDOWS_PATH.matcher(unquoted).replaceAll("<path>");
        return HOME_PATH.matcher(noWindows).replaceAll("<path>");
    }

    /**
     * Takes every secret form Git may echo out of a text, and leaves its paths, for a text whose
     * slashes name fields rather than files.
     *
     * @param text the text, if any
     * @return the text, stripped, with each secret replaced by {@code ***}
     */
    private static String withoutSecrets(final @Nullable String text) {
        if (text == null) {
            return "";
        }
        final String noSecrets = SECRET.matcher(text.strip()).replaceAll("***");
        return AUTHORIZATION
                .matcher(noSecrets)
                .replaceAll(
                        match ->
                                Matcher.quoteReplacement(
                                        match.group("header")
                                                + (match.group("credentials") == null
                                                        ? "***"
                                                        : match.group("scheme") + " ***")));
    }
}
