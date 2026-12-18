package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Every operation of the description stands in exactly one of its three groups, and no schema a
 * tracker operation reaches names a plan, a run or a task. {@code tracker-names.txt} holds the
 * names that still do, each with its reason, and only gets shorter.
 */
class DescriptionGroupsTest {

    private static final Path DESCRIPTION = Path.of("src/main/resources/openapi/planner.yaml");

    private static final Path EXCEPTIONS = Path.of("src/test/resources/tracker-names.txt");

    private static final Set<String> GROUPS = Set.of("tracker", "plan", "service");

    /**
     * A name's words that speak of a plan, a run or a task. They are whole words of a camel case
     * name, so {@code truncated} is none; {@code runtime} is a program's and left out on purpose,
     * while {@code planned} and {@code running} say that a plan or a run stands behind them, as do
     * the {@code generation} of the work record and an {@code offer} or a {@code placement}.
     */
    private static final Set<String> WORDS =
            Set.of(
                    "plan",
                    "plans",
                    "planned",
                    "planning",
                    "run",
                    "runs",
                    "running",
                    "task",
                    "tasks",
                    "work",
                    "offer",
                    "offers",
                    "placement",
                    "placements",
                    "generation");

    private static final Pattern WORD = Pattern.compile("[A-Z]+(?![a-z])|[A-Z]?[a-z]+");

    private static final String SCHEMAS = "#/components/schemas/";

    private static JsonNode description;

    @BeforeAll
    static void read() throws IOException {
        description = new ObjectMapper(new YAMLFactory()).readTree(DESCRIPTION.toFile());
    }

    // Harm: an operation in no group, or in two, has no side a caller or a later split can rely on.
    @Test
    void everyOperationStandsInExactlyOneGroup() {
        var groups = new TreeMap<String, List<String>>();
        operations(description)
                .forEach((name, operation) -> groups.put(name, texts(operation.path("tags"))));

        assertThat(groups).as("the operations found").isNotEmpty();
        assertThat(groups)
                .as("the tags of each operation")
                .allSatisfy((name, tags) -> assertThat(tags).hasSize(1).isSubsetOf(GROUPS));
        assertThat(groups.values().stream().flatMap(List::stream))
                .as("the groups in use")
                .containsAll(GROUPS);
        assertThat(description.path("tags").findValuesAsText("name"))
                .as("the groups the description explains")
                .containsExactlyInAnyOrderElementsOf(GROUPS);
    }

    // Harm: a tracker answer or refusal that names a run ties every reader of the board to the
    // planner's work again, so neither side can be changed or served alone.
    @Test
    void noSchemaOfATrackerOperationNamesAPlanARunOrATaskButTheListedOnes() throws IOException {
        var exceptions = exceptions();

        assertThat(exceptions.values()).as("each exception's reason").noneMatch(String::isBlank);
        assertThat(named(description))
                .as(
                        "the names a tracker operation reaches; a new one leaves the description, one that is gone leaves %s",
                        EXCEPTIONS)
                .containsExactlyElementsOf(exceptions.keySet());
    }

    // Harm: a check that finds nothing passes a new name as green as a working one.
    @Test
    void aFieldPlantedInAnAnswerABodyOrARefusalIsFoundAndAnotherWordIsNot() {
        var planted = description.deepCopy();
        plant(planted, "QueryAnswer", "nextRun");
        plant(planted, "QueryRequest", "taskName");
        plant(planted, "TrackerProblemParameters", "plans");
        plant(planted, "Issue", "workPlacement");
        ((com.fasterxml.jackson.databind.node.ArrayNode)
                        planted.at("/paths/~1projects~1{project}~1issues/get/parameters"))
                .addObject()
                .put("name", "offer")
                .put("in", "query");
        for (var other : List.of("runtime", "truncated", "explanation", "multitasking")) {
            plant(planted, "QueryAnswer", other);
        }

        var found = new ArrayList<>(named(planted));
        found.removeAll(named(description));
        assertThat(found)
                .as("the names found beside the description's own")
                .containsExactly(
                        "Issue.workPlacement",
                        "QueryAnswer.nextRun",
                        "QueryRequest.taskName",
                        "TrackerProblemParameters.plans",
                        "listIssues.offer");
    }

    private static void plant(JsonNode description, String schema, String field) {
        ((ObjectNode) description.at("/components/schemas/" + schema + "/properties"))
                .putObject(field)
                .put("type", "string");
    }

    /**
     * The schemas a tracker operation reaches whose name speaks of a plan, a run or a task, and
     * their fields that do, as {@code <schema>.<field>}, and each parameter that does, as {@code
     * <operation>.<parameter>}.
     */
    private static Set<String> named(JsonNode description) {
        var found = new TreeSet<String>();
        var seen = new TreeSet<String>();
        operations(description)
                .forEach(
                        (name, operation) -> {
                            if (texts(operation.path("tags")).contains("tracker")) {
                                reach(description, operation, name, seen, found);
                            }
                        });
        return found;
    }

    private static void reach(
            JsonNode description, JsonNode part, String at, Set<String> seen, Set<String> found) {
        if (part.path("$ref").isTextual()) {
            var ref = part.path("$ref").asText();
            if (!seen.add(ref)) {
                return;
            }
            var target = description.at(ref.substring(1));
            assertThat(target.isMissingNode()).as("what %s refers to is missing", ref).isFalse();
            if (!ref.startsWith(SCHEMAS)) {
                reach(description, target, at, seen, found);
                return;
            }
            var schema = ref.substring(SCHEMAS.length());
            if (speaksOfWork(schema)) {
                found.add(schema);
            }
            reach(description, target, schema, seen, found);
            return;
        }
        if (part.path("in").isTextual() && part.path("name").isTextual()) {
            var parameter = part.path("name").asText();
            if (speaksOfWork(parameter)) {
                found.add(at + "." + parameter);
            }
        }
        if (part.path("properties").isObject()) {
            part.path("properties")
                    .fieldNames()
                    .forEachRemaining(
                            field -> {
                                if (speaksOfWork(field)) {
                                    found.add(at + "." + field);
                                }
                            });
        }
        part.forEach(child -> reach(description, child, at, seen, found));
    }

    private static boolean speaksOfWork(String name) {
        return WORD.matcher(name)
                .results()
                .anyMatch(word -> WORDS.contains(word.group().toLowerCase(java.util.Locale.ROOT)));
    }

    /** Each operation by its name, with what its path gives every method of it. */
    private static Map<String, JsonNode> operations(JsonNode description) {
        var operations = new TreeMap<String, JsonNode>();
        for (var path : description.path("paths")) {
            for (var method : path.properties()) {
                if (method.getKey().equals("parameters")) {
                    continue;
                }
                var operation = (ObjectNode) method.getValue().deepCopy();
                operation.set("x-path-parameters", path.path("parameters"));
                operations.put(operation.path("operationId").asText(), operation);
            }
        }
        return operations;
    }

    private static List<String> texts(JsonNode list) {
        var texts = new ArrayList<String>();
        list.forEach(text -> texts.add(text.asText()));
        return texts;
    }

    /** Each excepted name with its reason, in the file's order, which is the names' own. */
    private static Map<String, String> exceptions() throws IOException {
        var exceptions = new TreeMap<String, String>();
        for (var line : Files.readAllLines(EXCEPTIONS)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var words = line.split(" ", 2);
            assertThat(exceptions.put(words[0], words.length < 2 ? "" : words[1]))
                    .as("a line before '%s' of %s for the same name", line, EXCEPTIONS)
                    .isNull();
        }
        return exceptions;
    }
}
