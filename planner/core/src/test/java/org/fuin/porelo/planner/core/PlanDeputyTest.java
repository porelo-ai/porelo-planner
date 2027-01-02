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

    // Harm: a switch is undone or lost, since an answer was noted while it was written, or an
    // answer noted then is lost.
    @Test
    void aSwitchAndAnActWrittenAtTheSameTimeAreBothKept() {
        final PlanDeputy.Act act = PlanDeputy.Act.answer(AT, "AA1", "LEAVE");
        final PlanDeputy seen =
                PlanDeputy.NONE
                        .switched(true, AT)
                        .ordered(new PlanDeputy.Current("key", DEPUTY, AT))
                        .running("box", AT);

        final PlanDeputy off = seen.switched(false, AT.plusSeconds(1)).laidOn(seen, seen.did(act));
        assertThat(off.on()).as("the switch").isFalse();
        assertThat(off.switches()).as("each time").hasSize(2);
        assertThat(off.acts()).as("the act").containsExactly(act);
        assertThat(off.current()).isNotNull();
        assertThat(off.current().is("key")).as("its rights").isFalse();

        final PlanDeputy other = seen.did(act).laidOn(seen, seen.switched(false, AT));
        assertThat(other.on()).as("a switch written by another").isFalse();
        assertThat(other.switches()).hasSize(2);
    }

    // Harm: a long plan's deputy is switched off by nobody, as the time it was switched on was
    // dropped as the oldest, or the time it runs is dropped.
    @Test
    void droppingTheOldestNeverSwitchesNorForgetsTheTimeThatRuns() {
        PlanDeputy deputy =
                PlanDeputy.NONE
                        .switched(true, AT)
                        .ordered(new PlanDeputy.Current("key", DEPUTY, AT))
                        .running("box", AT)
                        .did(PlanDeputy.Act.answer(AT, "AA1", "LEAVE"));
        while (deputy.oldest() != null) {
            deputy = deputy.withoutOldest();
        }
        assertThat(deputy.on()).as("switched on").isTrue();
        assertThat(deputy.switches()).as("its switches").isEmpty();
        assertThat(deputy.acts()).isEmpty();
        assertThat(deputy.ran()).as("the time that runs").hasSize(1);
    }

    // Harm: a value sent twice reads as two switches, or begins the interval anew.
    @Test
    void theSameValueAgainChangesNothing() {
        final PlanDeputy on = PlanDeputy.NONE.switched(true, AT);
        assertThat(on.switched(true, AT.plusSeconds(1))).isSameAs(on);
        assertThat(PlanDeputy.NONE.switched(false, AT)).isSameAs(PlanDeputy.NONE);
    }
}
