package org.fuin.porelo.planner.app;

import java.net.URI;
import java.util.Map;
import org.fuin.porelo.wire.CollectorRule;
import org.jspecify.annotations.Nullable;

/**
 * Hands a collector's address on to an adapter exactly where the planner itself would send to it.
 * Found by {@link java.util.ServiceLoader}, so it is public and made without arguments.
 */
public final class AdapterCollectorRule implements CollectorRule {

    /** Makes the rule. */
    public AdapterCollectorRule() {
        // Nothing to keep.
    }

    @Override
    public @Nullable URI collector(final Map<String, String> settings) {
        return TelemetrySwitch.collector(settings);
    }
}
