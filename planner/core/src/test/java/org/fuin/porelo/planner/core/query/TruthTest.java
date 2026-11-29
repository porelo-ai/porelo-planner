package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.core.query.Truth.FALSE;
import static org.fuin.porelo.planner.core.query.Truth.TRUE;
import static org.fuin.porelo.planner.core.query.Truth.UNKNOWN;

import org.junit.jupiter.api.Test;

/** Kleene's three-valued logic: an unknown stays unknown unless the other side decides. */
class TruthTest {

    // A wrong table lets a row with a missing value through, or drops one the text decides.
    @Test
    void andFollowsKleenesTable() {
        assertThat(TRUE.and(TRUE)).isEqualTo(TRUE);
        assertThat(TRUE.and(FALSE)).isEqualTo(FALSE);
        assertThat(TRUE.and(UNKNOWN)).isEqualTo(UNKNOWN);
        assertThat(FALSE.and(TRUE)).isEqualTo(FALSE);
        assertThat(FALSE.and(FALSE)).isEqualTo(FALSE);
        assertThat(FALSE.and(UNKNOWN)).isEqualTo(FALSE);
        assertThat(UNKNOWN.and(TRUE)).isEqualTo(UNKNOWN);
        assertThat(UNKNOWN.and(FALSE)).isEqualTo(FALSE);
        assertThat(UNKNOWN.and(UNKNOWN)).isEqualTo(UNKNOWN);
    }

    @Test
    void orFollowsKleenesTable() {
        assertThat(TRUE.or(TRUE)).isEqualTo(TRUE);
        assertThat(TRUE.or(FALSE)).isEqualTo(TRUE);
        assertThat(TRUE.or(UNKNOWN)).isEqualTo(TRUE);
        assertThat(FALSE.or(TRUE)).isEqualTo(TRUE);
        assertThat(FALSE.or(FALSE)).isEqualTo(FALSE);
        assertThat(FALSE.or(UNKNOWN)).isEqualTo(UNKNOWN);
        assertThat(UNKNOWN.or(TRUE)).isEqualTo(TRUE);
        assertThat(UNKNOWN.or(FALSE)).isEqualTo(UNKNOWN);
        assertThat(UNKNOWN.or(UNKNOWN)).isEqualTo(UNKNOWN);
    }

    @Test
    void notKeepsUnknownUnknown() {
        assertThat(TRUE.not()).isEqualTo(FALSE);
        assertThat(FALSE.not()).isEqualTo(TRUE);
        assertThat(UNKNOWN.not()).isEqualTo(UNKNOWN);
    }
}
