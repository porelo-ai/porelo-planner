package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.planner.Analysis;
import org.fuin.porelo.contracts.planner.AnalysisRelease;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Which analyses a stream sends as the project's analyses are read anew at each wake. */
class AnalysisFramesTest {

    private static final String AT_FIRST = "2026-12-21T11:00:00Z";

    private static final String LATER = "2026-12-21T11:00:15Z";

    /** Counts what is sent. */
    private static final class Stream extends SseEmitter {
        final List<SseEventBuilder> sent = new ArrayList<>();

        @Override
        public void send(final SseEventBuilder event) {
            sent.add(event);
        }
    }

    private final Stream stream = new Stream();

    private final AnalysisFrames frames = new AnalysisFrames();

    /** Reads the analysis at a wake and answers how many frames the stream sent so far. */
    private int sentAfter(final Analysis analysis) throws Exception {
        frames.send(stream, Map.of(analysis.analysis(), analysis));
        return stream.sent.size();
    }

    private static Analysis analysis(final String state, final String until) {
        return new Analysis(
                "a1",
                List.of("ST1"),
                "analysis-a1",
                1,
                state,
                null,
                null,
                null,
                100,
                0,
                release(2, until),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                state.equals("MADE") ? "NOT_STARTED" : state,
                null,
                null,
                true,
                List.of(),
                List.of());
    }

    private static AnalysisRelease release(final long tasks, final String until) {
        return new AnalysisRelease("planner/analysis/a1", tasks, List.of(), true, until);
    }

    // Harm: every window reads and draws an analysis nobody changed at each wake of the stream.
    @ParameterizedTest
    @ValueSource(strings = {"MADE", "RUNNING", "STOPPED"})
    void anAnalysisIsSentOnceWhileOnlyTheClockMovesItsReleasesEnd(final String state)
            throws Exception {
        assertThat(sentAfter(analysis(state, AT_FIRST))).as("the first board's frame").isOne();

        assertThat(sentAfter(analysis(state, LATER))).as("no frame for the clock").isOne();
    }

    // Harm: the window goes on showing an analysis that changed since.
    @Test
    void anAnalysisIsSentAgainForEveryOtherChange() throws Exception {
        final Analysis first = analysis("MADE", AT_FIRST);
        sentAfter(first);

        assertThat(sentAfter(first.toBuilder().revision(2).build()))
                .as("its revision")
                .isEqualTo(2);
        assertThat(sentAfter(analysis("RUNNING", LATER))).as("its state").isEqualTo(3);
        assertThat(
                        sentAfter(
                                analysis("RUNNING", LATER).toBuilder()
                                        .release(release(4, LATER))
                                        .build()))
                .as("the tasks its release asks for")
                .isEqualTo(4);
    }

    // Harm: a window that opens is told every analysis the project ever finished.
    @Test
    void theFirstBoardLeavesOutAnAcceptedAndAnEndedAnalysis() throws Exception {
        assertThat(sentAfter(analysis("ACCEPTED", AT_FIRST))).as("accepted").isZero();
        final AnalysisFrames another = new AnalysisFrames();
        another.send(stream, Map.of("a1", analysis("ENDED", AT_FIRST)));
        assertThat(stream.sent).as("ended").isEmpty();
    }
}
