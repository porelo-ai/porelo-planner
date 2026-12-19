package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.core.WorkRecordGate;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.PlanningStore;
import org.junit.jupiter.api.Test;

/**
 * The run takes the work record's lock for its flows alone; every other board write is made beside
 * the runs, through the ways of the board's own saves.
 */
class WorkRunBoundaryTest {

    /** The board writes that touch no run's flow, or must not stand beside one. */
    private static final Set<String> BOARD_WRITES =
            Set.of(
                    "free",
                    "withRuns",
                    "newStory",
                    "storyIssues",
                    "movingIssues",
                    "joining",
                    "worker",
                    "correctionPreview",
                    "correction",
                    "labelsPreview",
                    "labels");

    private static JavaClasses planner() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("org.fuin.porelo.planner");
    }

    @Test
    void theRunItselfTakesNoLockAndWritesNoStore() {
        // Harm: a board write coded in the run's facade takes the record's lock or writes the
        // store beside the parts that own the saves, so a path of the write counts is read in two
        // places and the facade grows back into the one class the parts were split out of.
        final JavaClass run = planner().get(WorkRun.class);

        final Set<String> calls =
                run.getMethodCallsFromSelf().stream()
                        .filter(
                                call ->
                                        (call.getTargetOwner().isAssignableTo(WorkRun.Record.class)
                                                        && Set.of("locked", "tryLocked", "mark")
                                                                .contains(call.getName()))
                                                || call.getTargetOwner()
                                                        .isAssignableTo(PlanningStore.class))
                        .map(
                                call ->
                                        call.getOrigin().getName()
                                                + " -> "
                                                + call.getTarget().getName())
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(calls).as("the run's own uses of the record's lock and of the store").isEmpty();
    }

    @Test
    void aBoardWriteIsMadeBesideTheRunsAndNeverReachedThroughTheRun() {
        // Harm: a caller that writes the board beside a run depends on the whole run, and the
        // write is counted under a name that hides that it is no run's flow.
        final JavaClasses classes = planner();

        final Set<String> declared =
                List.of(WorkRun.class.getDeclaredMethods()).stream()
                        .map(method -> method.getName())
                        .filter(BOARD_WRITES::contains)
                        .collect(Collectors.toCollection(TreeSet::new));
        final Set<String> callers =
                classes.stream()
                        .flatMap(type -> type.getMethodCallsFromSelf().stream())
                        .filter(call -> call.getTargetOwner().isEquivalentTo(WorkRun.class))
                        .filter(call -> BOARD_WRITES.contains(call.getName()))
                        .map(call -> call.getOrigin().getFullName())
                        .collect(Collectors.toCollection(TreeSet::new));
        final Set<String> offered =
                Stream.of(ItemSaves.class, WorkRecordGate.class)
                        .flatMap(type -> Stream.of(type.getDeclaredMethods()))
                        .map(method -> method.getName())
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(declared).as("the board writes WorkRun declares").isEmpty();
        assertThat(callers).as("the callers of a board write through WorkRun").isEmpty();
        assertThat(offered)
                .as("the board writes offered beside the runs")
                .containsAll(BOARD_WRITES);
    }
}
