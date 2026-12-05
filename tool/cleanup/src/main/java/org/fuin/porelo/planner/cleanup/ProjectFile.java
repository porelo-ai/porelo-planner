package org.fuin.porelo.planner.cleanup;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The repositories a project file names: its own under {@code project} and each one under {@code
 * repositories}, each by the name and the https address of its central, which the clean-up clones
 * anonymously.
 *
 * @param repositories every repository's name, the own one first, with its https clone address
 */
record ProjectFile(Map<String, String> repositories) {

    private static final ObjectMapper YAML =
            new ObjectMapper(
                    new YAMLFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    private static final String HOST = "[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?";

    private static final String USER = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}";

    // No segment starts with a dot or a dash, so ".." cannot climb out and Git reads no option.
    private static final String PATH =
            "[A-Za-z0-9_~][A-Za-z0-9._~-]*(?:/[A-Za-z0-9_~][A-Za-z0-9._~-]*)*";

    private static final Pattern CENTRAL =
            Pattern.compile(
                    "(?:https://|ssh://(?:"
                            + USER
                            + "@)?)(?<host>"
                            + HOST
                            + ")(?<port>:[0-9]{1,5})?/(?<path>"
                            + PATH
                            + ")|"
                            + USER
                            + "@(?<scphost>"
                            + HOST
                            + "):/?(?<scppath>"
                            + PATH
                            + ")");

    private static final int MAX_PATH = 512;

    private static final int MAX_PORT = 65535;

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,99}");

    /**
     * Reads the project file's text.
     *
     * @param text the text of {@code project.yml}
     * @return the repositories it names
     * @throws IllegalArgumentException when the text is no project file, naming what is wrong
     */
    static ProjectFile read(final String text) {
        final JsonNode root = yaml(text);
        final Map<String, String> repositories = new LinkedHashMap<>();
        add(repositories, required(root, "project"), "project");
        final JsonNode declared = required(root, "repositories");
        if (!declared.isObject()) {
            throw new IllegalArgumentException("repositories: expected a mapping");
        }
        for (final var entry : declared.properties()) {
            add(repositories, entry.getValue(), "repositories." + entry.getKey());
        }
        return new ProjectFile(java.util.Collections.unmodifiableMap(repositories));
    }

    private static void add(
            final Map<String, String> repositories, final JsonNode node, final String where) {
        // A project file not yet renamed still names the central remote "upstream".
        final JsonNode central = node.has("central") ? node.get("central") : node.get("upstream");
        if (central == null || !central.isTextual() || central.textValue().isBlank()) {
            throw new IllegalArgumentException(where + ": central must be a nonblank string");
        }
        final Matcher match = CENTRAL.matcher(central.textValue());
        if (!match.matches() || central.textValue().contains("..")) {
            throw new IllegalArgumentException(where + ": central is no clone URL");
        }
        final boolean scp = match.group("scphost") != null;
        final String host =
                (scp ? match.group("scphost") : match.group("host")).toLowerCase(Locale.ROOT);
        final String path = scp ? match.group("scppath") : match.group("path");
        // The store's clone address takes a path of at most 512 characters and a port of 1 to
        // 65535.
        if (path.length() > MAX_PATH) {
            throw new IllegalArgumentException(where + ": central's path is too long");
        }
        String port = "";
        if (!scp && match.group("port") != null) {
            final int number = Integer.parseInt(match.group("port").substring(1));
            if (number < 1 || number > MAX_PORT) {
                throw new IllegalArgumentException(where + ": central's port is no port");
            }
            // Only an https:// central keeps its port, normalized; an SSH port is no port of the
            // pages.
            if (central.textValue().startsWith("https://")) {
                port = ":" + number;
            }
        }
        final String last = path.substring(path.lastIndexOf('/') + 1);
        final String written = last.endsWith(".git") ? last.substring(0, last.length() - 4) : last;
        final String name = written.toLowerCase(Locale.ROOT);
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(where + ": central names no repository");
        }
        final String web =
                "https://"
                        + host
                        + port
                        + "/"
                        + path.substring(0, path.length() - last.length())
                        + written;
        if (repositories.putIfAbsent(name, web) != null) {
            throw new IllegalArgumentException(where + ": duplicate repository " + name);
        }
    }

    private static JsonNode required(final JsonNode data, final String key) {
        final JsonNode value = data.get(key);
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("missing required field " + key);
        }
        return value;
    }

    private static JsonNode yaml(final String text) {
        try (var parser = YAML.createParser(text)) {
            final JsonNode data = YAML.readTree(parser);
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("expected exactly one YAML document");
            }
            if (data == null || !data.isObject()) {
                throw new IllegalArgumentException("expected a YAML mapping");
            }
            return data;
        } catch (final IOException e) {
            throw new IllegalArgumentException("invalid YAML: " + e.getMessage(), e);
        }
    }
}
