package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.junit.jupiter.api.Test;

/** What a plan's deputy did, written by two at the same time. */
class PlanDeputyTest {

    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    // Harm: an answer is lost from the plan's page, or a call undoes the start of a new deputy,
    // since another write ended between.
    @Test
    void anActAndAStartWrittenAtTheSameTimeAreBothKept() {
        final PlanDeputy.Act first = PlanDeputy.Act.answer(AT, "AA1", "LEAVE");
        final PlanDeputy.Act mine = PlanDeputy.Act.answer(AT.plusSeconds(1), "AA2", "LEAVE");
        final PlanDeputy.Act other = PlanDeputy.Act.answer(AT.plusSeconds(2), "AA3", "LEAVE");
        final PlanDeputy seen = PlanDeputy.NONE.did(first);
        final PlanDeputy now =
                seen.did(other)
                        .ordered(new PlanDeputy.Current("key", DEPUTY, AT))
                        .running("box", AT);

        final PlanDeputy laid = seen.did(mine).laidOn(seen, now);

        assertThat(laid.acts()).containsExactly(first, other, mine);
        assertThat(laid.current()).isEqualTo(now.current());
        assertThat(laid.ran()).isEqualTo(now.ran());
        assertThat(laid.lastStart()).isEqualTo(AT);
    }
}
