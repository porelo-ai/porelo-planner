package org.fuin.porelo.planner.app;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.List;

/** Records every span while spans are sent and none else, so tracing costs nothing while off. */
final class SwitchedSampler implements Sampler {

    private final TelemetrySwitch sending;

    /**
     * Makes the sampler.
     *
     * @param sending whether spans are sent
     */
    SwitchedSampler(final TelemetrySwitch sending) {
        this.sending = sending;
    }

    @Override
    public SamplingResult shouldSample(
            final Context parent,
            final String traceId,
            final String name,
            final SpanKind kind,
            final Attributes attributes,
            final List<LinkData> links) {
        return sending.on() ? SamplingResult.recordAndSample() : SamplingResult.drop();
    }

    @Override
    public String getDescription() {
        return "SwitchedSampler";
    }
}
