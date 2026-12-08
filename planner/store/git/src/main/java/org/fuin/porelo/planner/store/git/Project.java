package org.fuin.porelo.planner.store.git;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The repositories a project names in its {@code project.yml}: its own, under {@code project}, and
 * each one under {@code repositories}, with the central address of each. The file may still name
 * issue prefixes under a repository; they are not read, since the project's issues are named by
 * their tracker's references.
 *
 * @param own the name of the project's own repository
 * @param centrals every repository's central address by repository name, the own one first, in the
 *     order of the file, as {@code project.yml} writes it under {@code central} (or a not yet
 *     renamed {@code upstream})
 */
public record Project(String own, Map<String, String> centrals) {

    private static final String FILE = "project.yml";
    private static final ObjectMapper YAML =
            new ObjectMapper(
                    new YAMLFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    /**
     * Refuses a project that does not hold its own repository, and copies the centrals to keep it
     * immutable.
     *
     * @throws NullPointerException when the own repository, the centrals or a central address are
     *     null
     * @throws IllegalArgumentException when the centrals do not hold the own repository
     */
    public Project {
        Objects.requireNonNull(own, "own");
        Objects.requireNonNull(centrals, "centrals");
        if (!centrals.containsKey(own))
            throw new IllegalArgumentException(
                    "own repository '" + Central.shown(own) + "' is not among the repositories");
        final Map<String, String> addresses = new LinkedHashMap<>();
        for (final var entry : centrals.entrySet()) {
            addresses.put(entry.getKey(), Objects.requireNonNull(entry.getValue(), "central"));
        }
        centrals = Collections.unmodifiableMap(addresses);
    }

    /**
     * A repository's central address, as {@code project.yml} writes it.
     *
     * @param name the name of a repository of the project
     * @return its central address
     * @throws IllegalArgumentException when the project names no repository {@code name}
     */
    public String central(String name) {
        final String central = centrals.get(name);
        if (central == null)
            throw new IllegalArgumentException(
                    "'" + Central.shown(name) + "' is not among the repositories");
        return central;
    }

    /** A repository's name, derived from its central address, and the address as written. */
    private record Repository(String name, String central) {}

    /**
     * Reads a project from the text of its {@code project.yml}.
     *
     * @param text the text of {@code project.yml}
     * @return the project
     * @throws IllegalArgumentException when the text is no project, naming what is wrong
     */
    public static Project read(String text) {
        final JsonNode project = yaml(text, FILE);
        return of(project, own(project));
    }

    /**
     * The folder each repository a {@code project.yml} names is read in by a task that reads the
     * whole project, as Porelo places them under {@code /workspace}: the own repository's is {@code
     * project.name}, every other's its key under {@code repositories}.
     *
     * @param text the file's text
     * @return each repository's folder by the repository's name, the own one first, the others in
     *     the file's order
     * @throws IllegalArgumentException when the text is no project, its name or a key is no folder
     *     name, or a key is the project's name, which is the own repository's folder
     */
    public static Map<String, String> folders(String text) {
        final JsonNode project = yaml(text, FILE);
        final String name =
                folder(
                        string(required(project, "project", FILE), "name", FILE + " project"),
                        FILE + " project name");
        final Map<String, String> folders = new LinkedHashMap<>();
        folders.put(own(project).name(), name);
        final JsonNode declared = declared(project);
        if (!declared.isObject()) {
            throw new IllegalArgumentException("project.yml repositories: expected a mapping");
        }
        final var entries = declared.properties().iterator();
        while (entries.hasNext()) {
            final var entry = entries.next();
            final String where = "project.yml repositories." + Central.shown(entry.getKey());
            final String key = folder(entry.getKey(), where);
            if (key.equals(name)) {
                throw new IllegalArgumentException(
                        where + ": the key is the project's name, its own repository's folder");
            }
            if (folders.putIfAbsent(repository(entry.getValue(), where).name(), key) != null) {
                throw new IllegalArgumentException(where + ": duplicate repository");
            }
        }
        return Collections.unmodifiableMap(folders);
    }

    private static String folder(String value, String where) {
        try {
            return org.fuin.porelo.planner.store.Ids.name(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    where + ": not a folder name ([a-z0-9][a-z0-9._-]{0,99}, without '..')", e);
        }
    }

    private static Repository own(JsonNode project) {
        return repository(required(project, "project", FILE), FILE + " project");
    }

    private static Project of(JsonNode project, Repository own) {
        final Map<String, String> centrals = new LinkedHashMap<>();
        centrals.put(own.name(), own.central());
        final JsonNode declared = declared(project);
        if (!declared.isObject()) {
            throw new IllegalArgumentException("project.yml repositories: expected a mapping");
        }
        final var entries = declared.properties().iterator();
        while (entries.hasNext()) {
            final var entry = entries.next();
            final String where = "project.yml repositories." + Central.shown(entry.getKey());
            final Repository repository = repository(entry.getValue(), where);
            if (centrals.putIfAbsent(repository.name(), repository.central()) != null) {
                throw new IllegalArgumentException(
                        where + ": duplicate repository " + repository.name());
            }
        }
        return new Project(own.name(), centrals);
    }

    static JsonNode yaml(String text, String file) {
        try (var parser = YAML.createParser(text)) {
            return yaml(parser, file);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static JsonNode yaml(JsonParser parser, String file) throws IOException {
        try {
            final JsonNode data = YAML.readTree(parser);
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException(file + ": expected exactly one YAML document");
            }
            if (data == null || !data.isObject()) {
                throw new IllegalArgumentException(file + ": expected a YAML mapping");
            }
            return data;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException(
                    file + ": invalid YAML: " + ex.getOriginalMessage(), ex);
        }
    }

    /**
     * The repositories the file names besides the project's own; none when it names none, since
     * Porelo takes a project file without them, whose own repository is the project itself.
     */
    private static JsonNode declared(JsonNode project) {
        final JsonNode value = project.get("repositories");
        return value == null || value.isNull()
                ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                : value;
    }

    private static JsonNode required(JsonNode data, String key, String where)
            throws IllegalArgumentException {
        final JsonNode value = data.get(key);
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException(where + ": missing required field " + key);
        }
        return value;
    }

    static String string(JsonNode data, String key, String where) throws IllegalArgumentException {
        final JsonNode value = required(data, key, where);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(where + ": " + key + " must be a nonblank string");
        }
        return value.textValue();
    }

    private static Repository repository(JsonNode data, String where)
            throws IllegalArgumentException {
        // A project.yml not yet renamed still names the central remote "upstream".
        final String key = data.has("central") ? "central" : "upstream";
        final String central = string(data, key, where);
        return new Repository(Central.read(where, key, central).name(), central);
    }
}
