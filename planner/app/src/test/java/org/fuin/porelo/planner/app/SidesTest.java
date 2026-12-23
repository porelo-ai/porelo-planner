package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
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
import org.fuin.porelo.planner.app.sidesplant.PlantedQuestions;
import org.fuin.porelo.planner.app.sidesplant.PlantedTrackerUse;
import org.fuin.porelo.planner.app.sidesplant.PlantedUnassigned;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Every main class stands on one side - tracker, planner, neutral or wiring - and uses only the
 * sides its own may use. {@code sides.txt} assigns the classes; {@code side-breaches.txt} holds the
 * uses that still break the direction, and only gets shorter.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SidesTest {

    private static final String ROOT = "org.fuin.porelo.planner.";

    private static final Path SIDES = Path.of("src/test/resources/sides.txt");

    private static final Path BREACHES = Path.of("src/test/resources/side-breaches.txt");

    /** Where the rule writes the breaches it found, to be read beside the frozen list. */
    private static final Path FOUND = Path.of("target/side-breaches.txt");

    /** Where the rule writes the questions it found, to be read beside the lists below. */
    private static final Path ASKED = Path.of("target/side-questions.txt");

    /** The one interface of the tracker's side the planner fills: it is told, never asked. */
    private static final String LISTENER = "TrackerListener";

    /**
     * The wiring's methods that hand a tracker class something to call and use the planner's side
     * too, each with why the tracker asks the planner nothing through it.
     */
    private static final Map<String, String> WIRED =
            Map.of(
                    "app.EventsController.send",
                    "the stream lays the runs beside the board it was told; the tracker is handed"
                            + " its own saves and frames alone",
                    "app.ProjectsController.row",
                    "a row counts the runs' asks and the tracker's held saves; the tracker is"
                            + " handed its own held saves alone");

    /**
     * Let go of with the class, since it is large and every test of the module shares one memory.
     */
    private final JavaClasses imports = imported(location -> false);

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
        var found = breaches(imports, assigned());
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
        var classes = names(imports);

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
        var classes = names(imports);

        assertThat(classes)
                .as("main classes of every module")
                .contains(
                        "app.PlannerApplication",
                        "client.PlannerSockets",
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

    // Harm: the tracker asks the planner through an interface of its own, which no use against the
    // direction shows; one that returns nothing asks as well, since it refuses by throwing.
    @Test
    void thePlannerFillsNoInterfaceOfTheTrackerButTheListener() throws IOException {
        assertThat(filled(imports, assigned()))
                .as("the tracker's interfaces and abstract classes the planner's side implements")
                .isEmpty();
    }

    // Harm: the wiring hands the tracker a supplier or a callback that reaches a run or a plan.
    @Test
    void theWiringHandsTheTrackerNothingThatReachesThePlanner() throws IOException {
        var found = wired(imports, assigned());
        Files.write(ASKED, found);

        assertThat(found)
                .as("the wiring's methods, as %s, that hand the tracker what may ask", ASKED)
                .containsExactlyInAnyOrderElementsOf(WIRED.keySet());
    }

    // Harm: the listener called from a second place, so a save waits on the planner or is refused
    // by it.
    @Test
    void oneClassAloneTellsTheListener() {
        assertThat(imports.stream().filter(type -> type.getSimpleName().equals(LISTENER)))
                .as("the interface %s", LISTENER)
                .hasSize(1);
        assertThat(
                        imports.stream()
                                .filter(
                                        type ->
                                                type.getMethodCallsFromSelf().stream()
                                                        .anyMatch(
                                                                call ->
                                                                        call.getTargetOwner()
                                                                                .getSimpleName()
                                                                                .equals(LISTENER)))
                                .map(SidesTest::name)
                                .distinct())
                .as("the classes that call it")
                .hasSize(1);
    }

    // Harm: a rule that names nothing it refuses passes every class as green as a working one.
    @Test
    void aPlantedQuestionIsNamedWhetherItAnswersOrRefusesByThrowing() throws IOException {
        var planted =
                imported(
                        location ->
                                location.contains(
                                        PlantedQuestions.class.getName().replace('.', '/')));
        var assigned = new TreeMap<>(assigned());
        assigned.put(relative(PlantedQuestions.class), Side.TRACKER);
        assigned.put(relative(PlantedQuestions.Answers.class), Side.PLANNER);
        assigned.put(relative(PlantedQuestions.Refusals.class), Side.PLANNER);
        assigned.put(relative(PlantedQuestions.Wires.class), Side.WIRING);

        assertThat(filled(planted, assigned))
                .contains(
                        relative(PlantedQuestions.Answers.class)
                                + " fills "
                                + relative(PlantedQuestions.Answering.class),
                        relative(PlantedQuestions.Refusals.class)
                                + " fills "
                                + relative(PlantedQuestions.Refusing.class));
        assertThat(wired(planted, assigned))
                .as("the planted wiring, per method")
                .contains(relative(PlantedQuestions.Wires.class) + ".wired")
                .doesNotContain(relative(PlantedQuestions.Wires.class) + ".harmless");
    }

    /**
     * Each interface or abstract class of the tracker's side that a class, a lambda or a method
     * reference of the planner's side fills, as {@code <class> fills <interface>}.
     */
    private static List<String> filled(JavaClasses classes, Map<String, Side> assigned) {
        var abstracts =
                classes.stream()
                        .filter(SidesTest::judged)
                        .filter(SidesTest::open)
                        .filter(type -> own(type, assigned) == Side.TRACKER)
                        .filter(type -> !type.getSimpleName().equals(LISTENER))
                        .map(JavaClass::getName)
                        .collect(Collectors.toSet());
        return classes.stream()
                .filter(SidesTest::judged)
                .filter(type -> own(type, assigned) == Side.PLANNER)
                .flatMap(
                        type ->
                                Stream.concat(
                                                Stream.concat(
                                                                type.getAllRawInterfaces().stream(),
                                                                type
                                                                        .getAllRawSuperclasses()
                                                                        .stream())
                                                        .map(JavaClass::getName),
                                                lambdas(type).stream())
                                        .filter(abstracts::contains)
                                        .map(
                                                filled ->
                                                        type.getName().substring(ROOT.length())
                                                                + " fills "
                                                                + filled.substring(ROOT.length())))
                .distinct()
                .sorted()
                .toList();
    }

    /**
     * Each method of the wiring, its lambdas with it, that gives a tracker class something to call
     * and uses the planner's side, as {@code <class>.<method>}; an anonymous class counts for the
     * method it stands in.
     */
    private static List<String> wired(JavaClasses classes, Map<String, Side> assigned) {
        var handing = new TreeSet<String>();
        var reaching = new TreeSet<String>();
        for (var type : classes) {
            if (!judged(type) || own(type, assigned) != Side.WIRING) {
                continue;
            }
            for (var unit : type.getCodeUnits()) {
                var method = method(type, unit.getName());
                if (unit.getCallsFromSelf().stream()
                        .anyMatch(
                                call ->
                                        judged(call.getTargetOwner())
                                                && own(call.getTargetOwner(), assigned)
                                                        == Side.TRACKER
                                                && call.getTarget().getRawParameterTypes().stream()
                                                        .anyMatch(SidesTest::calledBack))) {
                    handing.add(method);
                }
                var used =
                        Stream.concat(
                                unit.getAccessesFromSelf().stream()
                                        .map(access -> access.getTargetOwner()),
                                unit.getReferencedClassObjects().stream()
                                        .map(object -> object.getRawType()));
                if (used.map(JavaClass::getBaseComponentType)
                        .filter(SidesTest::judged)
                        .anyMatch(target -> own(target, assigned) == Side.PLANNER)) {
                    reaching.add(method);
                }
            }
        }
        handing.retainAll(reaching);
        return List.copyOf(handing);
    }

    /** The method a unit counts for: an anonymous class's units count for the one it stands in. */
    private static String method(JavaClass type, String unit) {
        var in = type;
        var name = unit;
        while (in.isAnonymousClass()) {
            var outer = in.getEnclosingCodeUnit();
            if (outer.isEmpty()) {
                break;
            }
            name = outer.get().getName();
            in = outer.get().getOwner();
        }
        return in.getName().substring(ROOT.length()) + "." + name;
    }

    /** Whether a parameter lets its taker call back: an interface that is no plain collection. */
    private static boolean calledBack(JavaClass type) {
        return open(type)
                && !type.getPackageName().equals("java.util")
                && !type.getPackageName().equals("java.time")
                && !type.isAssignableTo(java.nio.file.Path.class)
                && !type.isAssignableTo(CharSequence.class);
    }

    private static boolean open(JavaClass type) {
        return type.isInterface()
                || type.getModifiers()
                        .contains(com.tngtech.archunit.core.domain.JavaModifier.ABSTRACT);
    }

    /** The side of a class: the line of its own name, else the one its outer class has. */
    private static @Nullable Side own(JavaClass type, Map<String, Side> assigned) {
        var line = assigned.get(type.getName().substring(ROOT.length()));
        return line == null ? side(name(type), assigned) : line;
    }

    /** The interfaces the lambdas and method references of a class fill, from its class file. */
    private static Set<String> lambdas(JavaClass type) {
        var file = "/" + type.getName().replace('.', '/') + ".class";
        try (var bytes = SidesTest.class.getResourceAsStream(file)) {
            assertThat(bytes).as("the class file %s", file).isNotNull();
            return ClassFile.of().parse(bytes.readAllBytes()).methods().stream()
                    .flatMap(method -> method.code().stream())
                    .flatMap(code -> code.elementStream())
                    .filter(InvokeDynamicInstruction.class::isInstance)
                    .map(InvokeDynamicInstruction.class::cast)
                    .filter(
                            made ->
                                    made.bootstrapMethod()
                                            .owner()
                                            .displayName()
                                            .equals("LambdaMetafactory"))
                    .map(made -> made.typeSymbol().returnType())
                    .map(filled -> filled.packageName() + "." + filled.displayName())
                    .collect(Collectors.toSet());
        } catch (final IOException unread) {
            throw new java.io.UncheckedIOException(unread);
        }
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
