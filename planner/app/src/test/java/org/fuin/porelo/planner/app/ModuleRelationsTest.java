package org.fuin.porelo.planner.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.fuin.porelo.planner.core.relationsplant.PlantedUse;
import org.fuin.porelo.planner.store.files.FilePlanStore;
import org.fuin.porelo.planted.Unlisted;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Each module's main code uses only its own Porelo packages and those of the Porelo modules its pom
 * declares directly. The app declares every other module, so its test class path holds them all.
 */
class ModuleRelationsTest {

    private static final Path ROOT = Path.of("../..");

    private static final String PORELO = "org.fuin.porelo..";

    /**
     * The packages of every Porelo artifact a module may declare. The store's interface package is
     * named exactly, since the store implementations nest in it.
     */
    private static final Map<String, String> PACKAGES =
            Map.ofEntries(
                    Map.entry("porelo-planner-app", "org.fuin.porelo.planner.app.."),
                    Map.entry("porelo-planner-client", "org.fuin.porelo.planner.client.."),
                    Map.entry("porelo-planner-core", "org.fuin.porelo.planner.core.."),
                    Map.entry("porelo-planner-store-api", "org.fuin.porelo.planner.store"),
                    Map.entry(
                            "porelo-planner-store-files", "org.fuin.porelo.planner.store.files.."),
                    Map.entry("porelo-planner-store-git", "org.fuin.porelo.planner.store.git.."),
                    Map.entry(
                            "porelo-planner-store-issues",
                            "org.fuin.porelo.planner.store.issues.."),
                    Map.entry(
                            "porelo-planner-store-local", "org.fuin.porelo.planner.store.local.."),
                    Map.entry(
                            "porelo-planner-store-tracker",
                            "org.fuin.porelo.planner.store.tracker.."),
                    Map.entry("porelo-build-api", "org.fuin.porelo.build.api.."),
                    Map.entry("porelo-issues-api", "org.fuin.porelo.issues.api.."),
                    Map.entry("porelo-wire", "org.fuin.porelo.wire.."));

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
                                    "porelo-planner-client",
                                    "porelo-planner-store-api",
                                    "porelo-planner-store-files",
                                    "porelo-planner-store-git",
                                    "porelo-planner-store-issues",
                                    "porelo-planner-store-local",
                                    "porelo-planner-store-tracker",
                                    "porelo-build-api",
                                    "porelo-issues-api",
                                    "porelo-wire")),
                    "planner/client",
                    new Module("porelo-planner-client", Set.of()),
                    "planner/core",
                    new Module("porelo-planner-core", Set.of("porelo-planner-store-api")),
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
                                    "porelo-issues-api")));

    // A test jar on the class path is test code too, though it lies outside a test-classes folder.
    private static final ImportOption NO_TEST_JARS = location -> !location.contains("-tests.jar");

    private static final JavaClasses CLASSES = imported();

    // Harm: a module that reaches a package its pom does not name builds only because another
    // dependency brings it along, and breaks when that one changes.
    @Test
    void eachModuleUsesOnlyThePoreloPackagesItsPomDeclares() {
        var violations = new TreeMap<String, List<String>>();
        new TreeMap<>(MODULES)
                .forEach(
                        (folder, module) -> {
                            var result = rule(module).evaluate(CLASSES);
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
                        .map(module -> PACKAGES.get(module.artifact()))
                        .toArray(String[]::new);
        var outside =
                CLASSES.stream()
                        .filter(resideInAPackage("org.fuin.porelo.planner.."))
                        .filter(not(resideInAnyPackage(own)))
                        .map(type -> type.getName())
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(outside).as("planner main classes outside every module's own package").isEmpty();
    }

    // Harm: an empty import, or a package renamed away, passes every rule silently.
    @Test
    void theImportHoldsTheMainClassesOfEveryListedPackage() {
        var empty =
                PACKAGES.values().stream()
                        .filter(pkg -> CLASSES.stream().noneMatch(resideInAPackage(pkg)))
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(empty).as("listed packages whose main classes the import lacks").isEmpty();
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

    private static ArchRule rule(Module module) {
        var allowed =
                Stream.concat(Stream.of(module.artifact()), module.uses().stream())
                        .map(PACKAGES::get)
                        .toArray(String[]::new);
        return noClasses()
                .that()
                .resideInAPackage(PACKAGES.get(module.artifact()))
                .should()
                .dependOnClassesThat(resideInAPackage(PORELO).and(not(resideInAnyPackage(allowed))))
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

    private record Module(String artifact, Set<String> uses) {}
}
