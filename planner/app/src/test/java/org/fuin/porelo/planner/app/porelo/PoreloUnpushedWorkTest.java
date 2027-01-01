package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What a task still holds, as Porelo counts it. */
class PoreloUnpushedWorkTest {

    // Harm: a landing taken as whole while a commit or a file is still in the task, or while nobody
    // could look.
    @ParameterizedTest
    @CsvSource({"true,0,0,true", "true,1,0,false", "true,0,1,false", "false,0,0,false"})
    void nothingIsHeldOnlyWherePoreloLookedAndCountedNone(
            final boolean readable, final int files, final int commits, final boolean none) {
        final Map<String, Object> answer =
                Map.of("readable", readable, "changedFiles", files, "unpushedCommits", commits);

        assertThat(new PoreloUnpushedWork(new FakeCalls(method -> answer)).none("t1"))
                .as("readable %s with %s files and %s commits", readable, files, commits)
                .isEqualTo(none);
    }

    // Harm: no answer taken as nothing held.
    @Test
    void noAnswerIsNotNothingHeld() {
        assertThatThrownBy(() -> new PoreloUnpushedWork(FakeCalls.silent()).none("t1"))
                .as("porelod does not answer")
                .isInstanceOf(TaskRecords.Unanswered.class);
    }
}
