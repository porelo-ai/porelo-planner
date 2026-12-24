package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * The file a caller sent to be attached, whole and within its type's limit; it is there while its
 * call is served and no longer. No caller can set a request's attribute, let alone one of this
 * type.
 *
 * @param path the file
 * @param type its type, one the project's tracker takes
 */
record AttachedFile(Path path, String type) {

    /** The attribute the file is kept under. */
    static final String ATTRIBUTE = AttachedFile.class.getName();

    /**
     * The file a request brought.
     *
     * @param request the request
     * @return the file, or null when the request brought none
     */
    static @Nullable AttachedFile of(final HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof final AttachedFile file ? file : null;
    }
}
