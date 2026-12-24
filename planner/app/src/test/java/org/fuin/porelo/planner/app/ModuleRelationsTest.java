package org.fuin.porelo.planner.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.fuin.porelo.planner.app.relationsplant.PlantedWireUse;
import org.fuin.porelo.planner.core.relationsplant.PlantedUse;
import org.fuin.porelo.planner.store.files.FilePlanStore;
import org.fuin.porelo.planted.Unlisted;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Each module's main code uses only its own Porelo packages and those of the Porelo modules its pom
 * declares directly. The app declares every other module, so its test class path holds them all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModuleRelationsTest {

    private static final Path ROOT = Path.of("../..");

    private static final String PORELO = "org.fuin.porelo..";

    private static final String WIRE = "org.fuin.porelo.wire.";

    /** The classes porelo-wire's package lends to the adapter protocol's artifact. */
    private static final Set<String> ADAPTER_WORDS =
            Set.of(WIRE + "AdapterWords", WIRE + "ChosenEnvironment", WIRE + "BuildFields");

    /** The classes porelo-wire's package lends to the varlink transport's artifact. */
    private static final Set<String> SOCKETS = Set.of(WIRE + "SocketContext", WIRE + "LiveSocket");

    /**
     * What every Porelo artifact a module may declare holds. The store's interface package is named
     * exactly, since the store implementations nest in it; porelo-wire's packages are split across
     * three artifacts, so those are told apart by class where they share a package.
     */
    private static final Map<String, Holding> HOLDS =
            Map.ofEntries(
                    Map.entry("porelo-planner-app", Holding.of("org.fuin.porelo.planner.app..")),
                    Map.entry(
                            "porelo-planner-client",
                            Holding.of("org.fuin.porelo.planner.client..")),
                    Map.entry("porelo-planner-core", Holding.of("org.fuin.porelo.planner.core..")),
                    Map.entry(
                            "porelo-planner-analysis",
                            Holding.of("org.fuin.porelo.planner.analysis..")),
                    Map.entry(
                            "porelo-planner-store-api",
                            Holding.of("org.fuin.porelo.planner.store")),
                    Map.entry(
                            "porelo-planner-store-files",
                            Holding.of("org.fuin.porelo.planner.store.files..")),
                    Map.entry(
                            "porelo-planner-store-git",
                            Holding.of("org.fuin.porelo.planner.store.git..")),
                    Map.entry(
                            "porelo-planner-store-issues",
                            Holding.of("org.fuin.porelo.planner.store.issues..")),
                    Map.entry(
                            "porelo-planner-store-local",
                            Holding.of("org.fuin.porelo.planner.store.local..")),
                    Map.entry(
                            "porelo-planner-store-tracker",
                            Holding.of("org.fuin.porelo.planner.store.tracker..")),
                    Map.entry("porelo-build-api", Holding.of("org.fuin.porelo.build.api..")),
                    Map.entry("porelo-issues-api", Holding.of("org.fuin.porelo.issues.api..")),
                    Map.entry(
                            "porelo-wire",
                            new Holding(
                                    "org.fuin.porelo.wire",
                                    Set.of(),
                                    union(ADAPTER_WORDS, SOCKETS))),
                    Map.entry(
                            "porelo-wire-varlink",
                            new Holding("org.fuin.porelo.wire.varlink..", SOCKETS, Set.of())),
                    Map.entry(
                            "porelo-wire-adapter",
                            new Holding("org.fuin.porelo.wire.adapter..", ADAPTER_WORDS, Set.of())),
                    Map.entry(
                            "porelo-contracts-base",
                            Holding.of("org.fuin.porelo.contracts.base..")),
                    Map.entry(
                            "porelo-contracts-adapter",
                            Holding.of("org.fuin.porelo.contracts.adapter..")),
                    Map.entry(
                            "porelo-contracts-http",
                            Holding.of("org.fuin.porelo.contracts.http..")),
                    Map.entry(
                            "porelo-contracts-daemon",
                            Holding.of("org.fuin.porelo.contracts.daemon..")),
                    Map.entry(
                            "porelo-contracts-planner",
                            Holding.of("org.fuin.porelo.contracts.planner..")));

    /**
     * Each module with main code, by its folder, and the Porelo artifacts its main code may use.
     */
    private static final Map<String, Module> MODULES =
            Map.of(
                    "planner/app",
                    new Module(
                            "porelo-planner-app",
                            Set.of(
                                    "porelo-planner-core",
                                    "porelo-planner-analysis",
                                    "porelo-planner-client",
                                    "porelo-planner-store-api",
                                    "porelo-planner-store-files",
                                    "porelo-planner-store-git",
                                    "porelo-planner-store-issues",
                                    "porelo-planner-store-local",
                                    "porelo-planner-store-tracker",
                                    "porelo-build-api",
                                    "porelo-issues-api",
                                    "porelo-wire",
                                    "porelo-wire-adapter",
                                    "porelo-contracts-base",
                                    "porelo-contracts-adapter",
                                    "porelo-contracts-http",
                                    "porelo-contracts-daemon",
                                    "porelo-contracts-planner")),
                    "planner/client",
                    new Module("porelo-planner-client", Set.of()),
                    "planner/core",
                    new Module("porelo-planner-core", Set.of("porelo-planner-store-api")),
                    "planner/analysis",
                    new Module("porelo-planner-analysis", Set.of()),
                    "planner/store/api",
                    new Module("porelo-planner-store-api", Set.of()),
                    "planner/store/files",
                    new Module("porelo-planner-store-files", Set.of("porelo-planner-store-api")),
                    "planner/store/git",
                    new Module(
                            "porelo-planner-store-git",
                            Set.of(
                                    "porelo-planner-store-api",
                                    "porelo-planner-store-files",
                                    "porelo-planner-core",
                                    "porelo-wire")),
                    "planner/store/issues",
                    new Module("porelo-planner-store-issues", Set.of("porelo-planner-store-api")),
                    "planner/store/local",
                    new Module(
                            "porelo-planner-store-local",
                            Set.of(
                                    "porelo-planner-store-api",
                                    "porelo-planner-store-files",
                                    "porelo-planner-store-issues")),
                    "planner/store/tracker",
                    new Module(
                            "porelo-planner-store-tracker",
                            Set.of(
                                    "porelo-planner-store-api",
                                    "porelo-planner-store-issues",
                                    "porelo-build-api",
                                    "porelo-issues-api",
                                    "porelo-wire-adapter")));

    // A test jar on the class path is test code too, though it lies outside a test-classes folder.
    private static final ImportOption NO_TEST_JARS = location -> !location.contains("-tests.jar");

    /**
     * Let go of with the class, since it is large and every test of the module shares one memory.
     */
    private final JavaClasses imports = imported();

    // Harm: a module that reaches a package its pom does not name builds only because another
    // dependency brings it along, and breaks when that one changes.
    @Test
    void eachModuleUsesOnlyThePoreloPackagesItsPomDeclares() {
        var violations = new TreeMap<String, List<String>>();
        new TreeMap<>(MODULES)
                .forEach(
                        (folder, module) -> {
                            var result = rule(module).evaluate(imports);
                            if (result.hasViolation()) {
                                violations.put(folder, result.getFailureReport().getDetails());
                            }
                        });

        assertThat(violations).as("uses of undeclared Porelo packages, by module").isEmpty();
    }

    // Harm: a main class in a package no module names stands outside every rule.
    @Test
    void everyPlannerClassLiesInAModulesOwnPackage() {
        var own =
                MODULES.values().stream()
                        .map(module -> HOLDS.get(module.artifact()).predicate())
                        .reduce((first, second) -> first.or(second))
                        .orElseThrow();
        var outside =
                imports.stream()
                        .filter(resideInAPackage("org.fuin.porelo.planner.."))
                        .filter(not(own))
                        .map(type -> type.getName())
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(outside).as("planner main classes outside every module's own package").isEmpty();
    }

    // Harm: an empty import, or a package or class moved away, passes every rule silently.
    @Test
    void theImportHoldsTheMainClassesOfEveryListedArtifact() {
        var empty =
                HOLDS.entrySet().stream()
                        .filter(entry -> imports.stream().noneMatch(entry.getValue().predicate()))
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toCollection(TreeSet::new));
        var missing =
                HOLDS.values().stream()
                        .flatMap(
                                holding ->
                                        Stream.concat(
                                                holding.borrowed().stream(),
                                                holding.lent().stream()))
                        .filter(name -> !imports.contain(name))
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(empty).as("listed artifacts whose main classes the import lacks").isEmpty();
        assertThat(missing).as("classes named one by one that the import lacks").isEmpty();
    }

    // Harm: a map that drifts from the poms guards dependencies nobody declares any more.
    @Test
    void theMapEqualsEachPomsDirectPoreloDependencies() {
        var inMap = new TreeMap<String, String>();
        var inPoms = new TreeMap<String, String>();
        MODULES.forEach(
                (folder, module) -> {
                    var pom = ROOT.resolve(folder).resolve("pom.xml");
                    inMap.put(folder, module.artifact() + " " + new TreeSet<>(module.uses()));
                    inPoms.put(folder, artifactId(pom) + " " + mainPoreloDependencies(pom));
                });

        assertThat(inPoms)
                .as("each module's artifact and Porelo dependencies outside test scope in its pom")
                .isEqualTo(inMap);
    }

    // Harm: a new module with main code would stand outside every rule.
    @Test
    void theMapNamesEveryModuleWithMainCode() throws IOException {
        Set<String> withMainCode;
        try (Stream<Path> paths = Files.walk(ROOT.resolve("planner"))) {
            withMainCode =
                    paths.filter(path -> !ROOT.relativize(path).toString().contains("/target/"))
                            .filter(path -> path.getFileName().toString().equals("pom.xml"))
                            .map(Path::getParent)
                            .filter(folder -> Files.isDirectory(folder.resolve("src/main/java")))
                            .map(folder -> ROOT.relativize(folder).toString())
                            .collect(Collectors.toCollection(TreeSet::new));
        }

        assertThat(withMainCode)
                .as("module folders with main code")
                .isEqualTo(new TreeSet<>(MODULES.keySet()));
    }

    // Harm: a rule that names nothing it refuses passes every class as green as a working one.
    @Test
    void theRuleRefusesAClassThatUsesAnUndeclaredPoreloPackage() {
        var planted = imported(PlantedUse.class, Unlisted.class);

        assertThatThrownBy(() -> rule(MODULES.get("planner/core")).check(planted))
                .as(
                        "the core's rule over a core class that uses a store implementation and a package no module lists")
                .hasMessageContaining(PlantedUse.class.getName())
                .hasMessageContaining(FilePlanStore.class.getName())
                .hasMessageContaining(Unlisted.class.getName());
    }

    // Harm: a nested class of a class lent to another artifact counts under its package's artifact,
    // so a use of it is judged by the wrong artifact's rule.
    @Test
    void eachWireClassBelongsToTheOneArtifactOfItsTopLevelClass() {
        var wire = imports.stream().filter(resideInAPackage("org.fuin.porelo.wire..")).toList();
        var wrong = new TreeMap<String, String>();
        for (var type : wire) {
            var owners = owners(type);
            var topLevel = owners(imports.get(type.getName().replaceFirst("\\$.*", "")));
            if (owners.size() != 1 || !owners.equals(topLevel)) {
                wrong.put(type.getName(), owners + " beside its top-level class's " + topLevel);
            }
        }

        assertThat(wire)
                .as("nested classes of a lent class the import holds")
                .anyMatch(type -> type.getName().startsWith(WIRE + "SocketContext$"));
        assertThat(wrong).as("wire classes by the artifacts that claim them").isEmpty();
    }

    // Harm: where porelo-wire's packages are split, a module that names one artifact of a package
    // uses a class of its neighbor, which only another dependency brings along.
    @Test
    void theRuleTellsTheSplitWireArtifactsApartByClass() {
        var planted = imported(PlantedWireUse.class);
        var app = MODULES.get("planner/app");
        var withoutProtocol =
                new Module(
                        app.artifact(),
                        app.uses().stream()
                                .filter(artifact -> !artifact.equals("porelo-wire-adapter"))
                                .collect(Collectors.toSet()));

        assertThatThrownBy(() -> rule(withoutProtocol).check(planted))
                .as("the app's rule without the protocol over a class that uses it")
                .hasMessageContaining(PlantedWireUse.class.getName())
                .hasMessageContaining(WIRE + "AdapterWords")
                .hasMessageNotContaining("class object <" + LimitFactors.class.getName() + ">");
        assertThat(rule(app).evaluate(planted).hasViolation())
                .as("the app's rule as its pom stands over the same class")
                .isFalse();
    }

    /** The main classes, and the planted test classes named. */
    private static JavaClasses imported(Class<?>... planted) {
        var files =
                Stream.of(planted)
                        .map(type -> type.getName().replace('.', '/') + ".class")
                        .toList();
        return new ClassFileImporter()
                .withImportOption(
                        location ->
                                (ImportOption.Predefined.DO_NOT_INCLUDE_TESTS.includes(location)
                                                && NO_TEST_JARS.includes(location))
                                        || files.stream().anyMatch(location::contains))
                .importPackages("org.fuin.porelo");
    }

    private static Set<String> owners(JavaClass type) {
        return HOLDS.entrySet().stream()
                .filter(entry -> entry.getValue().predicate().test(type))
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static ArchRule rule(Module module) {
        var allowed =
                Stream.concat(Stream.of(module.artifact()), module.uses().stream())
                        .map(artifact -> HOLDS.get(artifact).predicate())
                        .reduce((first, second) -> first.or(second))
                        .orElseThrow();
        return noClasses()
                .that(HOLDS.get(module.artifact()).predicate())
                .should()
                .dependOnClassesThat(resideInAPackage(PORELO).and(not(allowed)))
                .because(module.artifact() + " uses only the Porelo packages its pom declares");
    }

    private static String artifactId(Path pom) {
        return childText(document(pom), "artifactId");
    }

    private static Set<String> mainPoreloDependencies(Path pom) {
        var project = document(pom);
        var dependencies = new TreeSet<String>();
        for (var list : children(project, "dependencies")) {
            for (var dependency : children(list, "dependency")) {
                var group = childText(dependency, "groupId");
                var scope = childText(dependency, "scope");
                if (Set.of("org.fuin.porelo", "${project.groupId}").contains(group)
                        && !Set.of("test", "provided").contains(scope)) {
                    dependencies.add(childText(dependency, "artifactId"));
                }
            }
        }
        return dependencies;
    }

    private static Element document(Path pom) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return factory.newDocumentBuilder().parse(pom.toFile()).getDocumentElement();
        } catch (Exception e) {
            throw new IllegalStateException("cannot read " + pom, e);
        }
    }

    private static List<Element> children(Element parent, String name) {
        var found = new ArrayList<Element>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element && element.getTagName().equals(name)) {
                found.add(element);
            }
        }
        return found;
    }

    private static String childText(Element parent, String name) {
        var found = children(parent, name);
        return found.isEmpty() ? "" : found.get(0).getTextContent().trim();
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        return Stream.concat(first.stream(), second.stream()).collect(Collectors.toSet());
    }

    private record Module(String artifact, Set<String> uses) {}

    /**
     * What one artifact holds: the classes of a package pattern, minus {@code lent}, its package's
     * classes another artifact holds, plus {@code borrowed}, classes of another package it holds; a
     * nested class goes with its top-level class.
     */
    private record Holding(String packages, Set<String> borrowed, Set<String> lent) {

        static Holding of(String packages) {
            return new Holding(packages, Set.of(), Set.of());
        }

        DescribedPredicate<JavaClass> predicate() {
            DescribedPredicate<JavaClass> named = fullyNameIn(borrowed);
            return resideInAPackage(packages).and(not(fullyNameIn(lent))).or(named);
        }

        private static DescribedPredicate<JavaClass> fullyNameIn(Set<String> names) {
            return DescribedPredicate.describe(
                    "named one of " + new TreeSet<>(names),
                    type -> names.contains(type.getName().replaceFirst("\\$.*", "")));
        }
    }
}
