package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.sidesplant.PlantedTrackerUse;
import org.fuin.porelo.planner.app.sidesplant.PlantedUnassigned;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Every main class stands on one side - tracker, planner, neutral or wiring - and uses only the
 * sides its own may use. {@code sides.txt} assigns the classes; {@code side-breaches.txt} holds the
 * uses that still break the direction, and only gets shorter.
 */
class SidesTest {

    private static final String ROOT = "org.fuin.porelo.planner.";

    private static final Path SIDES = Path.of("src/test/resources/sides.txt");

    private static final Path BREACHES = Path.of("src/test/resources/side-breaches.txt");

    /** Where the rule writes the breaches it found, to be read beside the frozen list. */
    private static final Path FOUND = Path.of("target/side-breaches.txt");

    private static final JavaClasses CLASSES = imported(location -> false);

    private enum Side {
        TRACKER,
        PLANNER,
        NEUTRAL,
        WIRING;

        Set<Side> mayUse() {
            return switch (this) {
                case TRACKER -> EnumSet.of(TRACKER, NEUTRAL);
                case PLANNER -> EnumSet.of(PLANNER, TRACKER, NEUTRAL);
                case NEUTRAL -> EnumSet.of(NEUTRAL);
                case WIRING -> EnumSet.allOf(Side.class);
            };
        }
    }

    // Harm: a tracker class that learns of a run or a plan ties the board to the planner again, so
    // neither can be changed or shown alone; a breach that is gone must not come back unseen.
    @Test
    void theUsesAgainstTheDirectionAreExactlyTheFrozenOnes() throws IOException {
        var found = breaches(CLASSES, assigned());
        Files.write(FOUND, found);

        assertThat(found)
                .as(
                        "the uses against the direction, as %s: tracker uses tracker and neutral, planner those and planner, neutral only neutral, and no side uses wiring; a new use is taken out of the code, one that is gone out of %s",
                        FOUND, BREACHES)
                .containsExactlyElementsOf(lines(BREACHES));
    }

    // Harm: a class on no side stands outside the rule.
    @Test
    void everyClassHasOneLineAndEveryLineAClass() throws IOException {
        var assigned = assigned();
        var classes = names(CLASSES);

        assertThat(classes.stream().filter(name -> line(name, assigned) == null))
                .as("main classes %s assigns to no side", SIDES)
                .isEmpty();
        assertThat(
                        assigned.keySet().stream()
                                .filter(
                                        line ->
                                                classes.stream()
                                                        .noneMatch(
                                                                name ->
                                                                        line.equals(
                                                                                line(
                                                                                        name,
                                                                                        assigned)))))
                .as("lines of %s that no main class stands behind", SIDES)
                .isEmpty();
    }

    // Harm: an import that lacks a module, or a side nobody stands on, passes the rule silently.
    @Test
    void theImportHoldsEveryModuleAndEverySide() throws IOException {
        var assigned = assigned();
        var classes = names(CLASSES);

        assertThat(classes)
                .as("main classes of every module")
                .contains(
                        "app.PlannerApplication",
                        "client.PlannerClient",
                        "core.Moves",
                        "store.Board",
                        "store.files.FilePlanStore",
                        "store.git.ProjectFile",
                        "store.issues.IssueMapping",
                        "store.local.LocalDirectoryStore",
                        "store.tracker.TrackerStore");
        assertThat(classes.stream().map(name -> side(name, assigned)).collect(Collectors.toSet()))
                .as("the sides the main classes stand on")
                .containsExactlyInAnyOrder(Side.values());
    }

