package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.planner.core.porelo.NeededFunctions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds the list of functions a run needs to the calls the planner makes: each call to porelod
 * names its generated operation, which carries the function it belongs to.
 */
class NeededFunctionsGuardTest {

    private static final String DAEMON =
            "org\\.fuin\\.porelo\\.contracts\\.daemon\\.(\\w+)\\.Operation";

    private static final Pattern IMPORTED = Pattern.compile("import " + DAEMON + ";");

    private static final Pattern QUALIFIED = Pattern.compile(DAEMON + "\\.([A-Z_]+)\\b");

    private static final Pattern NAMED = Pattern.compile("(?<![\\w.])Operation\\.([A-Z_]+)\\b");

    private static final Path MAIN = Path.of("src/main/java").toAbsolutePath();

    @Test
    void everyCallToPorelodIsOfAFunctionTheListNames() throws Exception {
        // Harm: a new call needs a function nobody checks, so a plan is released on a machine
        // without it and stands still or fails after its issues were taken.
        final Map<String, String> functions = functions(MAIN);

        assertThat(functions)
                .as("the search finds the calls known to be made")
                .containsKeys(
                        "taskcontrol.START",
                        "taskcontrol.DESCRIBE",
                        "taskcontrol.PROJECTS",
                        "machine.LIMITS",
                        "messaging.TELL",
                        "gate.REVIEW_OPEN");
        final List<String> listed = new ArrayList<>(NeededFunctions.EVERY_RUN);
        listed.add(NeededFunctions.CONVERSATION);
        listed.add(NeededFunctions.FILES);
        // Asked, never needed: without its answer a start that waits for a sign-in is only tried
        // after the pauses instead.
        listed.add("Agents");
        // Asked, never needed: without its answer a task with work left unpushed waits for the
        // person.
        listed.add("TaskCare");
        assertThat(listed)
                .as("the list names the function of each call")
                .containsAll(functions.values());
    }

    @Test
    void theSearchFindsACallByItsImportAndByItsFullName(@TempDir final Path temp) throws Exception {
        // Harm: a search that misses one way to name a call passes over a function not listed.
        Files.writeString(
                temp.resolve("A.java"),
                "import org.fuin.porelo.contracts.daemon.vault.Operation;\n"
                        + "class A { Object a = Operation.values(); Object b = Operation."
                        + first("vault")
                        + "; }\n");
        Files.writeString(
                temp.resolve("B.java"),
                "class B { Object b = org.fuin.porelo.contracts.daemon.egress.Operation."
                        + first("egress")
                        + "; }\n");

        assertThat(functions(temp).values()).containsExactlyInAnyOrder("Vault", "Egress");
    }

    private static String first(final String part) throws ClassNotFoundException {
        return ((Enum<?>) type(part).getEnumConstants()[0]).name();
    }

    private static Class<?> type(final String part) throws ClassNotFoundException {
        return Class.forName("org.fuin.porelo.contracts.daemon." + part + ".Operation");
    }

    /** The function of each operation of porelod's the sources name, by its part and name. */
    private static Map<String, String> functions(final Path sources)
            throws IOException, ClassNotFoundException {
        final Map<String, String> found = new TreeMap<>();
        final List<Path> files;
        try (Stream<Path> walked = Files.walk(sources)) {
            files = walked.filter(file -> file.toString().endsWith(".java")).toList();
        }
        for (final Path file : files) {
            final String text = Files.readString(file);
            final Matcher qualified = QUALIFIED.matcher(text);
            while (qualified.find()) {
                put(found, qualified.group(1), qualified.group(2));
            }
            final Matcher imported = IMPORTED.matcher(text);
            if (imported.find()) {
                final Matcher named = NAMED.matcher(text);
                while (named.find()) {
                    put(found, imported.group(1), named.group(1));
                }
            }
        }
        return found;
    }

    private static void put(final Map<String, String> found, final String part, final String name)
            throws ClassNotFoundException {
        for (final Object each : type(part).getEnumConstants()) {
            if (((Enum<?>) each).name().equals(name)) {
                found.put(part + "." + name, ((ContractOperation) each).function());
                return;
            }
        }
        throw new AssertionError("No operation " + part + "." + name);
    }
}
