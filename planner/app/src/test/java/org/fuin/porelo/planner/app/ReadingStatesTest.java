package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.DefaultFile;
import org.junit.jupiter.api.Test;

/** The reading states the planner side tells, as the board's side judges a task's move by them. */
class ReadingStatesTest {

    private static final DefaultFile FIRST = new DefaultFile(List.of("alpha"), "first", null, true);

    private static final DefaultFile CHANGED =
            new DefaultFile(List.of("alpha"), "changed", null, true);

    private final ReadingStates readings = new ReadingStates();

    private final Object part = new Object();

    @Test
    void theOpeningKnowsNoStatesUntilItsPartTellsThem() {
        // Harm: a task's move in the moment after the opening passes a reading nobody read yet.
        readings.opened("alpha", part);
        assertThat(readings.of("alpha", FIRST)).as("before the rules are read").isNull();

        readings.set("alpha", part, FIRST, Set.of("Reading"));

        assertThat(readings.of("alpha", FIRST)).as("told").containsExactly("Reading");
        assertThat(readings.of("beta", FIRST)).as("a project never opened").isNull();
    }

    @Test
    void aChangedRulesFileIsNotKnownUntilItsStatesAreTold() {
        // Harm: a state that is no longer a reading's still refuses, or a new reading is passed.
        readings.opened("alpha", part);
        readings.set("alpha", part, FIRST, Set.of("Reading"));

        assertThat(readings.of("alpha", CHANGED)).as("the file changed since").isNull();
        readings.set("alpha", part, CHANGED, Set.of());
        assertThat(readings.of("alpha", CHANGED)).as("its rules name no reading").isEmpty();
    }

    @Test
    void anUnreadableRulesFileLeavesNoStateKnownUntilItCanBeRead() {
        // Harm: a reading the changed file names is passed, since the older file lacked it.
        final DefaultFile failed = new DefaultFile(List.of("alpha"), null, "unreadable", true);
        readings.opened("alpha", part);
        readings.set("alpha", part, FIRST, Set.of("Reading"));

        readings.set("alpha", part, failed, null);

        assertThat(readings.of("alpha", failed)).as("not known").isNull();
        readings.set("alpha", part, CHANGED, Set.of("Reading"));
        assertThat(readings.of("alpha", CHANGED)).as("read again").containsExactly("Reading");
    }

    @Test
    void aProjectLeftIsUnknownAgainAndAnOldPartIsNotHeard() {
        // Harm: a part closed since tells states over the part that opened the project anew.
        readings.opened("alpha", part);
        readings.set("alpha", part, FIRST, Set.of("Reading"));
        readings.forget("alpha", part);
        assertThat(readings.of("alpha", FIRST)).as("left").isNull();

        final Object anew = new Object();
        readings.opened("alpha", anew);
        readings.set("alpha", part, FIRST, Set.of("Reading"));
        assertThat(readings.of("alpha", FIRST)).as("the old part not heard").isNull();
        readings.forget("alpha", part);
        readings.set("alpha", anew, FIRST, Set.of());
        assertThat(readings.of("alpha", FIRST)).as("the old part forgets nothing").isEmpty();
    }
}