    // Harm: a rule that names nothing it refuses passes every class as green as a working one.
    @Test
    void aTrackerClassThatUsesARunAndAClassWithoutALineAreNamed() throws IOException {
        var planted =
                imported(
                        location ->
                                Stream.of(PlantedTrackerUse.class, PlantedUnassigned.class)
                                        .map(type -> type.getName().replace('.', '/'))
                                        .anyMatch(location::contains));
        var assigned = new TreeMap<>(assigned());
        assigned.put(relative(PlantedTrackerUse.class), Side.TRACKER);

        assertThat(breaches(planted, assigned))
                .as("the breaches with a planted tracker class that uses a run")
                .contains(
                        "tracker "
                                + relative(PlantedTrackerUse.class)
                                + " -> planner "
                                + relative(Run.class));
        assertThat(breaches(planted, assigned))
                .as("a nested class's use counts for its outer class")
                .contains(
                        "tracker "
                                + relative(PlantedTrackerUse.class)
                                + " -> planner "
                                + relative(Offer.class));
        assertThat(names(planted).stream().filter(name -> line(name, assigned) == null))
                .as("the classes without a line, with a planted one")
                .containsExactly(relative(PlantedUnassigned.class));
    }

    /** Each use against the direction once, as {@code <side> <class> -> <side> <class>}. */
    private static List<String> breaches(JavaClasses classes, Map<String, Side> assigned) {
        return classes.stream()
                .filter(SidesTest::judged)
                .flatMap(
                        type ->
                                type.getDirectDependenciesFromSelf().stream()
                                        .map(use -> use.getTargetClass().getBaseComponentType())
                                        .filter(SidesTest::judged)
                                        .map(target -> breach(name(type), name(target), assigned)))
                .flatMap(Stream::ofNullable)
                .distinct()
                .sorted()
                .toList();
    }

    private static @Nullable String breach(String from, String to, Map<String, Side> assigned) {
        var user = side(from, assigned);
        var used = side(to, assigned);
        // A class without a line is named by the test of the lines, not here.
        if (user == null || used == null || user.mayUse().contains(used)) {
            return null;
        }
        return word(user) + " " + from + " -> " + word(used) + " " + to;
    }

    private static @Nullable Side side(String name, Map<String, Side> assigned) {
        var line = line(name, assigned);
        return line == null ? null : assigned.get(line);
    }

    /** The key of the one line that assigns the class: its own, else its package's. */
    private static @Nullable String line(String name, Map<String, Side> assigned) {
        if (assigned.containsKey(name)) {
            return name;
        }
        var whole = name.substring(0, name.lastIndexOf('.')) + ".*";
        return assigned.containsKey(whole) ? whole : null;
    }

    private static Map<String, Side> assigned() throws IOException {
        var assigned = new TreeMap<String, Side>();
        for (var line : lines(SIDES)) {
            var words = line.split(" ");
            assertThat(words).as("the line '%s' of %s", line, SIDES).hasSize(2);
            assertThat(assigned.put(words[0], Side.valueOf(words[1].toUpperCase(Locale.ROOT))))
                    .as("a line before '%s' of %s for the same name", line, SIDES)
                    .isNull();
        }
        return assigned;
    }

    private static List<String> lines(Path file) throws IOException {
        return Files.readAllLines(file).stream()
                .filter(Predicate.not(line -> line.isBlank() || line.startsWith("#")))
                .toList();
    }

    private static Set<String> names(JavaClasses classes) {
        return classes.stream()
                .filter(SidesTest::judged)
                .map(SidesTest::name)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static boolean judged(JavaClass type) {
        return type.getName().startsWith(ROOT) && !type.getSimpleName().equals("package-info");
    }

    /** The outer class's name below the planner's package. */
    private static String name(JavaClass type) {
        return type.getName().substring(ROOT.length()).replaceFirst("\\$.*", "");
    }

    private static String relative(Class<?> type) {
        return type.getName().substring(ROOT.length());
    }

    private static String word(Side side) {
        return side.name().toLowerCase(Locale.ROOT);
    }

    /** The main classes of every module, and the planted test classes the option lets in. */
    private static JavaClasses imported(Predicate<String> planted) {
        return new ClassFileImporter()
                .withImportOption(
                        location ->
                                (ImportOption.Predefined.DO_NOT_INCLUDE_TESTS.includes(location)
                                                && !location.contains("-tests.jar"))
                                        || planted.test(location.toString()))
                .importPackages("org.fuin.porelo.planner");
    }
}
