package org.fuin.porelo.planner.app;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;

/**
 * Sends each span with the listed attributes alone, while the switch is on: no words of an error in
 * its status or an event, no attribute on a link and no trace state, which the caller chose.
 *
 * <p>It wraps the exporter since a span's processor can take nothing off a span.
 */
final class ListedSpans implements SpanExporter {

    private final SpanExporter to;

    private final TelemetrySwitch sending;

    /**
     * Makes the exporter.
     *
     * @param to sends the spans
     * @param sending whether they are sent
     */
    ListedSpans(final SpanExporter to, final TelemetrySwitch sending) {
        this.to = to;
        this.sending = sending;
    }

    @Override
    public CompletableResultCode export(final Collection<SpanData> spans) {
        if (!sending.on()) {
            return CompletableResultCode.ofSuccess();
        }
        final CompletableResultCode sent =
                to.export(spans.stream().<SpanData>map(Listed::new).toList());
        sent.whenComplete(
                () -> {
                    if (!sent.isSuccess()) {
                        sending.lost();
                    }
                });
        return sent;
    }

    @Override
    public CompletableResultCode flush() {
        return to.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return to.shutdown();
    }

    private static SpanContext plain(final SpanContext given) {
        return given.getTraceState().isEmpty()
                ? given
                : SpanContext.create(
                        given.getTraceId(),
                        given.getSpanId(),
                        given.getTraceFlags(),
                        TraceState.getDefault());
    }

    /** A span as it leaves. */
    private static final class Listed extends DelegatingSpanData {

        private final Attributes attributes;

        private final List<EventData> events;

        private final List<LinkData> links;

        Listed(final SpanData span) {
            super(span);
            this.attributes = TelemetryKeys.listed(span.getAttributes());
            this.events =
                    span.getEvents().stream()
                            .map(
                                    event ->
                                            EventData.create(
                                                    event.getEpochNanos(),
                                                    event.getName(),
                                                    TelemetryKeys.listed(event.getAttributes())))
                            .toList();
            this.links =
                    span.getLinks().stream()
                            .map(link -> LinkData.create(plain(link.getSpanContext())))
                            .toList();
        }

        @Override
        public SpanContext getSpanContext() {
            return plain(super.getSpanContext());
        }

        @Override
        public SpanContext getParentSpanContext() {
            return plain(super.getParentSpanContext());
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public int getTotalAttributeCount() {
            return attributes.size();
        }

        @Override
        public List<EventData> getEvents() {
            return events;
        }

        @Override
        public List<LinkData> getLinks() {
            return links;
        }

        @Override
        public StatusData getStatus() {
            return StatusData.create(super.getStatus().getStatusCode(), "");
        }
    }
}
