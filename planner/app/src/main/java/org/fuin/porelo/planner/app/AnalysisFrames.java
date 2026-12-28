package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.contracts.planner.Analysis;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The analyses one stream has sent: each analysis not accepted once after the first board, and
 * after that each analysis again whenever it changed. The end its release proposes moves with the
 * clock at every read, which is no change.
 */
final class AnalysisFrames {

    private final Map<String, Analysis> sent = new HashMap<>();

    private boolean first = true;

    /**
     * Sends each analysis that changed since this stream sent it.
     *
     * @param emitter the stream
     * @param now the project's analyses as they stand, by id
     * @return whether any was sent
     * @throws IOException when the stream is gone
     */
    boolean send(final SseEmitter emitter, final Map<String, Analysis> now) throws IOException {
        boolean any = false;
        for (final Map.Entry<String, Analysis> each : now.entrySet()) {
            final Analysis analysis = each.getValue();
            final boolean skipped =
                    first
                            ? Analysis.StateWords.ACCEPTED.equals(analysis.state())
                                    || Analysis.StateWords.ENDED.equals(analysis.state())
                            : unchanged(sent.get(each.getKey()), analysis);
            if (!skipped) {
                emitter.send(
                        SseEmitter.event()
                                .name("analysis")
                                .data(analysis, MediaType.APPLICATION_JSON));
                any = true;
            }
            sent.put(each.getKey(), analysis);
        }
        first = false;
        return any;
    }

    /** Whether an analysis stands as it was sent, but for the end its release proposes. */
    private static boolean unchanged(final @Nullable Analysis before, final Analysis now) {
        return before != null
                && now.equals(
                        before.toBuilder()
                                .release(
                                        before.release().toBuilder()
                                                .until(now.release().until())
                                                .build())
                                .build());
    }
}
