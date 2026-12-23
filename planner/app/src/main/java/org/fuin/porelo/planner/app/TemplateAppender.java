package org.fuin.porelo.planner.app;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.opentelemetry.api.logs.LoggerProvider;
import io.opentelemetry.api.logs.Severity;

/**
 * Sends each line of the planner's own loggers as its fixed template, with the ids of its span:
 * never a value put into it nor what was thrown, since a tracker's or Git's words among them may
 * repeat a title or an address.
 */
final class TemplateAppender extends AppenderBase<ILoggingEvent> {

    private final LoggerProvider logs;

    private final TelemetrySwitch sending;

    /**
     * Makes the appender.
     *
     * @param logs takes the lines
     * @param sending whether they are sent
     */
    TemplateAppender(final LoggerProvider logs, final TelemetrySwitch sending) {
        this.logs = logs;
        this.sending = sending;
    }

    @Override
    protected void append(final ILoggingEvent line) {
        if (sending.on()) {
            logs.get(line.getLoggerName())
                    .logRecordBuilder()
                    .setTimestamp(line.getInstant())
                    .setSeverity(severity(line.getLevel()))
                    .setSeverityText(line.getLevel().toString())
                    .setBody(line.getMessage())
                    .emit();
        }
    }

    private static Severity severity(final Level level) {
        return switch (level.toInt()) {
            case Level.ERROR_INT -> Severity.ERROR;
            case Level.WARN_INT -> Severity.WARN;
            case Level.INFO_INT -> Severity.INFO;
            case Level.DEBUG_INT -> Severity.DEBUG;
            default -> Severity.TRACE;
        };
    }
}
