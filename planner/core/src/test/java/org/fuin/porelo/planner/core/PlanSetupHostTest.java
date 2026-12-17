package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.junit.jupiter.api.Test;

/** A plan's setup takes only a host id a plan's mark reads back as the same. */
class PlanSetupHostTest {

    private static PlanSetup setup(final String host) {
        return new PlanSetup(
                new FakePlanCodec(),
                (plan, work, at, now) -> {
                    throw new UnsupportedOperationException("not placed here");
                },
                PlanMakers.PLANNER,
                () -> {
                    throw new UnsupportedOperationException("no rules here");
                },
                () -> "plan-1",
                line -> {},
                host);
    }

    @Test
    void aHostIdThatWouldReadBackAsAnotherIsRefused() {
        // Harm: a host id with a separator or padded blanks starts the planner, and every mark it
        // writes later reads back as another host's, so its plans never start their issues.
        for (final String host : List.of("", " ", "a/b", " host-1", "host-1 ")) {
            assertThatThrownBy(() -> setup(host))
                    .as("'%s'", host)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(setup("host-1").host()).isEqualTo("host-1");
    }
}
