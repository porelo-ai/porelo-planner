package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** A save of the outbox runs only once its turn in the project's order came. */
class CommandRunnerBoundaryTest {

    @Test
    void aGroupRunsOnlyAsItsCallersTurnOrAsTheWorkersTurn() {
        // Harm: a third way to a run starts a save past the order, so two saves of one issue are
        // written side by side.
        final Set<String> callers =
                new ClassFileImporter()
                                .importClasses(CommandRunner.class)
                                .get(CommandRunner.class)
                                .getMethodCallsToSelf()
                                .stream()
                                .filter(call -> call.getName().equals("inTurn"))
                                .map(call -> call.getOrigin().getName())
                                // A lambda's code is its method's.
                                .map(name -> name.replaceAll("^lambda\\$(\\w+)\\$\\d+$", "$1"))
                                .collect(Collectors.toCollection(TreeSet::new));

        assertThat(callers).as("the ways to a run").containsExactly("ahead", "resumed");
    }
}
