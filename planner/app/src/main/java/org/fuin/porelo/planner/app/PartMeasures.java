package org.fuin.porelo.planner.app;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.CallPhases;

/**
 * Measures how long each part of the calls took, by route.
 *
 * @param measures takes the durations
 */
record PartMeasures(MeterRegistry measures) implements CallLog.Parts {

    @Override
    public void took(final String route, final CallPhases.Part part, final long nanos) {
        Timer.builder(TelemetryMeasures.PART)
                .tag(TelemetryKeys.ROUTE, route)
                .tag(TelemetryKeys.PART, part.key())
                .register(measures)
                .record(nanos, TimeUnit.NANOSECONDS);
    }
}
