package org.fuin.porelo.planner.app;

import io.micrometer.registry.otlp.AggregationTemporality;
import io.micrometer.registry.otlp.CompressionMode;
import io.micrometer.registry.otlp.OtlpConfig;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * How the measures are sent: as running totals, by the planner's switch and to its collector, never
 * by a variable of their own.
 *
 * @param to where the measures are sent
 * @param every how often
 * @param unit the unit a duration is sent in
 * @param of what sends them
 */
record MeasureExport(String to, Duration every, TimeUnit unit, Resource of) implements OtlpConfig {

    @Override
    public @Nullable String get(final String key) {
        return null;
    }

    @Override
    public String url() {
        return to;
    }

    @Override
    public Duration step() {
        return every;
    }

    @Override
    public TimeUnit baseTimeUnit() {
        return unit;
    }

    @Override
    public AggregationTemporality aggregationTemporality() {
        return AggregationTemporality.CUMULATIVE;
    }

    @Override
    public CompressionMode compressionMode() {
        return CompressionMode.NONE;
    }

    @Override
    public Map<String, String> headers() {
        return Map.of();
    }

    @Override
    public boolean publishMaxGaugeForHistograms() {
        // A measure of its own beside the duration, which the list does not name.
        return false;
    }

    @Override
    public Map<String, String> resourceAttributes() {
        final Map<String, String> said = new HashMap<>();
        TelemetryKeys.listed(of.getAttributes())
                .forEach((key, value) -> said.put(key.getKey(), value.toString()));
        return said;
    }
}
