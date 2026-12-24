package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.Utf8Entry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;

/**
 * The app reaches the stores through their interface alone; only the classes that wire them name
 * one. The compiled classes are read, each with every type its constants name, so a use by full
 * name and a type a call only answers count too; a constant javac copies into the class is not
 * seen.
 */
class StoreUseTest {

    private static final Path MAIN = Path.of("target/classes");

    private static final Path TESTS = Path.of("target/test-classes");

    /** The classes that wire the stores, each with its nested ones. */
    private static final Set<String> WIRING =
            Set.of(
                    "org.fuin.porelo.planner.app.StoreConfiguration",
                    "org.fuin.porelo.planner.app.AdapterTrackers");

    private static final Pattern STORE =
            Pattern.compile("org/fuin/porelo/planner/store/(?:git|tracker|local)/[\\w$]+");

    // Harm: a class that knows one store's own types breaks with it, and another store cannot take
    // its place.
    @Test
    void onlyTheWiringUsesAStoresOwnTypes() throws IOException {
        final Map<String, Set<String>> found = uses(MAIN);

        assertThat(found.keySet().stream().map(StoreUseTest::topLevel))
                .as("the wiring, which shows that the classes were read")
                .containsAll(WIRING);
        found.keySet().removeIf(name -> WIRING.contains(topLevel(name)));
        assertThat(found).as("the uses outside the wiring").isEmpty();
    }

    // Harm: a rule that overlooks a use passes every class as green as a working one.
    @Test
    void aUseByFullNameAndATypeOnlyAnsweredAreFound() throws IOException {
        assertThat(uses(TESTS).get(PlantedStoreUse.class.getName()))
                .as("the planted class's uses")
                .contains(
                        "org.fuin.porelo.planner.store.tracker.TrackerStore",
                        "org.fuin.porelo.planner.store.git.GitProjects");
    }

    private static String topLevel(final String name) {
        return name.replaceFirst("\\$.*", "");
    }

    /** The stores' own types each app class under a folder uses, by the class's name. */
    private static Map<String, Set<String>> uses(final Path folder) throws IOException {
        final List<Path> files;
        try (Stream<Path> all = Files.walk(folder.resolve("org/fuin/porelo/planner/app"))) {
            files = all.filter(file -> file.toString().endsWith(".class")).toList();
        }
        final Map<String, Set<String>> uses = new TreeMap<>();
        for (final Path file : files) {
            final var read = ClassFile.of().parse(file);
            final Set<String> named = new TreeSet<>();
            StreamSupport.stream(read.constantPool().spliterator(), false)
                    .filter(Utf8Entry.class::isInstance)
                    .map(entry -> ((Utf8Entry) entry).stringValue())
                    .forEach(
                            text ->
                                    STORE.matcher(text)
                                            .results()
                                            .forEach(
                                                    use ->
                                                            named.add(
                                                                    use.group()
                                                                            .replace('/', '.'))));
            if (!named.isEmpty()) {
                uses.put(read.thisClass().asInternalName().replace('/', '.'), named);
            }
        }
        return uses;
    }
}
