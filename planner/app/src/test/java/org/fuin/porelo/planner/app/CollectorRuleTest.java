package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.Map;
import java.util.ServiceLoader;
import org.fuin.porelo.wire.CollectorRule;
import org.junit.jupiter.api.Test;

/** The rule the planner brings for the telemetry settings it hands to the adapters it starts. */
class CollectorRuleTest {

    /** The one rule on the class path, found as the wire's code finds it. */
    static CollectorRule found() {
        final var rules =
                ServiceLoader.load(CollectorRule.class).stream()
                        .map(ServiceLoader.Provider::get)
                        .toList();
        assertThat(rules).as("the rules the planner brings").hasSize(1);
        return rules.getFirst();
    }

    @Test
    void theRuleLeadsToTheCollectorOfTheSettingsAndNowhereWhenTheyAreOff() {
        // Harm: without a rule every adapter is started switched off, so a trace ends at the
        // planner; with one that overlooks the switch an adapter sends though telemetry is off.
        final CollectorRule rule = found();
        final String named = "http://127.0.0.1:9";
        assertThat(rule.collector(Map.of(TelemetrySwitch.ENDPOINT, named + "/")))
                .as("named")
                .isEqualTo(URI.create(named));
        assertThat(rule.collector(Map.of())).as("nothing named").isEqualTo(TelemetrySwitch.LOCAL);
        assertThat(
                        rule.collector(
                                Map.of(
                                        TelemetrySwitch.DISABLED,
                                        "true",
                                        TelemetrySwitch.ENDPOINT,
                                        named)))
                .as("switched off")
                .isNull();
    }
}
