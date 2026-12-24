package org.fuin.porelo.planner.app;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** The media types of attached files, told from a name's ending where nobody names one. */
final class MediaTypes {

    /** What a file of no known type is answered as. */
    static final String BYTES = "application/octet-stream";

    private static final Pattern PLAIN =
            Pattern.compile(
                    "[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}",
                    Pattern.CASE_INSENSITIVE);

    /** Kept here, since the platform's own table differs from one computer to the next. */
    private static final Map<String, String> BY_ENDING =
            Map.ofEntries(
                    Map.entry("png", "image/png"),
                    Map.entry("gif", "image/gif"),
                    Map.entry("jpg", "image/jpeg"),
                    Map.entry("jpeg", "image/jpeg"),
                    Map.entry("svg", "image/svg+xml"),
                    Map.entry("webp", "image/webp"),
                    Map.entry("bmp", "image/bmp"),
                    Map.entry("tif", "image/tiff"),
                    Map.entry("tiff", "image/tiff"),
                    Map.entry("mp4", "video/mp4"),
                    Map.entry("mov", "video/quicktime"),
                    Map.entry("webm", "video/webm"),
                    Map.entry("pdf", "application/pdf"),
                    Map.entry("zip", "application/zip"),
                    Map.entry("gz", "application/gzip"),
                    Map.entry("json", "application/json"),
                    Map.entry("txt", "text/plain"),
                    Map.entry("log", "text/plain"),
                    Map.entry("md", "text/markdown"),
                    Map.entry("csv", "text/csv"));

    private MediaTypes() {}

    /**
     * The type a file's name tells by its ending.
     *
     * @param name the name
     * @return the type, or null when the ending tells none
     */
    static @Nullable String of(final String name) {
        final int dot = name.lastIndexOf('.');
        return dot < 0 ? null : BY_ENDING.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Whether a type is a bare {@code type/subtype}, without parameters.
     *
     * @param type the type
     * @return true for one that may stand in an answer's header
     */
    static boolean plain(final String type) {
        return PLAIN.matcher(type).matches();
    }
}
