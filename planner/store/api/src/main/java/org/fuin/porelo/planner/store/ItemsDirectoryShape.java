package org.fuin.porelo.planner.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/** The rule a text follows to name a directory the planner keeps items in. */
public final class ItemsDirectoryShape {

    /** The longest directory taken, in bytes of UTF-8. */
    public static final int MOST_PATH_BYTES = 4095;

    /** Why a directory is refused: the text is no absolute path in normal form. */
    public static final String NOT_NORMAL = "The path is not an absolute path in normal form.";

    /** Why a directory is refused: the text is too long. */
    public static final String TOO_LONG =
            "The path is longer than " + MOST_PATH_BYTES + " bytes in UTF-8.";

    private ItemsDirectoryShape() {}

    /**
     * The text as a directory when it has the shape of one.
     *
     * @param text the text
     * @return the directory, or null
     */
    public static @Nullable Path shaped(final String text) {
        return shapeFault(text) == null ? Path.of(text) : null;
    }

    /**
     * Why a text is no directory of the planner's rule, in one of the fixed phrases, or null when
     * it is one: an absolute path in normal form of at most {@link #MOST_PATH_BYTES} bytes in
     * UTF-8, without a control or bidirectional character or an unpaired surrogate, without white
     * space at either end.
     *
     * @param text the text
     * @return the phrase, or null
     */
    public static @Nullable String shapeFault(final String text) {
        if (text.getBytes(StandardCharsets.UTF_8).length > MOST_PATH_BYTES) {
            return TOO_LONG;
        }
        // White space at the start leaves no absolute path.
        if (text.isEmpty() || !plain(text) || blank(text.codePointBefore(text.length()))) {
            return NOT_NORMAL;
        }
        final Path directory;
        try {
            directory = Path.of(text);
        } catch (final InvalidPathException e) {
            return NOT_NORMAL;
        }
        return directory.isAbsolute()
                        && directory.equals(directory.normalize())
                        && directory.toString().equals(text)
                ? null
                : NOT_NORMAL;
    }

    private static boolean plain(final String text) {
        return text.codePoints()
                .noneMatch(
                        c ->
                                c < 0x20
                                        || (c >= 0x7f && c <= 0x9f)
                                        || c == 0x2028
                                        || c == 0x2029
                                        || (c >= 0x202a && c <= 0x202e)
                                        || (c >= 0x2066 && c <= 0x2069)
                                        // An unpaired surrogate is answered as its own code point.
                                        || (c >= 0xd800 && c <= 0xdfff));
    }

    private static boolean blank(final int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
