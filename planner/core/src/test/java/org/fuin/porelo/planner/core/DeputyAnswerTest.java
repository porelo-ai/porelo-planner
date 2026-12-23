package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.core.DeputyAnswer.LEAVE;
import static org.fuin.porelo.planner.core.DeputyAnswer.OFFER_REWORK;
import static org.fuin.porelo.planner.core.DeputyAnswer.RETRY_START;
import static org.fuin.porelo.planner.core.DeputyAnswer.RETURN_TO_WORKING;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which reason a plan's deputy answers how. */
class DeputyAnswerTest {

    @Test
    void onlySixReasonsAreTheDeputys() {
        // Harm: the deputy is given what the person decides, as a task that was stopped or a closed
        // place.
        final Map<String, Set<DeputyAnswer>> deputys = new HashMap<>();
        for (final String reason : DeputyAnswer.reasons()) {
            if (!DeputyAnswer.to(reason).isEmpty()) {
                deputys.put(reason, DeputyAnswer.to(reason));
            }
        }
        assertThat(deputys)
                .isEqualTo(
                        Map.of(
                                "START_REFUSED", Set.of(RETRY_START, LEAVE),
                                "BLOCKING_FINDINGS", Set.of(OFFER_REWORK, LEAVE),
                                "ROUND_LIMIT", Set.of(OFFER_REWORK, LEAVE),
                                "INVALID_FINDINGS", Set.of(LEAVE),
                                "UNPUSHED", Set.of(RETURN_TO_WORKING, LEAVE),
                                "FAILED", Set.of(RETURN_TO_WORKING, LEAVE)));
        assertThat(DeputyAnswer.to("A_LATER_REASON")).as("one not known").isEmpty();
    }
}
