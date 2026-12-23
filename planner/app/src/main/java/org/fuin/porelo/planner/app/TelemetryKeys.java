package org.fuin.porelo.planner.app;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Traces;

/**
 * The attribute keys the planner lets out, on spans, their events, the resource, measures and log
 * lines: the planner's part of the one list all of Porelo's parts share. Every other key is dropped
 * before it is sent, whoever set it.
 */
final class TelemetryKeys {

    static final String ROUTE = "http.route";

    static final String METHOD = "http.request.method";

    static final String STATUS = "http.response.status_code";

    static final String ERROR = "error.type";

    static final String PART = Traces.Fact.PART.key();

    static final String OUTCOME = Traces.Fact.OUTCOME.key();

    static final String SYSTEM = "rpc.system";

    /** The keys let out. */
    static final Set<String> LISTED =
            Stream.concat(
                            Stream.of(Traces.Fact.values()).map(Traces.Fact::key),
                            Stream.of(
                                    ROUTE,
                                    METHOD,
                                    STATUS,
                                    ERROR,
                                    SYSTEM,
                                    "service.name",
                                    "service.version",
                                    "service.instance.id",
                                    "telemetry.sdk.language",
                                    "telemetry.sdk.name",
                                    "telemetry.sdk.version"))
                    .collect(Collectors.toUnmodifiableSet());

    private TelemetryKeys() {}

    /**
     * Takes off every attribute whose key is not listed.
     *
     * @param given the attributes as they were set
     * @return the listed ones
     */
    static Attributes listed(final Attributes given) {
        return given.toBuilder().removeIf(TelemetryKeys::unlisted).build();
    }

    private static boolean unlisted(final AttributeKey<?> key) {
        return !LISTED.contains(key.getKey());
    }
}
