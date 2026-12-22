package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.InputStream;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.WorkRun;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Every operation that is not a read and every user of the work record's lock has its entry. */
class WritePathsWholeTest {

    /** The operations of the API that are not a GET, by their id. */
    private static Set<String> operations() throws Exception {
        final Set<String> operations = new TreeSet<>();
        try (InputStream in =
                Objects.requireNonNull(
                        DescriptionController.class.getResourceAsStream(
                                "/" + DescriptionController.RESOURCE))) {
            for (final JsonNode path : WritePathRig.JSON.readTree(in).path("paths")) {
                for (final String method : path.propertyNames()) {
                    if (!Set.of("get", "parameters").contains(method)) {
                        operations.add(path.path(method).path("operationId").asString());
                    }
                }
            }
        }
        return operations;
    }

    /** The methods of the planner that take the work record's lock, read from the byte code. */
    private static Set<String> lockUsers() {
        return new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        // The core's tests come as a jar, which the option above does not know.
                        .withImportOption(location -> !location.contains("-tests.jar"))
                        .importPackages("org.fuin.porelo.planner")
                        .stream()
                        .flatMap(type -> type.getAccessesFromSelf().stream())
                        .filter(access -> takesTheLock(access))
                        .map(access -> user(access.getOrigin()))
                        .collect(Collectors.toCollection(TreeSet::new));
    }

    private static boolean takesTheLock(final JavaAccess<?> access) {
        // A try for the lock is a use of it too; the record's own methods that call one another
        // are the lock, not a user of it.
        return Set.of("locked", "tryLocked").contains(access.getTarget().getName())
                && lock(access.getTargetOwner())
                && !record(access.getOrigin().getOwner())
                && !(access.getOrigin().getName().equals("locked")
                        && lock(access.getOrigin().getOwner()));
    }

    /** Whether a class is the record, or the runs' own door to it. */
    private static boolean lock(final com.tngtech.archunit.core.domain.JavaClass type) {
        return record(type) || type.getName().equals("org.fuin.porelo.planner.core.RunSaves");
    }

    private static boolean record(final com.tngtech.archunit.core.domain.JavaClass type) {
        return type.isAssignableTo(WorkRun.Record.class);
    }

    private static String user(final JavaCodeUnit origin) {
        final JavaClass owner = origin.getOwner();
        final String name = origin.getName();
        return owner.getSimpleName()
                + "."
                + (name.startsWith("lambda$") ? name.split("\\$")[1] : name);
    }

    private static Set<String> covered(
            final java.util.function.Function<WritePaths.Entry, Set<String>> of) {
        return WritePaths.ALL.stream()
                .flatMap(entry -> of.apply(entry).stream())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void everyOperationThatIsNotAReadHasItsEntry() throws Exception {
        // Harm: a new write operation nobody counts, so what it costs on the real board is first
        // seen there; or an entry of an operation the API no longer has.
        final Set<String> operations = operations();

        assertThat(operations).as("the operations read").contains("saveMoves", "refreshProject");
        assertThat(covered(WritePaths.Entry::operations))
                .as("the operations with an entry; a new one gets its entry and its counts")
                .containsExactlyElementsOf(operations);
    }

    @Test
    void everyUserOfTheRecordsLockHasItsEntry() {
        // Harm: a new user of the lock that asks GitHub while it holds it, which every other
        // write waits for, seen by no count.
        final Set<String> users = lockUsers();

        // The one in a generic call, which a search of the text misses.
        assertThat(users).as("the users read").contains("StageResults.result");
        assertThat(covered(WritePaths.Entry::lockUsers))
                .as("the users of the lock with an entry; a new one gets its entry and its counts")
                .containsExactlyElementsOf(users);
    }

    @Test
    void anEntryIsDrivenOrSaysWhyItIsNot() {
        // Harm: an entry that neither measures a path nor says why, so the path passes uncounted.
        assertThat(WritePaths.ALL)
                .isNotEmpty()
                .allSatisfy(
                        entry ->
                                assertThat(entry.drive() == null)
                                        .as("%s is driven, or says why not", entry.name())
                                        .isEqualTo(!entry.reason().isBlank()));
        assertThat(WritePaths.ALL.stream().map(WritePaths.Entry::name).toList())
                .as("each name once")
                .doesNotHaveDuplicates();
    }
}
