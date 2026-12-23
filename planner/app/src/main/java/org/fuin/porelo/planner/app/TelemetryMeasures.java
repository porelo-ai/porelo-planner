package org.fuin.porelo.planner.app;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

/**
 * The measures the planner lets out, by the one list all of Porelo's parts share: a measure of
 * another name is never made, one of the list loses each label whose key is not listed, and each
 * duration is counted in the same buckets.
 */
final class TelemetryMeasures implements MeterFilter {

    static final String CALL = "http.server.request.duration";

    static final String PART = "planner.call.phase.duration";

    static final String ADAPTER = "planner.adapter.call.duration";

    static final String POLL = "planner.poll.duration";

    static final String SAVE = "planner.save.duration";

    static final String WHOLE_READ = "planner.whole_read.count";

    static final String HELD = "planner.outbox.held";

    /** The measures let out. */
    static final Set<String> LISTED = Set.of(CALL, PART, ADAPTER, POLL, SAVE, WHOLE_READ, HELD);

    /** The upper bounds all of Porelo's parts count a duration in, in nanoseconds. */
    private static final double[] BUCKETS =
            LongStream.of(
                            5, 10, 25, 50, 75, 100, 250, 500, 750, 1000, 2500, 5000, 7500, 10000,
                            30000, 60000, 300000)
                    .mapToDouble(millis -> Duration.ofMillis(millis).toNanos())
                    .toArray();

    @Override
    public Meter.Id map(final Meter.Id id) {
        final List<Tag> tags =
                id.getTags().stream()
                        .filter(tag -> TelemetryKeys.LISTED.contains(tag.getKey()))
                        .toList();
        return tags.size() == id.getTags().size() ? id : id.replaceTags(tags);
    }

    @Override
    public MeterFilterReply accept(final Meter.Id id) {
        return LISTED.contains(id.getName()) ? MeterFilterReply.NEUTRAL : MeterFilterReply.DENY;
    }

    @Override
    public DistributionStatisticConfig configure(
            final Meter.Id id, final DistributionStatisticConfig config) {
        return id.getType() == Meter.Type.TIMER
                ? DistributionStatisticConfig.builder()
                        .serviceLevelObjectives(BUCKETS)
                        .build()
                        .merge(config)
                : config;
    }
}
