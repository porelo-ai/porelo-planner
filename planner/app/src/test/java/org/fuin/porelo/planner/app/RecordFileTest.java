package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** The work record's file guard let go of. */
class RecordFileTest {

    @Test
    void aLockWhoseReleaseFailsStillHasItsChannelClosed() {
        // Harm: the channel stays open and holds the lock, so a second planner is held off until
        // the first exits.
        final AtomicBoolean channelClosed = new AtomicBoolean();
        final IOException refused = new IOException("release refused");

        final IOException thrown =
                catchThrowableOfType(
                        IOException.class,
                        () ->
                                ProjectFiles.closed(
                                        () -> {
                                            throw refused;
                                        },
                                        () -> channelClosed.set(true)));

        assertThat(channelClosed).as("the channel closed all the same").isTrue();
        assertThat(thrown).as("the lock's failure told").isSameAs(refused);
    }
}
