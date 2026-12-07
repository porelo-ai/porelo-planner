package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/** Guards that a read of what the work record holds logs no line about its time. */
class CallTimesLogTest {

    @TempDir Path directory;

    private final Logger logger = (Logger) LoggerFactory.getLogger(WorkRecord.class);

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void listen() {
        lines.start();
        logger.addAppender(lines);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(lines);
    }

    @Test
    void aReadOfWhatIsHeldLogsNoTimes() {
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(session -> session.read());
        }

        assertThat(lines.list)
                .as("a board answer at every poll would push the log's history out")
                .noneMatch(event -> event.getFormattedMessage().contains(" took "));
    }
}
