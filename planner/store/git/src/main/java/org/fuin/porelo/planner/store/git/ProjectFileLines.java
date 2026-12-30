package org.fuin.porelo.planner.store.git;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.SequencedSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The lines a {@code project.yml} still lacks for a task that is to call named tools of one
 * service, whole and in the file's form, so that a person can copy them.
 */
public final class ProjectFileLines {

    /** The most characters of a line. */
    static final int LONGEST = 512;

    /** The most lines. */
    static final int MOST = 32;

    private static final String INDENT = "    ";

    private static final Pattern PLAIN = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");

    /** The plain words YAML's readers take for something else than a text. */
    private static final Set<String> WORDS =
            Set.of("true", "false", "null", "yes", "no", "on", "off", "y", "n");

    private ProjectFileLines() {}

    /**
     * The lines to stand in the file: under {@code signed} the service, and under {@code tools} the
     * service's entry with every tool by its exact name. Each line names again what already stands
     * in it; a key that lacks nothing is left out.
     *
     * @param text the file's text
     * @param service the service
     * @param tools the tools' exact names
     * @return the lines, none when the file names all of it
     * @throws IllegalArgumentException when the file, or what stands at these keys, cannot be read
     */
    public static List<String> missing(
            final String text, final String service, final List<String> tools) {
        final JsonNode project = Project.yaml(text, ProjectFile.FILE);
        final List<String> lines = new ArrayList<>();
        final SequencedSet<String> signed = names(project.get("signed"), "signed");
        if (signed.add(service)) {
            lines.addAll(line("", "signed", signed, LONGEST));
        }
        final JsonNode entry = mapping(mapping(project, "tools"), service);
        final SequencedSet<String> named =
                names(entry == null ? null : entry.get("tools"), "tools." + service + ".tools");
        if (named.addAll(tools)) {
            lines.add("tools:");
            lines.add(INDENT + word(service) + ":");
            final JsonNode access = entry == null ? null : entry.get("access");
            if (access != null && !access.isNull()) {
                lines.add(INDENT + INDENT + "access: " + word(text(access, "access")));
            }
            // One name a line is easier to read; a long file's own names may leave no room for it.
            final boolean room = lines.size() + 1 + named.size() <= MOST;
            lines.addAll(line(INDENT + INDENT, "tools", named, room ? 0 : LONGEST));
        }
        if (lines.size() > MOST) {
            throw new IllegalArgumentException(ProjectFile.FILE + ": too many tools are named");
        }
        return lines;
    }

    /** A key with its list, on one line of at most the characters given, else one name a line. */
    private static List<String> line(
            final String indent,
            final String key,
            final SequencedSet<String> names,
            final int longest) {
        final List<String> words = names.stream().map(ProjectFileLines::word).toList();
        final String line = indent + key + ": [" + String.join(", ", words) + "]";
        if (line.length() <= longest) {
            return List.of(line);
        }
        final List<String> lines = new ArrayList<>();
        lines.add(indent + key + ":");
        for (final String word : words) {
            lines.add(indent + INDENT + "- " + word);
        }
        return lines;
    }

    private static @Nullable JsonNode mapping(final @Nullable JsonNode parent, final String key) {
        final JsonNode found = parent == null ? null : parent.get(key);
        if (found == null || found.isNull()) {
            return null;
        }
        if (!found.isObject()) {
            throw new IllegalArgumentException(ProjectFile.FILE + " " + key + ": not a mapping");
        }
        return found;
    }

    private static SequencedSet<String> names(final @Nullable JsonNode list, final String where) {
        final SequencedSet<String> names = new LinkedHashSet<>();
        if (list == null || list.isNull()) {
            return names;
        }
        if (!list.isArray()) {
            throw new IllegalArgumentException(ProjectFile.FILE + " " + where + ": not a list");
        }
        list.forEach(name -> names.add(text(name, where)));
        return names;
    }

    private static String text(final JsonNode value, final String where) {
        if (!value.isTextual()
                || value.textValue().length() > 256
                || value.textValue().chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(ProjectFile.FILE + " " + where + ": not a name");
        }
        return value.textValue();
    }

    /** A name as YAML reads it back as the same text. */
    private static String word(final String name) {
        return PLAIN.matcher(name).matches() && !WORDS.contains(name.toLowerCase(Locale.ROOT))
                ? name
                : "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
