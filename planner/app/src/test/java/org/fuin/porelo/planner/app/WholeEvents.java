package org.fuin.porelo.planner.app;

import java.io.UnsupportedEncodingException;
import org.springframework.mock.web.MockHttpServletResponse;

/** Reads a stream's answer while it is still being written. */
final class WholeEvents {

    private WholeEvents() {}

    /**
     * The stream up to its last whole event. The answer grows byte by byte, so an event is read
     * only once the blank line that ends it came.
     *
     * @param events the stream's answer
     * @return the whole events, empty before the first
     */
    static String of(final MockHttpServletResponse events) {
        try {
            final String sent = events.getContentAsString();
            final int end = sent.lastIndexOf("\n\n");
            return end < 0 ? "" : sent.substring(0, end + 2);
        } catch (final UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
