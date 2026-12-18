package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.planner.store.CallHold;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Guards which calls take what is held for saves: those that can save, and none that reads. */
class SaveHoldsTest {

    private static boolean openDuring(final String method, final String path) throws Exception {
        final AtomicBoolean open = new AtomicBoolean();
        new SaveHolds(System::nanoTime)
                .doFilter(
                        new MockHttpServletRequest(method, path),
                        new MockHttpServletResponse(),
                        (request, response) -> open.set(CallHold.isOpen()));
        assertThat(CallHold.isOpen()).as("closed after the call").isFalse();
        return open.get();
    }

    @Test
    void aCallThatCanSaveOpensAHoldAndAReadOpensNone() throws Exception {
        // Harm: a read answered from a held token after a lock; a save asking the helper each time.
        for (final String method : new String[] {"POST", "PUT", "PATCH", "DELETE"}) {
            assertThat(openDuring(method, "/projects/alpha/moves")).as(method).isTrue();
        }
        assertThat(openDuring("GET", "/projects/alpha/board")).as("GET").isFalse();
        assertThat(openDuring("POST", "/projects/alpha/query")).as("a question").isFalse();
        assertThat(openDuring("POST", "/projects/alpha/query/plans"))
                .as("a question about the plans")
                .isFalse();
    }

    @Test
    void aCallThatFailsClosesItsHold() {
        // Harm: the next call on the thread, a poll among them, taken for one that saves.
        assertThatThrownBy(
                        () ->
                                new SaveHolds(System::nanoTime)
                                        .doFilter(
                                                new MockHttpServletRequest("POST", "/projects/a"),
                                                new MockHttpServletResponse(),
                                                (request, response) -> {
                                                    throw new IllegalStateException("echo marker");
                                                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(CallHold.isOpen()).isFalse();
    }
}
