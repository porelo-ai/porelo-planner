package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** How the planner ends a window's stream that the container already ended. */
class EventsEndTest {

    /**
     * A stream the container ended after an error: completing it again throws, as Tomcat's does.
     */
    private static final class Lost extends SseEmitter {

        private final AtomicInteger completions = new AtomicInteger();

        @Override
        public synchronized void complete() {
            completions.incrementAndGet();
            throw new IllegalStateException(
                    "A non-container (application) thread attempted to use the AsyncContext after an"
                            + " error had occurred");
        }
    }

    @Test
    void aStreamTheContainerEndedAfterAnErrorIsEndedQuietly() {
        // Harm: a stack trace in the person's planner log for every window stream that was lost.
        final Lost lost = new Lost();

        assertThatCode(() -> EventsController.ended(lost))
                .as("ending a stream already ended")
                .doesNotThrowAnyException();
        assertThatCode(
                        () ->
                                EventsController.failed(
                                        lost, new IllegalStateException("the board's read failed")))
                .as("telling a refusal in a stream already ended")
                .doesNotThrowAnyException();
    }
}
