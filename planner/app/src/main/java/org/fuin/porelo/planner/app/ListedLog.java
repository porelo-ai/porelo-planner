package org.fuin.porelo.planner.app;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.Value;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.logs.data.Body;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.resources.Resource;
import org.jspecify.annotations.Nullable;

/** A log record as it leaves: with the listed attributes alone. */
final class ListedLog implements LogRecordData {

    private final LogRecordData log;

    private final Attributes attributes;

    /**
     * Wraps a record.
     *
     * @param log the record as it was made
     */
    ListedLog(final LogRecordData log) {
        this.log = log;
        this.attributes = TelemetryKeys.listed(log.getAttributes());
    }

    @Override
    public Resource getResource() {
        return log.getResource();
    }

    @Override
    public InstrumentationScopeInfo getInstrumentationScopeInfo() {
        return log.getInstrumentationScopeInfo();
    }

    @Override
    public long getTimestampEpochNanos() {
        return log.getTimestampEpochNanos();
    }

    @Override
    public long getObservedTimestampEpochNanos() {
        return log.getObservedTimestampEpochNanos();
    }

    @Override
    public SpanContext getSpanContext() {
        return log.getSpanContext();
    }

    @Override
    public Severity getSeverity() {
        return log.getSeverity();
    }

    @Override
    public @Nullable String getSeverityText() {
        return log.getSeverityText();
    }

    @Override
    @SuppressWarnings("deprecation") // The interface still asks for it.
    public Body getBody() {
        return log.getBody();
    }

    @Override
    public @Nullable Value<?> getBodyValue() {
        return log.getBodyValue();
    }

    @Override
    public Attributes getAttributes() {
        return attributes;
    }

    @Override
    public int getTotalAttributeCount() {
        return attributes.size();
    }
}
